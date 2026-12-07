package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PrintDocumentType
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.StayStatus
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
 * Flujos de ingreso, cobro y salida sobre una base de datos real en archivo.
 * Precios arbitrarios para verificar la aritmética, no tarifas reales.
 */
@RunWith(RobolectricTestRunner::class)
class StayFlowTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "stay-flow-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private val currency = CurrencySpec("CLP", 0)
    private lateinit var db: AppDatabase
    private lateinit var stays: StayRepository
    private lateinit var tariffs: TariffRepository
    private var tariffId = 0L
    private var methodId = 0L

    private val hourly = TariffParams(
        tariffId = 0, version = 0, name = "Prueba hora", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(1200), unitMinutes = 60, fractionMinutes = 15,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        open()
        TestSession.signInWithOpenShift(db, clock)
        tariffId = (tariffs.save(null, hourly) as AppResult.Ok).value
        methodId = (PaymentMethodRepository(db, clock).add("Metodo A") as AppResult.Ok).value
    }

    private fun open() {
        db = AppDatabase.build(context, dbName)
        stays = StayRepository(db, clock)
        tariffs = TariffRepository(db, clock)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun enter(plate: String = "AB1234", reason: String? = null) =
        ((stays.registerEntry(plate, tariffId, reason) as AppResult.Ok).value as EntryOutcome.Created).stay

    private fun minutes(m: Long) { now += m * 60_000 }

    private fun request(stayId: Long, amount: Long, key: String) =
        CheckoutRequest(stayId, now, Money(amount), methodId, null, key)

    @Test
    fun entryCreatesStayPendingPrintJobAndAudit() = runTest {
        val stay = enter(" ab-12·34 ")
        assertEquals("AB1234", stay.plate)
        assertEquals(" ab-12·34 ".trim(), stay.plateRaw)
        assertTrue(PublicCode.isValid(stay.publicCode))
        assertEquals(PrintStatus.PENDING, stay.printStatus)
        val jobs = db.printJobDao().forStay(stay.id)
        assertEquals(1, jobs.size)
        assertEquals(PrintDocumentType.ENTRY_TICKET, jobs[0].documentType)
        assertEquals(PrintStatus.PENDING, jobs[0].status)
        assertEquals(listOf(OperationType.STAY_CREATED), db.operationLogDao().forStay(stay.id).map { it.type })
    }

    @Test
    fun duplicateActivePlateRequiresReason() = runTest {
        val first = enter()
        val second = (stays.registerEntry("AB 1234", tariffId, null) as AppResult.Ok).value
        assertTrue(second is EntryOutcome.DuplicatePlate)
        assertEquals(first.id, (second as EntryOutcome.DuplicatePlate).existing.single().id)
        assertEquals(1, db.stayDao().countAll())

        val forced = enter("AB1234", reason = "Ticket anterior perdido")
        assertTrue(forced.notes!!.contains("Ticket anterior perdido"))
        assertEquals(2, db.stayDao().countAll())
        assertTrue(first.publicCode != forced.publicCode)
    }

    @Test
    fun checkoutChargesComputedAmountAndCloses() = runTest {
        val stay = enter()
        minutes(61)
        val quote = (stays.quote(stay.id, now) as AppResult.Ok).value
        assertEquals(Money(1500), quote.due)

        val receipt = (stays.checkout(request(stay.id, 1500, "k1"), false, currency) as AppResult.Ok).value
        assertEquals(StayStatus.CLOSED, receipt.stay.status)
        assertEquals(1500L, receipt.stay.totalMinor)
        assertEquals(1500L, receipt.stay.paidMinor)
        assertEquals(0L, receipt.stay.balanceMinor)
        assertEquals(now, receipt.stay.exitAt)
        assertTrue(receipt.stay.chargeBreakdown!!.contains("TOTAL: CLP 1.500"))
        assertEquals("Metodo A", receipt.payment!!.methodName)
        assertEquals(0, db.stayDao().observeActiveCount().first())
    }

    @Test
    fun repeatedQrReadOrRetryNeverChargesTwice() = runTest {
        val stay = enter()
        minutes(30)
        assertTrue(stays.checkout(request(stay.id, 600, "k1"), false, currency) is AppResult.Ok)

        // Reintento de la misma pantalla (misma clave): devuelve el cobro existente.
        val replay = (stays.checkout(request(stay.id, 600, "k1"), false, currency) as AppResult.Ok).value
        assertTrue(replay.replayed)

        // Nueva lectura del QR (otra pantalla, otra clave): conflicto, sin cambios.
        minutes(10)
        val again = stays.checkout(request(stay.id, 600, "k2"), false, currency)
        assertTrue((again as AppResult.Err).error is AppError.Conflict)
        assertTrue(stays.quote(stay.id, now) is AppResult.Err)

        assertEquals(1, db.paymentDao().countAll())
        assertEquals(600L, db.stayDao().getById(stay.id)!!.paidMinor)
    }

    @Test
    fun partialPaymentOnlyWhenAllowed() = runTest {
        val a = enter("AAA111")
        minutes(61)
        val rejected = stays.checkout(request(a.id, 1000, "p1"), false, currency)
        assertTrue((rejected as AppResult.Err).error is AppError.Validation)
        assertEquals(StayStatus.ACTIVE, db.stayDao().getById(a.id)!!.status)

        val tooMuch = stays.checkout(request(a.id, 1600, "p2"), true, currency)
        assertTrue(tooMuch is AppResult.Err)

        val partial = (stays.checkout(request(a.id, 1000, "p3"), true, currency) as AppResult.Ok).value
        assertEquals(500L, partial.stay.balanceMinor)
    }

    @Test
    fun tariffChangeDoesNotAlterActiveOrClosedStays() = runTest {
        val closedBefore = enter("OLD111")
        minutes(61)
        stays.checkout(request(closedBefore.id, 1500, "c1"), false, currency)

        val activeBefore = enter("ACT111")
        assertTrue(tariffs.save(tariffId, hourly.copy(unitPrice = Money(2400))) is AppResult.Ok)
        val activeAfterChange = enter("NEW111")
        minutes(61)

        assertEquals(Money(1500), (stays.quote(activeBefore.id, now) as AppResult.Ok).value.due)
        assertEquals(Money(3000), (stays.quote(activeAfterChange.id, now) as AppResult.Ok).value.due)
        assertEquals(1500L, db.stayDao().getById(closedBefore.id)!!.totalMinor)
        assertEquals(1, activeBefore.tariffVersion)
        assertEquals(2, activeAfterChange.tariffVersion)
    }

    @Test
    fun inactiveTariffCannotBeUsed() = runTest {
        tariffs.setActive(tariffId, false)
        val r = stays.registerEntry("AB1234", tariffId, null)
        assertTrue((r as AppResult.Err).error is AppError.Conflict)
        assertEquals(0, db.stayDao().countAll())
    }

    @Test
    fun voidKeepsRecordAndBlocksCheckout() = runTest {
        val stay = enter()
        assertTrue(stays.voidStay(stay.id, "x") is AppResult.Err) // motivo demasiado corto
        assertTrue(stays.voidStay(stay.id, "Registro de prueba") is AppResult.Ok)
        val voided = db.stayDao().getById(stay.id)!!
        assertEquals(StayStatus.VOIDED, voided.status)
        val r = stays.checkout(request(stay.id, 0, "v1"), false, currency)
        assertTrue((r as AppResult.Err).error is AppError.Conflict)
        assertEquals(1, db.stayDao().countAll())
        assertTrue(db.operationLogDao().forStay(stay.id).any { it.type == OperationType.STAY_VOIDED && it.details.contains("Registro de prueba") })
    }

    @Test
    fun plateCorrectionIsAudited() = runTest {
        val stay = enter("AB1234")
        assertTrue(stays.correctPlate(stay.id, "AB1243", "Error de lectura") is AppResult.Ok)
        assertEquals("AB1243", db.stayDao().getById(stay.id)!!.plate)
        val log = db.operationLogDao().forStay(stay.id).last()
        assertEquals(OperationType.STAY_CORRECTED, log.type)
        assertTrue(log.details.contains("matricula_antes=AB1234"))
    }

    @Test
    fun activeStaySurvivesRestartWithCorrectElapsedTime() = runTest {
        val stay = enter()
        db.close()
        minutes(125) // la app estuvo cerrada (o el teléfono apagado) 2 h 05 min
        open()
        val restored = stays.findByCode(stay.publicCode)!!
        assertEquals(StayStatus.ACTIVE, restored.status)
        val quote = (stays.quote(restored.id, now) as AppResult.Ok).value
        assertEquals(125, quote.priced.durationMinutes)
        assertEquals(Money(2700), quote.due) // 135 min facturados = 9 fracciones de 300
    }

    @Test
    fun zeroAmountStayClosesWithoutPayment() = runTest {
        tariffs.save(tariffId, hourly.copy(graceMinutes = 10))
        val stay = enter()
        minutes(5)
        val receipt = (stays.checkout(CheckoutRequest(stay.id, now, Money.ZERO, null, null, "z1"), false, currency) as AppResult.Ok).value
        assertEquals(0L, receipt.stay.totalMinor)
        assertEquals(null, receipt.payment)
        assertEquals(0, db.paymentDao().countAll())
    }
}
