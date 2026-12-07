package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.AuthorizationStatus
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.PaymentVerification
import com.estacionamiento.domain.model.SyncEntityType
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.sync.InvalidSyncTransitionException
import com.estacionamiento.domain.sync.RecordSyncStatus
import com.estacionamiento.domain.sync.ServerResponse
import com.estacionamiento.domain.sync.SyncTransitions
import com.estacionamiento.domain.tariff.TariffParams
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Cola de sincronización local: transacciones, idempotencia, referencias y recuperación tras cierres. */
@RunWith(RobolectricTestRunner::class)
class SyncOutboxTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "sync-outbox-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox
    private lateinit var stays: StayRepository
    private lateinit var methods: PaymentMethodRepository
    private var tariffId = 0L
    private var methodId = 0L

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        open()
        TestSession.signInWithOpenShift(db, clock)
        tariffId = (TariffRepository(db, clock).save(
            null,
            TariffParams(0, 0, "Prueba", TariffMode.PER_MINUTE, Money(10), 1, 1, 0, GraceMode.ALWAYS_DEDUCTED, null, null, 1, AmountRounding.UP),
        ) as AppResult.Ok).value
        methodId = (methods.add("Metodo A") as AppResult.Ok).value
    }

    private fun open() {
        db = AppDatabase.build(context, dbName)
        outbox = SyncOutbox(db, clock)
        stays = StayRepository(db, clock, outbox)
        methods = PaymentMethodRepository(db, clock)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun enter(plate: String = "AB1234", requestId: String = Uuids.random()) =
        (stays.registerEntry(plate, tariffId, null, requestId) as AppResult.Ok).value as EntryOutcome.Created

    private suspend fun checkout(stayId: Long, amount: Long, key: String, method: Long = methodId) =
        stays.checkout(CheckoutRequest(stayId, now, Money(amount), method, null, key), false, CurrencySpec.CLP)

    @Test
    fun entryIsQueuedTogetherWithTheStay() = runTest {
        val stay = enter().stay
        val ops = db.syncOperationDao().forStay(stay.uuid)
        val op = ops.single()
        assertEquals(SyncOperationType.STAY_ENTRY_REGISTERED, op.type)
        assertEquals(SyncEntityType.STAY, op.entityType)
        assertEquals(stay.uuid, op.entityUuid)
        assertEquals(SyncState.PENDING, op.state)
        assertEquals(0, op.attempts)
        assertEquals(now, op.createdAt)
        assertEquals(outbox.deviceId(), op.deviceId)
        assertEquals(stay.deviceId, op.deviceId)
        // Autor y caja: la cuenta verificada y su caja abierta (sin ellas no se registra).
        assertEquals(TestSession.OWNER, op.actorUserRef)
        assertEquals(db.shiftDao().open()!!.uuid, op.shiftRef)
        assertEquals(AuthorizationStatus.NOT_REQUIRED, op.authorization)
        assertTrue(op.payload.contains("\"publicCode\":\"${stay.publicCode}\""))
        // La auditoría apunta a la misma operación.
        assertEquals(op.operationId, db.operationLogDao().forStay(stay.id).single().operationId)
        assertEquals(RecordSyncStatus.PENDING, outbox.statusForStay(stay.uuid))
    }

    @Test
    fun retryingTheSameEntryRequestDoesNotDuplicate() = runTest {
        val requestId = Uuids.random()
        val first = enter(requestId = requestId)
        val retry = enter(requestId = requestId)
        assertTrue(retry.replayed)
        assertEquals(first.stay.id, retry.stay.id)
        assertEquals(first.printJobId, retry.printJobId)
        assertEquals(requestId, first.stay.uuid)
        assertEquals(1, db.stayDao().countAll())
        assertEquals(1, db.syncOperationDao().countAll())
        assertEquals(1, db.printJobDao().forStay(first.stay.id).size)
    }

    @Test
    fun paymentAndExitReferenceTheirStayAndEntry() = runTest {
        val stay = enter().stay
        now += 30 * 60_000
        val receipt = (checkout(stay.id, 300, "cobro-1") as AppResult.Ok).value
        val ops = db.syncOperationDao().forStay(stay.uuid)
        assertEquals(
            listOf(SyncOperationType.STAY_ENTRY_REGISTERED, SyncOperationType.PAYMENT_REGISTERED, SyncOperationType.STAY_CLOSED),
            ops.map { it.type },
        )
        val entryOp = ops[0].operationId
        assertTrue(ops.all { it.stayUuid == stay.uuid })
        assertEquals(entryOp, ops[1].causationOperationId)
        assertEquals(entryOp, ops[2].causationOperationId)
        assertEquals(receipt.payment!!.uuid, ops[1].entityUuid)
        assertTrue(ops[2].payload.contains("\"paymentUuid\":\"${receipt.payment!!.uuid}\""))
        assertTrue(ops[2].payload.contains("\"totalClp\":300"))
        // Operaciones en orden de creación y con identificadores distintos.
        assertEquals(ops.sortedBy { it.seq }, ops)
        assertEquals(3, ops.map { it.operationId }.toSet().size)

        // Reintento del mismo cobro: ni pago ni operaciones nuevas.
        val replay = (checkout(stay.id, 300, "cobro-1") as AppResult.Ok).value
        assertTrue(replay.replayed)
        assertEquals(1, db.paymentDao().countAll())
        assertEquals(3, db.syncOperationDao().countAll())
    }

    @Test
    fun failedOperationLeavesNoQueuedOperation() = runTest {
        TariffRepository(db, clock).setActive(tariffId, false)
        assertTrue(stays.registerEntry("AB1234", tariffId, null) is AppResult.Err)
        assertEquals(0, db.syncOperationDao().countAll())

        TariffRepository(db, clock).setActive(tariffId, true)
        val stay = enter().stay
        methods.setActive(methodId, false)
        now += 10 * 60_000
        assertTrue(checkout(stay.id, 100, "k-falla") is AppResult.Err)
        assertEquals(1, db.syncOperationDao().countAll()) // solo el ingreso
        assertEquals(0, db.paymentDao().countAll())
    }

    @Test
    fun pendingQueueSurvivesForcedCloseAndKeepsOperationIds() = runTest {
        val a = enter("AAA111").stay
        val b = enter("BBB222").stay
        val opA = db.syncOperationDao().forStay(a.uuid).single().operationId
        val opB = db.syncOperationDao().forStay(b.uuid).single().operationId
        outbox.beginAttempt(opA) // la app muere a mitad del envío de A

        db.close() // cierre forzado / reinicio / batería agotada
        now += 60 * 60_000
        open()

        assertEquals(1, outbox.recoverInterrupted())
        val recovered = outbox.get(opA)!!
        assertEquals(SyncState.PENDING, recovered.state)
        assertEquals(1, recovered.attempts)
        assertEquals(SyncTransitions.INTERRUPTED_MESSAGE, recovered.lastError)
        // Nada desapareció y el orden se conserva; los ids son los mismos.
        assertEquals(listOf(opA, opB), outbox.nextPending().map { it.operationId })

        outbox.beginAttempt(opA)
        outbox.recordFailure(opA, "Sin conexión")
        val retried = outbox.get(opA)!!
        assertEquals(opA, retried.operationId)
        assertEquals(2, retried.attempts)
        assertEquals(now, retried.lastAttemptAt)
        assertEquals("Sin conexión", retried.lastError)
        assertEquals(1, db.syncOperationDao().forStay(a.uuid).size)
    }

    @Test
    fun onlyAServerAcknowledgementMarksAnOperationSynced() = runTest {
        val stay = enter().stay
        val op = db.syncOperationDao().forStay(stay.uuid).single().operationId
        try {
            outbox.applyResponse(op, ServerResponse.Accepted(op, "srv-1")) // sin haberla enviado
            fail("Se marcó como sincronizada una operación no enviada")
        } catch (expected: InvalidSyncTransitionException) {
        }
        assertEquals(SyncState.PENDING, outbox.get(op)!!.state)

        outbox.beginAttempt(op)
        outbox.applyResponse(op, ServerResponse.Duplicate(op, "srv-1"))
        val synced = outbox.get(op)!!
        assertEquals(SyncState.SYNCED, synced.state)
        assertEquals(now, synced.acknowledgedAt)
        assertEquals(RecordSyncStatus.SYNCED, outbox.statusForStay(stay.uuid))
        assertTrue(outbox.nextPending().isEmpty())
        // La sincronización no toca los datos de la estancia.
        assertEquals(stay, db.stayDao().getById(stay.id))
    }

    @Test
    fun paymentVerificationDependsOnMethodKindAndIsNeverVerified() = runTest {
        val cash = (methods.add("Efectivo", PaymentMethodKind.CASH) as AppResult.Ok).value
        val transfer = (methods.add("Transferencia", PaymentMethodKind.ELECTRONIC) as AppResult.Ok).value
        val results = listOf(cash, transfer, methodId).mapIndexed { i, m ->
            val stay = enter("PAT00$i").stay
            now += 10 * 60_000
            (checkout(stay.id, 100, "v$i", m) as AppResult.Ok).value.payment!!.verification
        }
        assertEquals(
            listOf(PaymentVerification.CASH_RECEIVED, PaymentVerification.DECLARED_UNVERIFIED, PaymentVerification.UNCLASSIFIED),
            results,
        )
        // Reclasificar el método no cambia pagos ya registrados.
        methods.setKind(methodId, PaymentMethodKind.CASH)
        assertEquals(PaymentVerification.UNCLASSIFIED, db.paymentDao().getByIdempotencyKey("v2")!!.verification)
    }

    @Test
    fun sensitiveActionsAreQueuedWithoutPretendingAuthorization() = runTest {
        val a = enter("AAA111").stay
        val b = enter("BBB222").stay
        stays.voidStay(a.id, "Registro de prueba")
        stays.correctPlate(b.id, "BBB223", "Error de lectura")
        val void = db.syncOperationDao().forStay(a.uuid).last()
        val fix = db.syncOperationDao().forStay(b.uuid).last()
        assertEquals(SyncOperationType.STAY_VOIDED, void.type)
        assertEquals(SyncOperationType.STAY_PLATE_CORRECTED, fix.type)
        assertEquals(AuthorizationStatus.REQUIRED_NOT_REQUESTED, void.authorization)
        assertEquals(AuthorizationStatus.REQUIRED_NOT_REQUESTED, fix.authorization)
        assertTrue(fix.payload.contains("\"plateBefore\":\"BBB222\""))
        // Los registros originales siguen ahí.
        assertEquals(2, db.stayDao().countAll())
    }
}
