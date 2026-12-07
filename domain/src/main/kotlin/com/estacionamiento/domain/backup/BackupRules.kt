package com.estacionamiento.domain.backup

/** Lo que se sabe de un archivo de copia antes de restaurarlo. */
data class BackupInspection(
    /** Los primeros 16 bytes del archivo. */
    val header: ByteArray,
    val sizeBytes: Long,
    /** `PRAGMA user_version` de la copia (la versión del esquema de Room). */
    val schemaVersion: Int,
    /** Resultado de `PRAGMA integrity_check`: "ok" si la base no está dañada. */
    val integrity: String,
    val tables: Set<String>,
    /** Cantidades para mostrar antes de confirmar. */
    val stays: Long,
    val payments: Long,
    val pendingSync: Long,
)

/** Resultado de revisar una copia: se puede restaurar o no, y por qué. */
sealed interface BackupVerdict {
    data class Restorable(val inspection: BackupInspection, val needsMigration: Boolean) : BackupVerdict
    data class Invalid(val reason: String) : BackupVerdict
}

/**
 * Reglas para aceptar una copia. Se revisa todo antes de tocar la base actual:
 * formato SQLite, integridad, versión compatible y tablas esenciales.
 */
object BackupRules {
    private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /** Tablas sin las cuales la copia no es de esta app. */
    val REQUIRED_TABLES = setOf("app_setting", "tariff", "payment_method", "stay", "payment", "operation_log", "sync_operation")

    /** La primera versión con copia de seguridad en la app. Antes no había nada que restaurar. */
    const val MIN_SCHEMA_VERSION = 3

    /** Palabra que hay que escribir para confirmar: evita restaurar por un toque accidental. */
    const val CONFIRMATION_WORD = "RESTAURAR"

    fun isSqlite(header: ByteArray): Boolean =
        header.size >= SQLITE_HEADER.size && SQLITE_HEADER.indices.all { header[it] == SQLITE_HEADER[it] }

    fun verdict(i: BackupInspection, currentSchemaVersion: Int): BackupVerdict = when {
        !isSqlite(i.header) -> BackupVerdict.Invalid("El archivo no es una copia de esta app (no es una base SQLite).")
        i.sizeBytes <= 0 -> BackupVerdict.Invalid("El archivo está vacío.")
        i.integrity != "ok" -> BackupVerdict.Invalid("La copia está dañada (revisión de integridad: ${i.integrity.take(80)}).")
        i.schemaVersion > currentSchemaVersion ->
            BackupVerdict.Invalid("La copia es de una versión más nueva de la app (${i.schemaVersion}). Actualiza la app antes de restaurarla.")
        i.schemaVersion < MIN_SCHEMA_VERSION ->
            BackupVerdict.Invalid("La copia es de una versión demasiado antigua (${i.schemaVersion}).")
        !i.tables.containsAll(REQUIRED_TABLES) ->
            BackupVerdict.Invalid("A la copia le faltan tablas: ${(REQUIRED_TABLES - i.tables).sorted().joinToString()}.")
        else -> BackupVerdict.Restorable(i, needsMigration = i.schemaVersion < currentSchemaVersion)
    }

    fun confirmationMatches(typed: String): Boolean = typed.trim() == CONFIRMATION_WORD

    /**
     * Con qué identidad de teléfono queda la base restaurada. El servidor identifica cada
     * operación por (device_id, número de secuencia): mezclar dos historias con el mismo
     * device_id produciría números repetidos.
     *
     * - Misma identidad: se conserva la actual y la secuencia sigue desde la más alta.
     * - Teléfono nuevo (nunca envió nada): adopta la identidad de la copia, como si fuera
     *   el teléfono original (caso típico: teléfono perdido o cambiado).
     * - Dos teléfonos con historia propia: no se restaura.
     */
    fun identity(currentDeviceId: String?, currentHasSentData: Boolean, backupDeviceId: String?): BackupIdentity = when {
        backupDeviceId == null || currentDeviceId == null || backupDeviceId == currentDeviceId -> BackupIdentity.KEEP_CURRENT
        !currentHasSentData -> BackupIdentity.ADOPT_BACKUP
        else -> BackupIdentity.FOREIGN_WITH_HISTORY
    }

    const val FOREIGN_DEVICE_MESSAGE =
        "La copia es de otro teléfono y este ya envió datos al servidor. Restaurarla mezclaría las historias de dos teléfonos, así que no se permite."
}

enum class BackupIdentity { KEEP_CURRENT, ADOPT_BACKUP, FOREIGN_WITH_HISTORY }
