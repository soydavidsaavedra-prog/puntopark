package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.Migrations
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.SpecialTicketIssueStatus
import com.estacionamiento.domain.model.StayStatus
import kotlinx.coroutines.flow.first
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
 * Migración 2 → 3 a partir del esquema v2 real exportado (`app/schemas/.../2.json`):
 * Room valida el esquema resultante contra las entidades y se comprueba que los
 * datos existentes quedan intactos y las columnas nuevas con valores seguros.
 */
@RunWith(RobolectricTestRunner::class)
class Migration2To3Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-2-3-test.db"
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        createVersion2WithData()
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun existingDataSurvivesAndNewColumnsHaveSafeDefaults() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }

        val tariff = database.tariffDao().getById(1)!!
        assertEquals(0L, tariff.initialAmountMinor)
        assertNull(tariff.minAmountMinor)
        assertNull(tariff.vehicleTypeId)
        assertEquals(1200L, tariff.unitPriceMinor)

        val stay = database.stayDao().getByPublicCode("CERRADO1")!!
        assertEquals(StayStatus.CLOSED, stay.status)
        assertEquals(1200L, stay.totalMinor)
        assertNull(stay.vehicleTypeId); assertNull(stay.vehicleTypeName); assertNull(stay.pricingSource)

        val payment = database.paymentDao().forStay(stay.id).single()
        assertEquals(PaymentStatus.CONFIRMED, payment.status)
        assertNull(payment.voidedAt); assertNull(payment.voidReason)

        // Cada ticket especial existente recibe su propio UUID y queda vigente.
        val t1 = database.specialTicketDao().getById(1)!!
        val t2 = database.specialTicketDao().getById(2)!!
        assertTrue(Uuids.isValid(t1.uuid) && Uuids.isValid(t2.uuid))
        assertTrue(t1.uuid != t2.uuid)
        assertEquals(SpecialTicketIssueStatus.ACTIVE, t1.status)
        assertEquals("ESPCODE1", t1.validationCode)

        val agreement = database.agreementDao().getById(1)!!
        assertEquals("Convenio legado", agreement.name)
        assertNull(agreement.code); assertNull(agreement.vehicleTypeId)

        assertEquals(Migrations.DEFAULT_VEHICLE_TYPES.toSet(), database.vehicleTypeDao().observeAll().first().map { it.name }.toSet())
        assertEquals(0, database.shiftDao().observeLatest(10).first().size)
    }

    private fun createVersion2WithData() {
        val schema = JSONObject(File(SCHEMA_V2).readText()).getJSONObject("database")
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
                "INSERT INTO tariff (id,name,mode,unitPriceMinor,unitMinutes,fractionMinutes,graceMinutes,graceMode,roundingStep,rounding,validFrom,active,version,createdAt,updatedAt) " +
                    "VALUES(1,'Prueba','PER_BLOCK',1200,60,60,0,'ALWAYS_DEDUCTED',1,'UP',0,1,1,0,0)"
            )
            raw.execSQL("INSERT INTO payment_method (id,name,active,sortOrder,createdAt,kind) VALUES(1,'Metodo A',1,0,0,'CASH')")
            raw.execSQL(
                "INSERT INTO agreement (id,name,kind,value,validFrom,active,createdAt,updatedAt) VALUES(1,'Convenio legado','PERCENT_DISCOUNT',1000,0,1,0,0)"
            )
            raw.execSQL(
                "INSERT INTO special_ticket (id,name,mode,priceMinor,usesCount,validFrom,validationCode,active,createdAt,updatedAt) " +
                    "VALUES(1,'Evento','FLAT_PRICE',500,0,0,'ESPCODE1',1,0,0),(2,'Cortesia','FREE',0,0,0,'ESPCODE2',1,0,0)"
            )
            raw.execSQL(
                "INSERT INTO stay (id,publicCode,plate,plateRaw,entryAt,exitAt,type,status,tariffId,tariffVersion,tariffSnapshot,totalMinor,paidMinor,balanceMinor,printStatus,createdAt,updatedAt,uuid,deviceId) " +
                    "VALUES(1,'CERRADO1','AB1234','AB1234',$ENTRY_AT,${ENTRY_AT + 3_600_000},'NORMAL','CLOSED',1,1,'v=1;legado',1200,1200,0,'CONFIRMED',$ENTRY_AT,$ENTRY_AT,'${Uuids.random()}','dispositivo')"
            )
            raw.execSQL(
                "INSERT INTO payment (stayId,amountMinor,methodId,methodName,paidAt,status,idempotencyKey,createdAt,uuid,deviceId) " +
                    "VALUES(1,1200,1,'Metodo A',${ENTRY_AT + 3_600_000},'CONFIRMED','pago-v2',${ENTRY_AT + 3_600_000},'${Uuids.random()}','dispositivo')"
            )
            raw.version = 2
        } finally {
            raw.close()
        }
    }

    private companion object {
        const val SCHEMA_V2 = "schemas/com.estacionamiento.app.data.db.AppDatabase/2.json"
        const val ENTRY_AT = 1_700_000_000_000L
    }
}
