package com.estacionamiento.app.data.repository

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.Migrations
import com.estacionamiento.app.data.sync.SyncSettings
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.backup.BackupIdentity
import com.estacionamiento.domain.backup.BackupInspection
import com.estacionamiento.domain.backup.BackupRules
import com.estacionamiento.domain.backup.BackupVerdict
import com.estacionamiento.domain.model.OperationType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/** Copia revisada y lista para restaurar, guardada en el almacenamiento privado de la app. */
data class StagedRestore(
    val file: File,
    val inspection: BackupInspection,
    val needsMigration: Boolean,
    val identity: BackupIdentity,
)

/** Restauración terminada: la app debe reiniciarse para abrir la base nueva. */
data class RestoreDone(val safetyCopy: File)

/**
 * Restaurar una copia de seguridad en dos pasos, sin tocar la base actual hasta el final:
 *
 * 1. [stage]: copia el archivo elegido a una carpeta privada y lo revisa (formato SQLite,
 *    integridad, versión compatible, tablas esenciales e identidad del teléfono). Una copia
 *    inválida se descarta y no cambia nada.
 * 2. [restore]: solo con la palabra de confirmación. Guarda primero una copia de la base
 *    actual, ajusta la copia (identidad del teléfono, secuencia de la cola, sesión actual,
 *    registro de auditoría) y recién entonces reemplaza el archivo. Si el reemplazo falla,
 *    vuelve a poner la base anterior.
 *
 * Lo registrado en este teléfono después de la copia se pierde del teléfono (queda en la copia
 * de seguridad previa); lo que ya llegó al servidor sigue allí.
 */
class RestoreRepository(
    private val db: AppDatabase,
    private val dbFile: File,
    private val workDir: File,
    private val backup: BackupRepository,
    private val time: TimeSource,
) {
    suspend fun stage(input: InputStream): AppResult<StagedRestore> = storageCall("No se pudo leer la copia elegida") {
        withContext(Dispatchers.IO) {
            workDir.mkdirs()
            val staged = File(workDir, STAGED_NAME)
            staged.delete()
            val size = staged.outputStream().use { out -> copyLimited(input, out) }
            if (size < 0) {
                staged.delete()
                return@withContext AppError.Validation("El archivo supera ${MAX_BYTES / (1024 * 1024)} MB: no parece una copia de esta app.").err()
            }
            val header = staged.inputStream().use { s -> ByteArray(16).also { b -> s.read(b) } }
            val (inspection, backupDeviceId) = if (BackupRules.isSqlite(header)) inspect(staged, header, size) else
                BackupInspection(header, size, 0, "no es SQLite", emptySet(), 0, 0, 0) to null
            when (val v = BackupRules.verdict(inspection, CURRENT_SCHEMA_VERSION)) {
                is BackupVerdict.Invalid -> { staged.delete(); AppError.Validation(v.reason).err() }
                is BackupVerdict.Restorable -> {
                    val identity = BackupRules.identity(currentDeviceId(), currentHasSentData(), backupDeviceId)
                    if (identity == BackupIdentity.FOREIGN_WITH_HISTORY) {
                        staged.delete()
                        AppError.Conflict(BackupRules.FOREIGN_DEVICE_MESSAGE).err()
                    } else {
                        StagedRestore(staged, inspection, v.needsMigration, identity).ok()
                    }
                }
            }
        }
    }

    /**
     * Reemplaza la base por la copia revisada. Después de un resultado correcto la base
     * actual queda cerrada: la app tiene que reiniciarse de inmediato.
     */
    suspend fun restore(staged: StagedRestore, typed: String): AppResult<RestoreDone> {
        db.permissionError(Permission.RESTORE_BACKUP)?.let { return it.err() }
        if (!BackupRules.confirmationMatches(typed)) {
            return AppError.Validation("Escribe ${BackupRules.CONFIRMATION_WORD} para confirmar.").err()
        }
        if (!staged.file.exists() || staged.file.length() != staged.inspection.sizeBytes) {
            return AppError.Validation("La copia revisada ya no está disponible. Elígela de nuevo.").err()
        }
        // 1. Copia de la base actual, antes de tocar nada.
        val now = time.nowMillis()
        val safety = File(workDir, "antes_de_restaurar_$now.db")
        val saved = safety.outputStream().use { backup.writeTo(it) }
        if (saved is AppResult.Err) {
            safety.delete()
            return AppError.Storage("No se pudo guardar la copia de la base actual; no se restauró nada.", saved.error.technical).err()
        }
        return storageCall("No se pudo restaurar la copia; la base anterior sigue en uso") {
            withContext(Dispatchers.IO) {
                // 2. Ajustes sobre la copia (la base actual sigue intacta).
                val keep = preservedSettings(staged.identity)
                val seq = currentSyncSequence()
                val operator = db.settingDao().getValue(Migrations.OPERATOR_USER_KEY)?.takeIf { it.isNotBlank() }
                prepare(staged, keep, seq, operator, now)
                // 3. Reemplazo del archivo. Desde aquí la base actual queda cerrada.
                db.close()
                swap(staged.file, safety)
                RestoreDone(safety).ok()
            }
        }
    }

    private fun inspect(file: File, header: ByteArray, size: Long): Pair<BackupInspection, String?> {
        val sqlite = try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        } catch (e: Exception) {
            return BackupInspection(header, size, 0, "no se pudo abrir", emptySet(), 0, 0, 0) to null
        }
        return sqlite.use { s ->
            val integrity = s.rawQuery("PRAGMA integrity_check", null).use { c -> if (c.moveToFirst()) c.getString(0) else "sin resultado" }
            val tables = s.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(0)) }
            }
            fun count(sql: String, table: String) = if (table in tables) s.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } else 0L
            val deviceId = if ("app_setting" in tables) {
                s.rawQuery("SELECT value FROM app_setting WHERE `key` = ?", arrayOf(Migrations.DEVICE_ID_KEY)).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            } else null
            BackupInspection(
                header = header, sizeBytes = size, schemaVersion = s.version, integrity = integrity, tables = tables,
                stays = count("SELECT COUNT(*) FROM stay", "stay"),
                payments = count("SELECT COUNT(*) FROM payment", "payment"),
                pendingSync = count("SELECT COUNT(*) FROM sync_operation WHERE state IN ('PENDING', 'SENDING')", "sync_operation"),
            ) to deviceId
        }
    }

    private suspend fun currentDeviceId(): String? = db.settingDao().getValue(Migrations.DEVICE_ID_KEY)

    /** El servidor ya conoce este teléfono o recibió algo de él. */
    private suspend fun currentHasSentData(): Boolean {
        if (db.settingDao().getValue(SyncSettings.KEY_DEVICE_REGISTERED) == "true") return true
        return db.openHelper.readableDatabase
            .query("SELECT COUNT(*) FROM sync_operation WHERE state NOT IN ('PENDING', 'SENDING') OR attempts > 0")
            .use { it.moveToFirst() && it.getLong(0) > 0 }
    }

    /** Ajustes que pertenecen a este teléfono y no a la copia. */
    private suspend fun preservedSettings(identity: BackupIdentity): Map<String, String> {
        val current = db.settingDao().getAll().associate { it.key to it.value }
        return current.filterKeys { k ->
            k.startsWith("operator_") ||
                (identity == BackupIdentity.KEEP_CURRENT && (k == Migrations.DEVICE_ID_KEY || k.startsWith("sync_")))
        }
    }

    private fun currentSyncSequence(): Long =
        db.openHelper.readableDatabase.query("SELECT seq FROM sqlite_sequence WHERE name = 'sync_operation'")
            .use { if (it.moveToFirst()) it.getLong(0) else 0 }

    private fun prepare(staged: StagedRestore, keep: Map<String, String>, seq: Long, operator: String?, now: Long) {
        SQLiteDatabase.openDatabase(staged.file.path, null, SQLiteDatabase.OPEN_READWRITE).use { s ->
            s.beginTransaction()
            try {
                // La sesión de quien opera ahora no viaja en la copia: se borra la de la copia.
                s.delete("app_setting", "`key` LIKE 'operator\\_%' ESCAPE '\\'", null)
                keep.forEach { (k, v) ->
                    s.insertWithOnConflict(
                        "app_setting", null,
                        ContentValues().apply { put("key", k); put("value", v); put("updatedAt", now) },
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                }
                if (staged.identity == BackupIdentity.KEEP_CURRENT && seq > 0) {
                    // Los números de la cola nunca retroceden: el servidor ya vio los anteriores.
                    s.execSQL("UPDATE sqlite_sequence SET seq = MAX(seq, ?) WHERE name = 'sync_operation'", arrayOf<Any>(seq))
                    s.execSQL(
                        "INSERT INTO sqlite_sequence (name, seq) SELECT 'sync_operation', ? " +
                            "WHERE NOT EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'sync_operation')",
                        arrayOf<Any>(seq),
                    )
                }
                val i = staged.inspection
                s.insert(
                    "operation_log", null,
                    ContentValues().apply {
                        put("type", OperationType.BACKUP_RESTORED.name)
                        put("at", now)
                        put(
                            "details",
                            "version=${i.schemaVersion};estancias=${i.stays};pagos=${i.payments};por_enviar=${i.pendingSync};" +
                                "identidad=${staged.identity}",
                        )
                        put("actorUserRef", operator)
                        put("deviceId", keep[Migrations.DEVICE_ID_KEY])
                    },
                )
                s.setTransactionSuccessful()
            } finally {
                s.endTransaction()
            }
        }
    }

    private fun swap(staged: File, safety: File) {
        val dir = dbFile.parentFile!!
        val tmp = File(dir, "${dbFile.name}.restaurando")
        staged.copyTo(tmp, overwrite = true)
        val sidecars = listOf("-wal", "-shm", "-journal").map { File(dir, dbFile.name + it) }
        try {
            sidecars.forEach { it.delete() }
            if (!dbFile.delete() && dbFile.exists()) error("no se pudo quitar la base actual")
            if (!tmp.renameTo(dbFile)) error("no se pudo mover la copia")
            staged.delete()
        } catch (e: Exception) {
            // Vuelve a poner la base anterior desde la copia de seguridad recién hecha.
            safety.copyTo(dbFile, overwrite = true)
            tmp.delete()
            throw e
        }
    }

    /** Copia como máximo [MAX_BYTES]; devuelve -1 si el archivo es más grande. */
    private fun copyLimited(input: InputStream, out: java.io.OutputStream): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) return total
            total += n
            if (total > MAX_BYTES) return -1
            out.write(buf, 0, n)
        }
    }

    companion object {
        /** Versión del esquema de Room de esta app (AppDatabase.version). */
        const val CURRENT_SCHEMA_VERSION = AppDatabase.VERSION
        const val STAGED_NAME = "copia_a_restaurar.db"
        const val MAX_BYTES = 512L * 1024 * 1024
    }
}
