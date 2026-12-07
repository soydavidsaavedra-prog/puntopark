package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.Migrations
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.PaymentVerification
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.sync.RecordSyncStatus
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
 * Migración 1 → 2 a partir del esquema v1 real exportado (`app/schemas/.../1.json`):
 * se crea un archivo v1 con datos, se abre con la app actual (Room aplica la
 * migración y valida el esquema resultante contra las entidades) y se
 * comprueba que no se perdió ni cambió nada.
 */
@RunWith(RobolectricTestRunner::class)
class MigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-test.db"
    private val now = 1_700_000_900_000L
    private val clock = TimeSource { now }
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        createVersion1WithData()
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun migrationKeepsStaysPaymentsAndAuditIntact() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }

        val active = database.stayDao().getByPublicCode("ACTIVO01")!!
        val closed = database.stayDao().getByPublicCode("CERRADO1")!!
        assertEquals(StayStatus.ACTIVE, active.status)
        assertEquals(StayStatus.CLOSED, closed.status)
        assertEquals(ENTRY_AT, closed.entryAt)
        assertEquals(ENTRY_AT + 3_600_000, closed.exitAt)
        assertEquals(1500L, closed.totalMinor)
        assertEquals(1500L, closed.paidMinor)
        assertEquals(0L, closed.balanceMinor)
        assertEquals("v=1;legado", closed.tariffSnapshot)

        // Identidad nueva: UUID válido y distinto por registro, mismo dispositivo.
        val deviceId = database.settingDao().getValue(Migrations.DEVICE_ID_KEY)!!
        assertTrue(Uuids.isValid(deviceId))
        assertTrue(Uuids.isValid(active.uuid) && Uuids.isValid(closed.uuid))
        assertTrue(active.uuid != closed.uuid)
        assertEquals(deviceId, active.deviceId)
        // Usuario y turno pendientes: no se inventan.
        assertNull(closed.entryUserRef); assertNull(closed.exitUserRef); assertNull(closed.entryShiftRef)

        val payment = database.paymentDao().forStay(closed.id).single()
        assertEquals(1500L, payment.amountMinor)
        assertEquals("pago-legado", payment.idempotencyKey)
        assertEquals(PaymentVerification.UNCLASSIFIED, payment.verification)
        assertTrue(Uuids.isValid(payment.uuid))
        assertNull(payment.userRef)
        assertEquals(PaymentMethodKind.UNSPECIFIED, database.paymentMethodDao().getById(payment.methodId)!!.kind)

        val audit = database.operationLogDao().forStay(closed.id)
        assertEquals(1, audit.size)
        assertEquals("registro original", audit.single().details)
        assertEquals(deviceId, audit.single().deviceId)
        assertNull(audit.single().actorUserRef)

        assertEquals(1, database.printJobDao().forStay(closed.id).size)
        // La cola nace vacía: lo anterior queda «solo local», nunca «sincronizado».
        assertEquals(0, database.syncOperationDao().countAll())
        assertEquals(RecordSyncStatus.LOCAL_ONLY, SyncOutbox(database, clock).statusForStay(closed.uuid))
    }

    @Test
    fun legacyActiveStayCanBeChargedAfterMigration() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }
        // Tras actualizar, cobrar exige sesión y caja abierta como cualquier operación.
        TestSession.signInWithOpenShift(database, clock)
        val stays = StayRepository(database, clock)
        val active = database.stayDao().getByPublicCode("ACTIVO01")!!

        val r = stays.checkout(CheckoutRequest(active.id, now, Money(150), 1, null, "k-post"), false, CurrencySpec.CLP)
        val receipt = (r as AppResult.Ok).value
        assertEquals(StayStatus.CLOSED, receipt.stay.status)
        assertEquals(PaymentVerification.UNCLASSIFIED, receipt.payment!!.verification)

        val ops = database.syncOperationDao().forStay(active.uuid)
        assertEquals(listOf(SyncOperationType.PAYMENT_REGISTERED, SyncOperationType.STAY_CLOSED), ops.map { it.type })
        // Sin operación de ingreso en cola (estancia anterior a la cola): no se inventa una referencia.
        assertTrue(ops.all { it.causationOperationId == null })
        // El cierre histórico no cambió.
        assertEquals(1500L, database.stayDao().getByPublicCode("CERRADO1")!!.totalMinor)
    }

    /** Crea el archivo tal como lo dejaba la versión 0.3.x de la app (esquema v1). */
    private fun createVersion1WithData() {
        val schema = JSONObject(File(SCHEMA_V1).readText()).getJSONObject("database")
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
            raw.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '${schema.getString("identityHash")}')"
            )

            raw.execSQL("INSERT INTO app_setting VALUES('parking_name','Parking Prueba',0),('currency_code','CLP',0),('currency_decimals','0',0),('setup_completed','true',0)")
            raw.execSQL(
                "INSERT INTO tariff (id,name,mode,unitPriceMinor,unitMinutes,fractionMinutes,graceMinutes,graceMode,roundingStep,rounding,validFrom,active,version,createdAt,updatedAt) " +
                    "VALUES(1,'Prueba','PER_MINUTE',10,1,1,0,'ALWAYS_DEDUCTED',1,'UP',0,1,1,0,0)"
            )
            raw.execSQL("INSERT INTO payment_method (id,name,active,sortOrder,createdAt) VALUES(1,'Metodo A',1,0,0)")
            raw.execSQL(
                "INSERT INTO stay (id,publicCode,plate,plateRaw,entryAt,exitAt,type,status,tariffId,tariffVersion,tariffSnapshot,totalMinor,paidMinor,balanceMinor,chargeBreakdown,printStatus,createdAt,updatedAt) " +
                    "VALUES(1,'CERRADO1','AB1234','AB-12 34',$ENTRY_AT,${ENTRY_AT + 3_600_000},'NORMAL','CLOSED',1,1,'v=1;legado',1500,1500,0,'TOTAL','CONFIRMED',$ENTRY_AT,$ENTRY_AT)"
            )
            raw.execSQL(
                "INSERT INTO stay (id,publicCode,plate,plateRaw,entryAt,type,status,tariffId,tariffVersion,tariffSnapshot,paidMinor,printStatus,createdAt,updatedAt) " +
                    "VALUES(2,'ACTIVO01','CD5678','CD5678',${now - 15 * 60_000},'NORMAL','ACTIVE',1,1,'${ACTIVE_SNAPSHOT}',0,'CONFIRMED',$ENTRY_AT,$ENTRY_AT)"
            )
            raw.execSQL(
                "INSERT INTO payment (stayId,amountMinor,methodId,methodName,paidAt,status,idempotencyKey,createdAt) " +
                    "VALUES(1,1500,1,'Metodo A',${ENTRY_AT + 3_600_000},'CONFIRMED','pago-legado',${ENTRY_AT + 3_600_000})"
            )
            raw.execSQL("INSERT INTO operation_log (type,stayId,at,details) VALUES('STAY_CREATED',1,$ENTRY_AT,'registro original')")
            raw.execSQL(
                "INSERT INTO print_job (stayId,documentType,copyNumber,status,attempts,createdAt,updatedAt) " +
                    "VALUES(1,'ENTRY_TICKET',1,'CONFIRMED',1,$ENTRY_AT,$ENTRY_AT)"
            )
            raw.version = 1
        } finally {
            raw.close()
        }
    }

    private companion object {
        const val SCHEMA_V1 = "schemas/com.estacionamiento.app.data.db.AppDatabase/1.json"
        const val ENTRY_AT = 1_700_000_000_000L
    }

    // Instantánea de tarifa válida para cobrar la estancia activa con el código actual.
    private val ACTIVE_SNAPSHOT: String = com.estacionamiento.domain.tariff.TariffSnapshotCodec.encode(
        com.estacionamiento.domain.tariff.TariffParams(
            1, 1, "Prueba", com.estacionamiento.domain.model.TariffMode.PER_MINUTE, Money(10), 1, 1, 0,
            com.estacionamiento.domain.model.GraceMode.ALWAYS_DEDUCTED, null, null, 1,
            com.estacionamiento.domain.model.AmountRounding.UP,
        )
    )
}
