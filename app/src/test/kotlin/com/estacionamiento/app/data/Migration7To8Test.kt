package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.AuthorizationRequestEntity
import com.estacionamiento.domain.sync.AuthorizationKind
import com.estacionamiento.domain.sync.AuthorizationState
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Migración 7 → 8 desde el esquema v7 real exportado: solo agrega la tabla vacía de
 * solicitudes de autorización. La caja y su movimiento quedan iguales y la tabla nueva acepta
 * una solicitud.
 */
@RunWith(RobolectricTestRunner::class)
class Migration7To8Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-7-8-test.db"
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        createVersion7WithOpenShiftAndWithdrawal()
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun addsAnEmptyRequestTableAndKeepsEverything() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }
        val m = database.shiftDao().movements(1).single()
        assertEquals(1_000L, m.amountMinor)
        assertEquals("Banco PRUEBA", m.reason)
        assertEquals(0, database.authorizationRequestDao().inStates(AuthorizationState.entries.map { it.name }).size)
        val id = database.authorizationRequestDao().insert(
            AuthorizationRequestEntity(
                kind = AuthorizationKind.STAY_VOID, stayId = 1, stayUuid = "5a000000-0000-4000-8000-000000000001",
                reason = "PRUEBA", requesterRef = TestSession.OWNER, deviceId = "dispositivo", requestedAt = 3,
                state = AuthorizationState.PENDING_SEND, updatedAt = 3,
            )
        )
        assertEquals(AuthorizationState.PENDING_SEND, database.authorizationRequestDao().getById(id)!!.state)
    }

    private fun createVersion7WithOpenShiftAndWithdrawal() {
        val schema = JSONObject(File(SCHEMA_V7).readText()).getJSONObject("database")
        val file = context.getDatabasePath(dbName).apply { parentFile?.mkdirs() }
        val raw = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val table = e.getString("tableName")
                raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = e.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) {
                    raw.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
            raw.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '${schema.getString("identityHash")}')")
            raw.execSQL(
                "INSERT INTO shift (id,uuid,deviceId,status,openedAt,openingFloatMinor,userRef,openedByName) " +
                    "VALUES(1,'5f000000-0000-4000-8000-000000000001','dispositivo','OPEN',1,10000,'${TestSession.OWNER}','Dueño PRUEBA')"
            )
            raw.execSQL(
                "INSERT INTO cash_movement (id,uuid,shiftId,type,amountMinor,reason,at) " +
                    "VALUES(1,'3c000000-0000-4000-8000-000000000001',1,'WITHDRAWAL',1000,'Banco PRUEBA',2)"
            )
            raw.version = 7
        } finally {
            raw.close()
        }
    }

    private companion object {
        const val SCHEMA_V7 = "schemas/com.estacionamiento.app.data.db.AppDatabase/7.json"
    }
}
