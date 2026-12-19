package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.AUTHORIZATION_EXPIRED
import com.estacionamiento.app.data.repository.AuthorizationRepository
import com.estacionamiento.app.data.repository.DUPLICATE_NEEDS_SUPERVISOR
import com.estacionamiento.app.data.repository.DashboardRepository
import com.estacionamiento.app.data.repository.EXIT_WITH_BALANCE_NEEDS_OWNER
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
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.AuthorizationStatus
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.sync.AuthorizationKind
import com.estacionamiento.domain.sync.AuthorizationSendResult
import com.estacionamiento.domain.sync.AuthorizationState
import com.estacionamiento.domain.sync.ServerAuthorization
import com.estacionamiento.domain.tariff.TariffParams
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Ciclo de una autorización en el teléfono, sobre Room real con datos de PRUEBA: pedir no
 * cambia nada; solo una decisión AUTHORIZED del servidor aplica la acción, una vez, con la
 * operación AUTHORIZED que nombra la solicitud; si el registro cambió, no se aplica.
 */
@RunWith(RobolectricTestRunner::class)
class AuthorizationFlowRoomTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "authorization-flow-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var stays: StayRepository
    private lateinit var auth: AuthorizationRepository
    private var tariffId = 0L
    private var methodId = 0L

    private val employee = "e0000000-0000-4000-8000-0000000000e1"

    private val hourly = TariffParams(
        tariffId = 0, version = 0, name = "Prueba hora", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(1000), unitMinutes = 60, fractionMinutes = 60,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        val outbox = SyncOutbox(db, clock)
        stays = StayRepository(db, clock, outbox)
        auth = AuthorizationRepository(db, clock, stays, outbox)
        TestSession.signIn(db, clock)
        tariffId = (TariffRepository(db, clock).save(null, hourly) as AppResult.Ok).value
        methodId = (PaymentMethodRepository(db, clock).add("PRUEBA Efectivo") as AppResult.Ok).value
        TestSession.handOver(db, clock, employee, "Empleado PRUEBA", StaffRole.EMPLOYEE)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random(), null) as AppResult.Ok).value as EntryOutcome.Created).stay

    private suspend fun queue() = db.syncOperationDao().nextPending(100)

    private suspend fun authorize(uuid: String) {
        auth.recordSend(uuid, AuthorizationSendResult.Stored("PENDING_AUTHORIZATION"))
        auth.recordServer(ServerAuthorization(uuid, "AUTHORIZED", "PRUEBA ok", null))
    }

    @Test
    fun requestingChangesNothingUntilAuthorized() = runTest {
        val stay = enter("AB1234")
        val before = queue().size
        val r = (auth.requestStayVoid(stay.id, "PRUEBA entró por error") as AppResult.Ok).value
        assertEquals(AuthorizationState.PENDING_SEND, r.state)
        assertEquals(employee, r.requesterRef)
        assertEquals(StayStatus.ACTIVE, db.stayDao().getById(stay.id)!!.status)
        assertEquals("pedir no encola ninguna operación", before, queue().size)

        // Enviada y aún sin decidir: aplicar no hace nada.
        auth.recordSend(r.uuid, AuthorizationSendResult.Stored("PENDING_AUTHORIZATION"))
        assertEquals(0, auth.applyAuthorized())
        assertTrue(auth.applyOne(r.id) is AppResult.Err)
        assertEquals(StayStatus.ACTIVE, db.stayDao().getById(stay.id)!!.status)
    }

    @Test
    fun anAuthorizedVoidIsAppliedOnceWithItsRequestId() = runTest {
        val stay = enter("AB1234")
        val r = (auth.requestStayVoid(stay.id, "PRUEBA entró por error") as AppResult.Ok).value
        authorize(r.uuid)
        assertEquals(1, auth.applyAuthorized())
        assertEquals(StayStatus.VOIDED, db.stayDao().getById(stay.id)!!.status)
        val applied = db.authorizationRequestDao().getById(r.id)!!
        assertEquals(AuthorizationState.APPLIED, applied.state)
        val op = queue().single { it.type == SyncOperationType.STAY_VOIDED }
        assertEquals(applied.appliedOperationId, op.operationId)
        assertEquals(AuthorizationStatus.AUTHORIZED, op.authorization)
        assertEquals(r.uuid, JSONObject(op.payload).getString("authorizationRequestId"))
        assertEquals("sale a nombre de quien la pidió", employee, op.actorUserRef)

        // Una segunda pasada (o un segundo toque) no la vuelve a aplicar.
        assertEquals(0, auth.applyAuthorized())
        assertTrue(auth.applyOne(r.id) is AppResult.Err)
        assertEquals(1, queue().count { it.type == SyncOperationType.STAY_VOIDED })
        // Y lo que diga después el servidor no la mueve de APLICADA.
        auth.recordServer(ServerAuthorization(r.uuid, "APPLIED", null, op.operationId))
        assertEquals(AuthorizationState.APPLIED, db.authorizationRequestDao().getById(r.id)!!.state)
    }

    @Test
    fun rejectedOrExpiredIsNeverApplied() = runTest {
        val a = enter("AB1234")
        val b = enter("CD5678")
        val ra = (auth.requestStayVoid(a.id, "PRUEBA uno") as AppResult.Ok).value
        val rb = (auth.requestStayVoid(b.id, "PRUEBA dos") as AppResult.Ok).value
        auth.recordSend(ra.uuid, AuthorizationSendResult.Stored("PENDING_AUTHORIZATION"))
        auth.recordSend(rb.uuid, AuthorizationSendResult.Stored("PENDING_AUTHORIZATION"))
        auth.recordServer(ServerAuthorization(ra.uuid, "REJECTED", "PRUEBA no corresponde", null))
        auth.recordServer(ServerAuthorization(rb.uuid, "EXPIRED", null, null))
        // Una decisión tardía no revive una rechazada.
        auth.recordServer(ServerAuthorization(ra.uuid, "AUTHORIZED", null, null))
        assertEquals(0, auth.applyAuthorized())
        assertEquals(AuthorizationState.REJECTED, db.authorizationRequestDao().getById(ra.id)!!.state)
        assertEquals("PRUEBA no corresponde", db.authorizationRequestDao().getById(ra.id)!!.decisionNote)
        assertEquals(AuthorizationState.EXPIRED, db.authorizationRequestDao().getById(rb.id)!!.state)
        assertEquals(StayStatus.ACTIVE, db.stayDao().getById(a.id)!!.status)
        assertEquals(StayStatus.ACTIVE, db.stayDao().getById(b.id)!!.status)
    }

    @Test
    fun deferredStaysPendingAndAPermanentErrorFails() = runTest {
        val stay = enter("AB1234")
        val r = (auth.requestStayVoid(stay.id, "PRUEBA espera") as AppResult.Ok).value
        auth.recordSend(r.uuid, AuthorizationSendResult.Deferred("estancia_aun_no_recibida"))
        assertEquals(AuthorizationState.PENDING_SEND, db.authorizationRequestDao().getById(r.id)!!.state)
        assertEquals(listOf(r.uuid), auth.toSend(employee).map { it.id })
        auth.recordSendFailure(r.uuid, "Sin conexión", permanent = false)
        assertEquals(AuthorizationState.PENDING_SEND, db.authorizationRequestDao().getById(r.id)!!.state)
        auth.recordSendFailure(r.uuid, "El servidor respondió 400: La estadía ya no está activa", permanent = true)
        assertEquals(AuthorizationState.FAILED, db.authorizationRequestDao().getById(r.id)!!.state)
    }

    @Test
    fun aRequestedVoidPausesTheStayUntilItIsDecided() = runTest {
        val stay = enter("AB1234")
        val other = enter("CD5678")
        val r = (auth.requestStayVoid(stay.id, "PRUEBA entró por error") as AppResult.Ok).value
        assertEquals("fuera de vehículos dentro", listOf(other.id), stays.activeWithOrigin.first().map { it.stay.id })
        val paused = stays.paused.first().single()
        assertEquals(stay.id, paused.stay.id)
        assertEquals("el tiempo queda en la hora del pedido", r.requestedAt, paused.since)
        assertEquals(1, DashboardRepository(db, stays.pausedSince).observe().first().activeVehicles)
        assertTrue(stays.searchActiveByPlate("AB12").isEmpty())
        now += 60 * 60_000
        assertTrue(stays.quote(stay.id, now) is AppResult.Err)
        assertTrue(stays.checkout(CheckoutRequest(stay.id, now, Money(1000), methodId, null, Uuids.random()), false, CurrencySpec.CLP) is AppResult.Err)

        // Rechazada: vuelve a la lista y se cobra normal.
        auth.recordSend(r.uuid, AuthorizationSendResult.Stored("PENDING_AUTHORIZATION"))
        auth.recordServer(ServerAuthorization(r.uuid, "REJECTED", "PRUEBA no", null))
        assertEquals(setOf(stay.id, other.id), stays.activeWithOrigin.first().map { it.stay.id }.toSet())
        assertTrue(stays.paused.first().isEmpty())
        assertTrue(stays.quote(stay.id, now) is AppResult.Ok)
    }

    @Test
    fun aVoidRequestedOnAnotherPhoneAlsoPausesTheStay() = runTest {
        val remote = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Long>>(emptyMap())
        val shared = StayRepository(db, clock, SyncOutbox(db, clock), remote)
        val stay = enter("AB1234")
        remote.value = mapOf(stay.uuid to now)
        assertTrue(shared.activeWithOrigin.first().isEmpty())
        assertEquals(stay.id, shared.paused.first().single().stay.id)
        assertTrue(shared.quote(stay.id, now) is AppResult.Err)
        remote.value = emptyMap()
        assertEquals(stay.id, shared.activeWithOrigin.first().single().stay.id)
    }

    @Test
    fun aSecondOpenRequestForTheSameStayIsRefused() = runTest {
        val stay = enter("AB1234")
        assertTrue(auth.requestStayVoid(stay.id, "PRUEBA uno") is AppResult.Ok)
        assertTrue(auth.requestStayVoid(stay.id, "PRUEBA dos") is AppResult.Err)
        assertTrue("otro tipo para la misma estancia sí", auth.requestPlateCorrection(stay.id, "AB1235", "PRUEBA tecleo") is AppResult.Ok)
    }

    @Test
    fun ifTheStayLeftMeanwhileTheAuthorizedVoidFailsWithoutChanges() = runTest {
        val stay = enter("AB1234")
        val r = (auth.requestStayVoid(stay.id, "PRUEBA entró por error") as AppResult.Ok).value
        now += 60_000
        // En pausa, este teléfono no la cobra; salió por otro teléfono que no sabía de la anulación.
        assertTrue(stays.checkout(CheckoutRequest(stay.id, now, Money(1000), methodId, null, Uuids.random()), false, CurrencySpec.CLP) is AppResult.Err)
        db.stayDao().update(db.stayDao().getById(stay.id)!!.copy(status = StayStatus.CLOSED, exitAt = now))
        authorize(r.uuid)
        assertEquals(0, auth.applyAuthorized())
        val failed = db.authorizationRequestDao().getById(r.id)!!
        assertEquals(AuthorizationState.FAILED, failed.state)
        assertTrue(failed.lastError!!.contains("ya fue cerrado"))
        assertEquals(StayStatus.CLOSED, db.stayDao().getById(stay.id)!!.status)
        assertTrue(queue().none { it.type == SyncOperationType.STAY_VOIDED })
    }

    @Test
    fun anAuthorizedPlateCorrectionUsesTheAuthorizedPlate() = runTest {
        val stay = enter("AB1234")
        val r = (auth.requestPlateCorrection(stay.id, "ab 1235", "PRUEBA tecleo") as AppResult.Ok).value
        assertEquals("AB1235", JSONObject(r.payload).getString("plateAfter"))
        assertEquals("AB1234", db.stayDao().getById(stay.id)!!.plate)
        authorize(r.uuid)
        assertEquals(1, auth.applyAuthorized())
        assertEquals("AB1235", db.stayDao().getById(stay.id)!!.plate)
        val op = queue().single { it.type == SyncOperationType.STAY_PLATE_CORRECTED }
        assertEquals("AB1235", JSONObject(op.payload).getString("plateAfter"))
        assertEquals(r.uuid, JSONObject(op.payload).getString("authorizationRequestId"))
    }

    @Test
    fun anAuthorizedPaymentVoidRecomputesAndWaitsForAnOpenShift() = runTest {
        val stay = enter("AB1234")
        now += 60_000
        val receipt = (stays.checkout(CheckoutRequest(stay.id, now, Money(1000), methodId, null, Uuids.random()), false, CurrencySpec.CLP) as AppResult.Ok).value
        val r = (auth.requestPaymentVoid(receipt.payment!!.id, "PRUEBA cobro duplicado") as AppResult.Ok).value
        assertEquals(PaymentStatus.CONFIRMED, db.paymentDao().getById(receipt.payment!!.id)!!.status)
        authorize(r.uuid)
        val applied = auth.applyOne(r.id)
        assertTrue(applied is AppResult.Ok)
        assertEquals(PaymentStatus.VOIDED, db.paymentDao().getById(receipt.payment!!.id)!!.status)
        assertEquals(0L, db.stayDao().getById(stay.id)!!.paidMinor)
        assertNull(auth.toSend(employee).firstOrNull())
    }

    @Test
    fun exitWithBalanceNeedsTheOwnersExactAuthorizationAndUsesItOnce() = runTest {
        val stay = enter("AB1234")
        now += 120 * 60_000
        val due = (stays.quote(stay.id, now) as AppResult.Ok).value.due.minor
        fun req(amount: Long) = CheckoutRequest(stay.id, now, Money(amount), methodId, null, Uuids.random())

        val denied = stays.checkout(req(due - 500), true, CurrencySpec.CLP)
        assertEquals(EXIT_WITH_BALANCE_NEEDS_OWNER, (denied as AppResult.Err).error.message)
        assertTrue("sin tope no se pide", auth.requestExitWithBalance(stay.id, 0, "PRUEBA paga mañana") is AppResult.Err)
        val r = (auth.requestExitWithBalance(stay.id, 400, "PRUEBA paga mañana") as AppResult.Ok).value
        assertEquals(400L, JSONObject(r.payload).getLong("maxBalanceClp"))
        assertEquals(AuthorizationKind.EXIT_WITH_BALANCE, auth.toSend(employee).single().kind)
        assertTrue("pendiente: todavía no sale con saldo", stays.checkout(req(due - 400), true, CurrencySpec.CLP) is AppResult.Err)

        authorize(r.uuid)
        assertEquals("no se aplica sola: se usa al cobrar", 0, auth.applyAuthorized())
        assertEquals(AuthorizationState.AUTHORIZED, db.authorizationRequestDao().getById(r.id)!!.state)
        assertTrue("un saldo mayor que el autorizado no sale", stays.checkout(req(due - 500), true, CurrencySpec.CLP) is AppResult.Err)
        assertEquals(StayStatus.ACTIVE, db.stayDao().getById(stay.id)!!.status)

        val receipt = (stays.checkout(req(due - 400), true, CurrencySpec.CLP) as AppResult.Ok).value
        assertEquals(400L, receipt.stay.balanceMinor)
        val applied = db.authorizationRequestDao().getById(r.id)!!
        assertEquals(AuthorizationState.APPLIED, applied.state)
        val close = queue().single { it.type == SyncOperationType.STAY_CLOSED }
        assertEquals(applied.appliedOperationId, close.operationId)
        assertEquals(AuthorizationStatus.AUTHORIZED, close.authorization)
        assertEquals(r.uuid, JSONObject(close.payload).getString("authorizationRequestId"))
    }

    @Test
    fun aDuplicatePlateExceptionIsForTheSupervisorOrOwner() = runTest {
        enter("AB1234")
        val asked = (stays.registerEntry("AB1234", tariffId, null, Uuids.random(), null) as AppResult.Ok).value
        assertTrue(asked is EntryOutcome.DuplicatePlate)
        val employeeTry = stays.registerEntry("AB1234", tariffId, "PRUEBA dos vehículos", Uuids.random(), null)
        assertEquals(DUPLICATE_NEEDS_SUPERVISOR, (employeeTry as AppResult.Err).error.message)
        assertEquals(1, db.stayDao().getActiveByPlate("AB1234").size)

        TestSession.handOver(db, clock, "e0000000-0000-4000-8000-0000000000e2", "Supervisora PRUEBA", StaffRole.SUPERVISOR)
        val created = (stays.registerEntry("AB1234", tariffId, "PRUEBA remolque", Uuids.random(), null) as AppResult.Ok).value
        assertTrue(created is EntryOutcome.Created)
        val op = queue().last { it.type == SyncOperationType.STAY_ENTRY_REGISTERED }
        assertEquals("PRUEBA remolque", JSONObject(op.payload).getString("duplicateReason"))
    }

    @Test
    fun anOpenRequestKeepsTheRequestersSession() = runTest {
        val stay = enter("AB1234")
        assertEquals(0, db.authorizationRequestDao().countOpenFor(employee, now))
        val r = (auth.requestStayVoid(stay.id, "PRUEBA entró por error") as AppResult.Ok).value
        assertEquals(1, db.authorizationRequestDao().countOpenFor(employee, now))
        authorize(r.uuid)
        assertEquals("autorizada sin aplicar sigue abierta", 1, db.authorizationRequestDao().countOpenFor(employee, now))
        auth.applyAuthorized()
        assertEquals(0, db.authorizationRequestDao().countOpenFor(employee, now))
    }

    private val day = 24 * 60 * 60_000L

    /** El servidor la autoriza ahora según SU reloj, que va [serverAhead] ms por delante del teléfono. */
    private suspend fun authorizeFor24h(uuid: String, serverAhead: Long) {
        auth.recordSend(uuid, AuthorizationSendResult.Stored("PENDING_AUTHORIZATION"))
        val serverNow = now + serverAhead
        auth.recordServer(ServerAuthorization(uuid, "AUTHORIZED", null, null, expiresAt = serverNow + day, serverNow = serverNow))
    }

    private suspend fun logs(type: OperationType) = db.operationLogDao().latest(200).filter { it.type == type }

    @Test
    fun anAuthorizedExitLasts24HoursByTheServerClockEvenOffline() = runTest {
        val first = enter("AB1234")
        val second = enter("CD5678")
        now += 120 * 60_000
        val r1 = (auth.requestExitWithBalance(first.id, 400, "PRUEBA paga mañana") as AppResult.Ok).value
        val r2 = (auth.requestExitWithBalance(second.id, 400, "PRUEBA paga mañana") as AppResult.Ok).value
        // El reloj del servidor va 3 horas adelantado: el plazo no se acorta en el teléfono.
        authorizeFor24h(r1.uuid, 3 * 3_600_000L)
        authorizeFor24h(r2.uuid, 3 * 3_600_000L)
        assertEquals(now + day, db.authorizationRequestDao().getById(r1.id)!!.expiresAt)

        // Sin red desde aquí: no hay más consultas al servidor.
        now += day - 1
        val due1 = (stays.quote(first.id, now) as AppResult.Ok).value.due.minor
        val ok = stays.checkout(CheckoutRequest(first.id, now, Money(due1 - 400), methodId, null, Uuids.random()), true, CurrencySpec.CLP)
        assertTrue("1 ms antes de las 24 h todavía sirve", ok is AppResult.Ok)
        assertEquals(AuthorizationState.APPLIED, db.authorizationRequestDao().getById(r1.id)!!.state)

        now += 1
        assertEquals("vencida, ya no retiene la sesión de quien la pidió", 0, db.authorizationRequestDao().countOpenFor(employee, now))
        val due2 = (stays.quote(second.id, now) as AppResult.Ok).value.due.minor
        val payments = db.paymentDao().forStay(second.id).size
        val denied = stays.checkout(CheckoutRequest(second.id, now, Money(due2 - 400), methodId, null, Uuids.random()), true, CurrencySpec.CLP)
        assertEquals("a las 24 h exactas ya no sirve", AUTHORIZATION_EXPIRED, (denied as AppResult.Err).error.message)
        val expired = db.authorizationRequestDao().getById(r2.id)!!
        assertEquals(AuthorizationState.EXPIRED, expired.state)
        val stay = db.stayDao().getById(second.id)!!
        assertEquals("vencer no despacha el vehículo", StayStatus.ACTIVE, stay.status)
        assertNull("ni deja saldo", stay.balanceMinor)
        assertEquals("ni registra un cobro", payments, db.paymentDao().forStay(second.id).size)
        assertFalse(queue().any { it.type == SyncOperationType.STAY_CLOSED && it.entityUuid == second.uuid })
        assertTrue(logs(OperationType.AUTHORIZATION_EXPIRED).any { it.stayId == second.id && it.details.contains(r2.uuid) })
        assertTrue(logs(OperationType.AUTHORIZATION_EXPIRED_USE).any { it.stayId == second.id && it.details.contains(r2.uuid) })

        // Se puede pedir otra, y el servidor que luego la informe vencida no la cambia ni duplica el registro.
        assertTrue(auth.requestExitWithBalance(second.id, 400, "PRUEBA de nuevo") is AppResult.Ok)
        auth.recordServer(ServerAuthorization(r2.uuid, "EXPIRED", null, null))
        assertEquals(1, logs(OperationType.AUTHORIZATION_EXPIRED).count { it.details.contains(r2.uuid) })
    }

    @Test
    fun aSlowPhoneClockDoesNotStretchTheDeadline() = runTest {
        val stay = enter("AB1234")
        val r = (auth.requestStayVoid(stay.id, "PRUEBA entró por error") as AppResult.Ok).value
        // El teléfono va 5 horas atrasado: con su propio reloj creería tener 5 horas más.
        authorizeFor24h(r.uuid, -5 * 3_600_000L)
        assertEquals(now + day, db.authorizationRequestDao().getById(r.id)!!.expiresAt)
        now += day
        assertEquals("sin aplicar: venció en el teléfono", 0, auth.applyAuthorized())
        assertEquals(AuthorizationState.EXPIRED, db.authorizationRequestDao().getById(r.id)!!.state)
        assertEquals(StayStatus.ACTIVE, db.stayDao().getById(stay.id)!!.status)
        assertFalse(queue().any { it.type == SyncOperationType.STAY_VOIDED })
        assertEquals(1, logs(OperationType.AUTHORIZATION_EXPIRED_USE).size)
    }

    @Test
    fun anExpiredPaymentVoidIsNotAppliedAndThePaymentStays() = runTest {
        val stay = enter("AB1234")
        now += 60 * 60_000
        val due = (stays.quote(stay.id, now) as AppResult.Ok).value.due.minor
        val receipt = (stays.checkout(CheckoutRequest(stay.id, now, Money(due), methodId, null, Uuids.random()), false, CurrencySpec.CLP) as AppResult.Ok).value
        val payment = receipt.payment!!
        val r = (auth.requestPaymentVoid(payment.id, "PRUEBA cobro repetido") as AppResult.Ok).value
        authorizeFor24h(r.uuid, 0)
        now += day
        assertEquals(0, auth.applyAuthorized())
        assertEquals(AuthorizationState.EXPIRED, db.authorizationRequestDao().getById(r.id)!!.state)
        assertEquals(PaymentStatus.CONFIRMED, db.paymentDao().getById(payment.id)!!.status)
        assertFalse(queue().any { it.type == SyncOperationType.PAYMENT_VOIDED })
        assertEquals(1, logs(OperationType.AUTHORIZATION_EXPIRED_USE).count { it.paymentId == payment.id })
    }

    @Test
    fun theServerReportsAnUnusedAuthorizationAsExpired() = runTest {
        val stay = enter("AB1234")
        val r = (auth.requestPlateCorrection(stay.id, "AB1235", "PRUEBA error de tecleo") as AppResult.Ok).value
        auth.recordSend(r.uuid, AuthorizationSendResult.Stored("AUTHORIZED"))
        // Antes de que el teléfono la aplique, el servidor informa que venció a las 24 h.
        auth.recordServer(ServerAuthorization(r.uuid, "EXPIRED", null, null, expiresAt = now, serverNow = now + 1))
        assertEquals(AuthorizationState.EXPIRED, db.authorizationRequestDao().getById(r.id)!!.state)
        assertEquals(0, auth.applyAuthorized())
        assertEquals("AB1234", db.stayDao().getById(stay.id)!!.plate)
        assertEquals(1, logs(OperationType.AUTHORIZATION_EXPIRED).size)
        assertEquals(0, logs(OperationType.AUTHORIZATION_EXPIRED_USE).size)
    }
}
