package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.Migrations
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.SettingEntity
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.OperationType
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
 * Migración 3 → 4 a partir del esquema v3 real exportado (`app/schemas/.../3.json`):
 * Room valida el esquema resultante y se comprueba que nada existente cambia, que
 * cada uso de ticket recibe su UUID y que el trigger de autor funciona.
 */
@RunWith(RobolectricTestRunner::class)
class Migration3To4Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-3-4-test.db"
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        createVersion3WithData()
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun existingDataSurvivesAndNewColumnsAreEmpty() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }

        val tariff = database.tariffDao().getById(1)!!
        assertEquals(1200L, tariff.unitPriceMinor)
        assertNull(tariff.remoteUuid)
        assertNull(tariff.remoteVersion)
        assertNull(database.paymentMethodDao().getById(1)!!.remoteUuid)

        // Los usos existentes reciben un UUID propio, pero no se encolan.
        val uses = database.specialTicketDao().usesForStay(1)
        assertEquals(1, uses.size)
        assertTrue(Uuids.isValid(uses.single().uuid))
        assertEquals(0, database.syncOperationDao().countAll())
    }

    @Test
    fun auditRowsTakeTheVerifiedOperatorAsAuthor() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }
        val log = database.operationLogDao()

        log.insert(OperationLogEntity(type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = 1, details = "sin_sesion"))
        assertNull(log.latest(1).single().actorUserRef)

        val user = Uuids.random()
        database.settingDao().upsertAll(listOf(SettingEntity(Migrations.OPERATOR_USER_KEY, user, 2)))
        log.insert(OperationLogEntity(type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = 3, details = "con_sesion"))
        assertEquals(user, log.latest(1).single().actorUserRef)

        // Un autor explícito no se reemplaza.
        val other = Uuids.random()
        log.insert(OperationLogEntity(type = OperationType.SETTINGS_CHANGED, stayId = null, paymentId = null, at = 4, details = "explicito", actorUserRef = other))
        assertEquals(other, log.latest(1).single().actorUserRef)
    }

    private fun createVersion3WithData() {
        val schema = JSONObject(File(SCHEMA_V3).readText()).getJSONObject("database")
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
                "INSERT INTO special_ticket (id,name,mode,priceMinor,usesCount,validFrom,validationCode,active,createdAt,updatedAt,uuid) " +
                    "VALUES(1,'Evento','FLAT_PRICE',500,1,0,'ESPCODE1',1,0,0,'${Uuids.random()}')"
            )
            raw.execSQL(
                "INSERT INTO stay (id,publicCode,plate,plateRaw,entryAt,exitAt,type,status,tariffId,tariffVersion,tariffSnapshot,totalMinor,paidMinor,balanceMinor,printStatus,createdAt,updatedAt,uuid,deviceId,specialTicketId) " +
                    "VALUES(1,'CERRADO1','AB1234','AB1234',$ENTRY_AT,${ENTRY_AT + 3_600_000},'NORMAL','CLOSED',1,1,'v=1;legado',500,500,0,'CONFIRMED',$ENTRY_AT,$ENTRY_AT,'${Uuids.random()}','dispositivo',1)"
            )
            raw.execSQL("INSERT INTO special_ticket_use (id,ticketId,stayId,usedAt) VALUES(1,1,1,${ENTRY_AT + 3_600_000})")
            raw.version = 3
        } finally {
            raw.close()
        }
    }

    private companion object {
        const val SCHEMA_V3 = "schemas/com.estacionamiento.app.data.db.AppDatabase/3.json"
        const val ENTRY_AT = 1_700_000_000_000L
    }
}
