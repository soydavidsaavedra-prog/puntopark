package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.cash.MoveState
import com.estacionamiento.domain.model.CashMovementType
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Migración 6 → 7 desde el esquema v6 real exportado: un retiro registrado antes de los
 * estados conserva importe y motivo, queda sin dato de revisión y se cuenta como hasta
 * entonces (confirmado), así el arqueo de una caja abierta durante la actualización no cambia.
 */
@RunWith(RobolectricTestRunner::class)
class Migration6To7Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-6-7-test.db"
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        createVersion6WithOpenShiftAndWithdrawal()
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun anExistingWithdrawalKeepsItsDataAndWaitsForItsExecution() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }
        val m = database.shiftDao().movements(1).single()
        assertEquals(CashMovementType.WITHDRAWAL, m.type)
        assertEquals(1_000L, m.amountMinor)
        assertEquals("Banco PRUEBA", m.reason)
        assertNull(m.registeredByStaff)
        assertNull(m.reviewDecision)
        assertNull(m.executed)
        val time = TimeSource { 1_700_000_000_000L }
        val shifts = ShiftRepository(database, time, SyncOutbox(database, time))
        TestSession.signIn(database, time)
        val v = shifts.view(1)!!
        // Sin ejecución confirmada no es efectivo que salió (reglas del 28-10): se ve aparte.
        assertEquals(MoveState.PENDING_REVIEW, v.movements.single().state)
        assertEquals(10_000L, v.summary.expectedCash.minor)
        assertEquals(1_000L, v.summary.unconfirmedOut.minor)
    }

    private fun createVersion6WithOpenShiftAndWithdrawal() {
        val schema = JSONObject(File(SCHEMA_V6).readText()).getJSONObject("database")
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
            raw.version = 6
        } finally {
            raw.close()
        }
    }

    private companion object {
        const val SCHEMA_V6 = "schemas/com.estacionamiento.app.data.db.AppDatabase/6.json"
    }
}
