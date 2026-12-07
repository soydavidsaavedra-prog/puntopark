package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.TariffMode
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
 * Migración 5 → 6 desde el esquema v5 real exportado: las tarifas existentes quedan
 * sin modalidad (se eligen a mano, como antes) y la estancia abierta conserva su
 * tarifa, su versión y su instantánea tal cual.
 */
@RunWith(RobolectricTestRunner::class)
class Migration5To6Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-5-6-test.db"
    private var db: AppDatabase? = null
    private val snapshot = "v=1;id=1;ver=3;name=PRUEBA;mode=PER_BLOCK;price=900;unit=30;frac=30;grace=0;" +
        "graceMode=ALWAYS_DEDUCTED;max=;maxWin=;roundStep=1;round=UP"

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        createVersion5WithTariffAndOpenStay()
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun existingTariffsHaveNoModeAndOpenStaysKeepTheirSnapshot() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }
        val tariff = database.tariffDao().getById(1)!!
        assertNull(tariff.quickMode)
        assertEquals(TariffMode.PER_BLOCK, tariff.mode)
        assertEquals(900L, tariff.unitPriceMinor)
        assertEquals(3, tariff.version)
        val stay = database.stayDao().getByPublicCode("ABC123")!!
        assertEquals(StayStatus.ACTIVE, stay.status)
        assertEquals(3, stay.tariffVersion)
        assertEquals(snapshot, stay.tariffSnapshot)
    }

    private fun createVersion5WithTariffAndOpenStay() {
        val schema = JSONObject(File(SCHEMA_V5).readText()).getJSONObject("database")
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
                "INSERT INTO tariff (id,name,mode,unitPriceMinor,unitMinutes,fractionMinutes,graceMinutes,graceMode,roundingStep,rounding," +
                    "validFrom,active,version,createdAt,updatedAt) " +
                    "VALUES(1,'PRUEBA','PER_BLOCK',900,30,30,0,'ALWAYS_DEDUCTED',1,'UP',0,1,3,1,1)"
            )
            raw.execSQL(
                "INSERT INTO stay (publicCode,plate,plateRaw,entryAt,type,status,tariffId,tariffVersion,tariffSnapshot,paidMinor,printStatus," +
                    "createdAt,updatedAt,uuid,deviceId) " +
                    "VALUES('ABC123','PRUEBA1','PRUEBA1',1,'NORMAL','ACTIVE',1,3,'$snapshot',0,'PENDING',1,1,'u-1','dispositivo')"
            )
            raw.version = 5
        } finally {
            raw.close()
        }
    }

    private companion object {
        const val SCHEMA_V5 = "schemas/com.estacionamiento.app.data.db.AppDatabase/5.json"
    }
}
