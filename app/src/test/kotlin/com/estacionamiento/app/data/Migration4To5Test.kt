package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.ShiftStatus
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Migración 4 → 5 desde el esquema v4 real exportado: los turnos existentes conservan sus
 * importes; los cierres anteriores quedan sin reporte guardado (no se inventa uno).
 */
@RunWith(RobolectricTestRunner::class)
class Migration4To5Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-4-5-test.db"
    private var db: AppDatabase? = null
    private val clock = TimeSource { 1_700_100_000_000L }
    private val closedUuid = Uuids.random()

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        createVersion4WithShifts()
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun existingShiftsKeepTheirValuesAndOldClosesHaveNoReport() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }
        val closed = database.shiftDao().getByUuid(closedUuid)!!
        assertEquals(ShiftStatus.CLOSED, closed.status)
        assertEquals(-200L, closed.differenceMinor)
        assertNull(closed.closeReport)
        assertNull(closed.openedByName)
        val open = database.shiftDao().open()!!
        assertEquals(5_000L, open.openingFloatMinor)

        val shifts = ShiftRepository(database, clock, SyncOutbox(database, clock))
        TestSession.signIn(database, clock)
        val r = shifts.closeReport(closed.id)
        assertTrue(r is AppResult.Err && r.error.message.contains("antes de que existieran"))
    }

    private fun createVersion4WithShifts() {
        val schema = JSONObject(File(SCHEMA_V4).readText()).getJSONObject("database")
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
                "INSERT INTO shift (uuid,deviceId,status,openedAt,openingFloatMinor,closedAt,expectedCashMinor,declaredCashMinor,differenceMinor,closeNote,userRef) " +
                    "VALUES('$closedUuid','dispositivo','CLOSED',1,1000,2,3000,2800,-200,'PRUEBA',NULL)"
            )
            raw.execSQL(
                "INSERT INTO shift (uuid,deviceId,status,openedAt,openingFloatMinor,closedAt,expectedCashMinor,declaredCashMinor,differenceMinor,closeNote,userRef) " +
                    "VALUES('${Uuids.random()}','dispositivo','OPEN',3,5000,NULL,NULL,NULL,NULL,NULL,NULL)"
            )
            raw.version = 4
        } finally {
            raw.close()
        }
    }

    private companion object {
        const val SCHEMA_V4 = "schemas/com.estacionamiento.app.data.db.AppDatabase/4.json"
    }
}
