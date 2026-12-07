package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.toParams
import com.estacionamiento.core.Money
import com.estacionamiento.domain.tariff.TariffTier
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
 * Migración 9 → 10 desde el esquema v9 real exportado: las tarifas existentes quedan
 * sin tramos (cobran igual que antes) y se pueden guardar tramos después.
 */
@RunWith(RobolectricTestRunner::class)
class Migration9To10Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-9-10-test.db"
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        createVersion9WithTariff()
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun existingTariffsHaveNoTiersAndCanGetThem() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }
        val tariff = database.tariffDao().getById(1)!!
        assertNull(tariff.tiers)
        assertTrue(tariff.toParams().tiers.isEmpty())
        assertEquals(900L, tariff.unitPriceMinor)

        database.tariffDao().update(tariff.copy(tiers = "20=500, 40=800, 60=1500"))
        val tiers = database.tariffDao().getById(1)!!.toParams().tiers
        assertEquals(listOf(TariffTier(20, Money(500)), TariffTier(40, Money(800)), TariffTier(60, Money(1500))), tiers)
    }

    private fun createVersion9WithTariff() {
        val schema = JSONObject(File(SCHEMA_V9).readText()).getJSONObject("database")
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
            raw.version = 9
        } finally {
            raw.close()
        }
    }

    private companion object {
        const val SCHEMA_V9 = "schemas/com.estacionamiento.app.data.db.AppDatabase/9.json"
    }
}
