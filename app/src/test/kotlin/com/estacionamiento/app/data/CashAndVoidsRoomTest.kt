package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.ShiftRepository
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
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.tariff.TariffParams
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Los dos problemas vistos en el teléfono, sobre Room real con datos de PRUEBA:
 * el efectivo esperado sin los cobros en efectivo y las anulaciones en el reporte.
 */
@RunWith(RobolectricTestRunner::class)
class CashAndVoidsRoomTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "cash-voids-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var stays: StayRepository
    private lateinit var shifts: ShiftRepository
    private lateinit var methods: PaymentMethodRepository
    private var tariffId = 0L

    private val employee = "e0000000-0000-4000-8000-0000000000e1"
    private val supervisor = "e0000000-0000-4000-8000-0000000000e2"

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
        shifts = ShiftRepository(db, clock, outbox)
        methods = PaymentMethodRepository(db, clock)
        TestSession.signIn(db, clock)
        tariffId = (TariffRepository(db, clock).save(null, hourly) as AppResult.Ok).value
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun asEmployee() = TestSession.signIn(db, clock, employee, "Empleado PRUEBA", StaffRole.EMPLOYEE)
    private suspend fun asSupervisor() = TestSession.signIn(db, clock, supervisor, "Supervisora PRUEBA", StaffRole.SUPERVISOR)

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random(), null) as AppResult.Ok).value as EntryOutcome.Created).stay

    private suspend fun pay(stayId: Long, methodId: Long) =
        (stays.checkout(CheckoutRequest(stayId, now, Money(1000), methodId, null, Uuids.random()), false, CurrencySpec.CLP) as AppResult.Ok).value

    @Test
    fun cashChargedWithAnUnclassifiedMethodIsExpectedOnceTheOwnerClassifiesIt() = runTest {
        // Como en el teléfono: los métodos se crearon sin indicar si son efectivo o electrónicos.
        val efectivo = (methods.add("EFECTIVO") as AppResult.Ok).value
        val debito = (methods.add("DEBITO") as AppResult.Ok).value
        assertEquals(listOf("EFECTIVO", "DEBITO"), methods.unclassified.first().map { it.name })

        asEmployee()
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)
        val a = enter("PRB301")
        now += 60 * 60_000
        pay(a.id, efectivo)
        // Sin clasificar no se adivina: el cobro queda aparte y el esperado es solo el fondo.
        // (El resumen previo al cierre es de quien cierra: la supervisora.)
        asSupervisor()
        val before = (shifts.preview(null, null) as AppResult.Ok).value
        assertEquals(10_000L, before.expectedCashMinor)
        assertEquals(1_000L, before.unclassifiedSalesMinor)

        // El dueño clasifica los métodos: la caja abierta lo refleja de inmediato.
        TestSession.signIn(db, clock)
        assertTrue(methods.setKind(efectivo, PaymentMethodKind.CASH) is AppResult.Ok)
        assertTrue(methods.setKind(debito, PaymentMethodKind.ELECTRONIC) is AppResult.Ok)
        assertTrue(methods.unclassified.first().isEmpty())
        asEmployee()
        val b = enter("PRB302")
        now += 60 * 60_000
        pay(b.id, debito)
        assertTrue(shifts.addMovement(CashMovementType.DEPOSIT, Money(2_000), "Sencillo PRUEBA") is AppResult.Ok)
        assertTrue(shifts.addMovement(CashMovementType.WITHDRAWAL, Money(500), "Insumos PRUEBA") is AppResult.Ok)

        // Fondo 10.000 + efectivo 1.000 + ingreso 2.000 = 13.000 confirmados; el débito no entra.
        // El retiro de 500 lo registró un empleado: queda en revisión, aparte, y no se resta.
        asSupervisor()
        val after = (shifts.preview(null, null) as AppResult.Ok).value
        assertEquals(13_000L, after.expectedCashMinor)
        assertEquals(500L, after.unconfirmedOutMinor)
        assertEquals(1_000L, after.cashSalesMinor)
        assertEquals(1_000L, after.electronicSalesMinor)
        assertEquals(0L, after.unclassifiedSalesMinor)
        val shiftId = db.shiftDao().open()!!.id
        // Arqueo de tarjeta: la máquina dice 800 y el sistema 1.000; sin explicación no cierra.
        assertTrue(shifts.closeShift(Money(13_000), null, Money(800)) is AppResult.Err)
        assertTrue(shifts.closeShift(Money(13_000), "Voucher PRUEBA anulado en la máquina", Money(800)) is AppResult.Ok)
        val report = (shifts.closeReport(shiftId) as AppResult.Ok).value
        assertEquals(13_000L, report.expectedCashMinor)
        assertEquals(0L, report.differenceMinor)
        assertEquals(800L, report.countedCardMinor)
        assertEquals(-200L, report.cardDifferenceMinor)
        assertEquals(-200L, report.totalDifferenceMinor)
        // El cierre viaja con el arqueo de tarjeta; lo de efectivo queda igual que antes.
        val close = db.syncOperationDao().nextPending(1000).single { it.type == SyncOperationType.SHIFT_CLOSED }
        assertTrue(close.payload.contains("\"cardExpectedClp\":1000,\"cardDeclaredClp\":800,\"cardDifferenceClp\":-200"))
        assertTrue(close.payload.contains("\"expectedCashClp\":13000,\"declaredCashClp\":13000,\"differenceClp\":0"))
    }

    @Test
    fun aVoidAppearsOnceInItsShiftReportLinkedToTheOriginalPayment() = runTest {
        val cash = (methods.add("Efectivo", PaymentMethodKind.CASH) as AppResult.Ok).value
        asEmployee()
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)
        val shift = db.shiftDao().open()!!
        val a = enter("PRB311"); val b = enter("PRB312")
        now += 60 * 60_000
        pay(a.id, cash)
        val paid = pay(b.id, cash).payment!!

        now += 5 * 60_000
        asSupervisor()
        assertTrue(stays.voidPayment(paid.id, "Cobro duplicado PRUEBA") is AppResult.Ok)
        // Un segundo intento no anula de nuevo ni encola otra devolución.
        assertTrue(stays.voidPayment(paid.id, "Cobro duplicado PRUEBA") is AppResult.Err)
        val voidOps = db.syncOperationDao().nextPending(1000).filter { it.type == SyncOperationType.PAYMENT_VOIDED }
        assertEquals(listOf(paid.uuid), voidOps.map { it.entityUuid })
        assertEquals(shift.uuid, voidOps.single().shiftRef)

        // Un pago sin caja (anterior a los turnos) no se anula: no aparecería en ningún reporte.
        val legacy = paid.copy(id = 0, uuid = Uuids.random(), idempotencyKey = Uuids.random(), shiftRef = null, status = PaymentStatus.CONFIRMED, voidedAt = null, voidReason = null)
        val legacyId = db.paymentDao().insert(legacy)
        assertTrue(stays.voidPayment(legacyId, "PRUEBA sin caja") is AppResult.Err)
        assertEquals(PaymentStatus.CONFIRMED, db.paymentDao().getById(legacyId)!!.status)

        // La supervisora cierra. Fondo 10.000 + 1.000 vigente; el anulado resta una sola vez.
        assertTrue(shifts.closeShift(Money(11_000), null) is AppResult.Ok)
        val r = (shifts.closeReport(shift.id) as AppResult.Ok).value
        assertEquals(11_000L, r.expectedCashMinor)
        assertEquals(1_000L, r.cashSalesMinor)
        assertEquals(1_000L, r.totalCollectedMinor)
        assertEquals(1, r.voidedCount)
        assertEquals(1_000L, r.voidedAmountMinor)
        val v = r.voids.single()
        assertEquals(b.publicCode, v.stayCode)
        assertEquals(paid.paidAt, v.paidAt)
        assertEquals(paid.uuid, v.paymentUuid)
        assertEquals("Cobro duplicado PRUEBA", v.reason)
    }
}
