package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.Migrations
import com.estacionamiento.app.data.repository.AgreementDraft
import com.estacionamiento.app.data.repository.AgreementRepository
import com.estacionamiento.app.data.repository.BackupRepository
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.PricingChoice
import com.estacionamiento.app.data.repository.ReportRepository
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.repository.SpecialTicketDraft
import com.estacionamiento.app.data.repository.SpecialTicketRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.repository.VehicleTypeRepository
import com.estacionamiento.app.data.sync.RoomOutboxStore
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.app.data.sync.SyncSettings
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.model.ShiftStatus
import com.estacionamiento.domain.model.SpecialTicketIssueStatus
import com.estacionamiento.domain.model.SpecialTicketMode
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream

/**
 * Funciones de la base v3 sobre Room real: tipos de vehículo, versiones y
 * superposición de tarifas, convenios, tickets especiales, anulación de pagos,
 * turnos de caja, reportes, copia de seguridad y la compuerta de envío.
 * Precios arbitrarios para verificar la aritmética, no tarifas reales.
 */
@RunWith(RobolectricTestRunner::class)
class V3FlowsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "v3-flows-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private val currency = CurrencySpec("CLP", 0)
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox
    private lateinit var stays: StayRepository
    private lateinit var tariffs: TariffRepository
    private lateinit var shifts: ShiftRepository
    private lateinit var tickets: SpecialTicketRepository
    private var tariffId = 0L
    private var cashId = 0L

    private val hourly = TariffParams(
        tariffId = 0, version = 0, name = "Prueba hora", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(1200), unitMinutes = 60, fractionMinutes = 60,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        TestSession.signInWithOpenShift(db, clock)
        outbox = SyncOutbox(db, clock)
        stays = StayRepository(db, clock, outbox)
        tariffs = TariffRepository(db, clock)
        shifts = ShiftRepository(db, clock, outbox)
        tickets = SpecialTicketRepository(db, clock, outbox)
        tariffId = (tariffs.save(null, hourly) as AppResult.Ok).value
        cashId = (PaymentMethodRepository(db, clock).add("Efectivo prueba", PaymentMethodKind.CASH) as AppResult.Ok).value
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun enter(plate: String, tariff: Long = tariffId, vehicleTypeId: Long? = null) =
        ((stays.registerEntry(plate, tariff, null, Uuids.random(), vehicleTypeId) as AppResult.Ok).value as EntryOutcome.Created).stay

    private fun minutes(m: Long) { now += m * 60_000 }

    private suspend fun pay(stayId: Long, choice: PricingChoice = PricingChoice()): AppResult<*> {
        val q = (stays.quote(stayId, now, currency, choice) as AppResult.Ok).value
        return stays.checkout(CheckoutRequest(stayId, now, q.due, cashId, null, Uuids.random(), choice), false, currency)
    }

    @Test
    fun newDatabaseHasDefaultVehicleTypesAndEntryKeepsTheType() = runTest {
        val types = db.vehicleTypeDao().observeActive().first()
        assertEquals(Migrations.DEFAULT_VEHICLE_TYPES.toSet(), types.map { it.name }.toSet())
        val moto = types.first { it.name == "Motocicleta" }

        val stay = enter("MOTO11", vehicleTypeId = moto.id)
        assertEquals(moto.id, stay.vehicleTypeId)
        assertEquals("Motocicleta", stay.vehicleTypeName)
        assertEquals("Motocicleta", TariffSnapshotCodec.decode(stay.tariffSnapshot).vehicleTypeName)

        // Un tipo inactivo no se ofrece y una tarifa de otro tipo se rechaza.
        val auto = types.first { it.name == "Automóvil" }
        val autoTariff = (tariffs.save(null, hourly.copy(name = "Solo autos", vehicleTypeId = auto.id)) as AppResult.Ok).value
        assertTrue(stays.registerEntry("MOTO12", autoTariff, null, Uuids.random(), moto.id) is AppResult.Err)
        VehicleTypeRepository(db, clock).setActive(moto.id, false)
        assertTrue(db.vehicleTypeDao().observeActive().first().none { it.id == moto.id })
    }

    @Test
    fun tariffsOfTheSameVehicleTypeCannotOverlapAndEveryEditIsVersioned() = runTest {
        val auto = db.vehicleTypeDao().getByName("Automóvil")!!
        val a = (tariffs.save(null, hourly.copy(name = "Auto A", vehicleTypeId = auto.id)) as AppResult.Ok).value
        assertTrue(tariffs.save(null, hourly.copy(name = "Auto B", vehicleTypeId = auto.id)) is AppResult.Err)
        // Con vigencia posterior al fin de la primera sí se puede.
        tariffs.save(a, hourly.copy(name = "Auto A", vehicleTypeId = auto.id, initialAmount = Money(300)), now, now + 1000)
        assertTrue(tariffs.save(null, hourly.copy(name = "Auto B", vehicleTypeId = auto.id), now + 1001, null) is AppResult.Ok)

        val versions = tariffs.versions(a).first()
        assertEquals(listOf(1, 2), versions.map { it.version }.sorted())
        assertEquals(Money(300), TariffSnapshotCodec.decode(versions.maxBy { it.version }.snapshot).initialAmount)
    }

    @Test
    fun agreementDiscountIsAppliedOnceAndRecorded() = runTest {
        val agreements = AgreementRepository(db, clock)
        val id = (agreements.save(null, AgreementDraft("Convenio prueba", null, null, AgreementKind.PERCENT_DISCOUNT, 5000, null, null, now - 1, null)) as AppResult.Ok).value
        val stay = enter("CONV11")
        minutes(60)
        assertTrue(pay(stay.id, PricingChoice(agreementId = id)) is AppResult.Ok)

        val closed = db.stayDao().getById(stay.id)!!
        assertEquals(600L, closed.totalMinor)
        assertEquals(PricingSource.AGREEMENT, closed.pricingSource)
        assertEquals(id, closed.agreementId)
        assertNotNull(closed.agreementSnapshot)
        assertTrue(OperationType.AGREEMENT_APPLIED in db.operationLogDao().forStay(stay.id).map { it.type })

        // Convenio desactivado: ya no se puede aplicar.
        agreements.setActive(id, false)
        val other = enter("CONV12")
        assertTrue(stays.quote(other.id, now, currency, PricingChoice(agreementId = id)) is AppResult.Err)
    }

    @Test
    fun singleUseSpecialTicketWinsOverAgreementAndCannotBeReused() = runTest {
        val agreements = AgreementRepository(db, clock)
        val agreementId = (agreements.save(null, AgreementDraft("Convenio prueba", null, null, AgreementKind.PERCENT_DISCOUNT, 5000, null, null, now - 1, null)) as AppResult.Ok).value
        val ticket = (tickets.issue(SpecialTicketDraft("Evento prueba", null, SpecialTicketMode.FLAT_PRICE, 500, null, null, 1, now - 1, null)) as AppResult.Ok).value
        assertEquals(ticket.id, tickets.findByCode(ticket.validationCode)!!.id)
        assertNull(db.stayDao().getByPublicCode(ticket.validationCode))

        val stay = enter("ESPE11")
        minutes(180)
        assertTrue(pay(stay.id, PricingChoice(agreementId, ticket.validationCode)) is AppResult.Ok)
        val closed = db.stayDao().getById(stay.id)!!
        assertEquals(500L, closed.totalMinor)
        assertEquals(PricingSource.SPECIAL_TICKET, closed.pricingSource)
        assertEquals(ticket.id, closed.specialTicketId)
        assertEquals(1, db.specialTicketDao().usesForStay(stay.id).size)
        val used = db.specialTicketDao().getById(ticket.id)!!
        assertEquals(1, used.usesCount)
        assertEquals(SpecialTicketIssueStatus.EXHAUSTED, used.status)

        val second = enter("ESPE12")
        assertTrue(stays.quote(second.id, now, currency, PricingChoice(specialTicketCode = ticket.validationCode)) is AppResult.Err)
        // Un ticket anulado tampoco sirve y deja su motivo.
        val other = (tickets.issue(SpecialTicketDraft("Cortesia prueba", null, SpecialTicketMode.FREE, 0, 60, null, null, now - 1, null)) as AppResult.Ok).value
        assertTrue(tickets.void(other.id, "mal") is AppResult.Err)
        assertTrue(tickets.void(other.id, "emitido por error") is AppResult.Ok)
        assertTrue(stays.quote(second.id, now, currency, PricingChoice(specialTicketCode = other.validationCode)) is AppResult.Err)
    }

    @Test
    fun onlyTheOwnerVoidsASpecialTicket() = runTest {
        val t = (tickets.issue(SpecialTicketDraft("Cortesia prueba", null, SpecialTicketMode.FREE, 0, 60, null, null, now - 1, null)) as AppResult.Ok).value
        TestSession.signIn(db, clock, "e0000000-0000-4000-8000-0000000000b2", "Supervisora PRUEBA", com.estacionamiento.domain.access.StaffRole.SUPERVISOR)
        assertTrue("la supervisora ya no anula tickets especiales", tickets.void(t.id, "emitido por error") is AppResult.Err)
        assertEquals(SpecialTicketIssueStatus.ACTIVE, db.specialTicketDao().getById(t.id)!!.status)
        TestSession.signIn(db, clock)
        assertTrue(tickets.void(t.id, "emitido por error") is AppResult.Ok)
        val op = db.syncOperationDao().nextPending(100).single { it.type == SyncOperationType.SPECIAL_TICKET_VOIDED }
        assertEquals("el dueño es quien autoriza", com.estacionamiento.domain.model.AuthorizationStatus.NOT_REQUIRED, op.authorization)
    }

    @Test
    fun voidingAPaymentKeepsTheRecordAndReopensTheBalance() = runTest {
        val stay = enter("ANUL11")
        minutes(60)
        assertTrue(pay(stay.id) is AppResult.Ok)
        val payment = db.paymentDao().forStay(stay.id).single()

        assertTrue(stays.voidPayment(payment.id, "no") is AppResult.Err)
        assertTrue(stays.voidPayment(payment.id, "cobro duplicado") is AppResult.Ok)
        assertTrue(stays.voidPayment(payment.id, "cobro duplicado") is AppResult.Err)

        val voided = db.paymentDao().getById(payment.id)!!
        assertEquals(PaymentStatus.VOIDED, voided.status)
        assertEquals("cobro duplicado", voided.voidReason)
        assertNotNull(voided.voidedAt)
        val s = db.stayDao().getById(stay.id)!!
        assertEquals(StayStatus.CLOSED, s.status)
        assertEquals(0L, s.paidMinor)
        assertEquals(1200L, s.balanceMinor)
        assertTrue(SyncOperationType.PAYMENT_VOIDED in db.syncOperationDao().forStay(s.uuid).map { it.type })
    }

    @Test
    fun shiftCountsOnlyCashAndRequiresNoteForDifference() = runTest {
        TestSession.closeFixtureShift(db, clock)
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Err)
        val shift = shifts.open.first()!!

        val stay = enter("CAJA11")
        minutes(60)
        assertTrue(pay(stay.id) is AppResult.Ok)
        assertEquals(shift.uuid, db.paymentDao().forStay(stay.id).single().shiftRef)
        assertTrue(shifts.addMovement(CashMovementType.DEPOSIT, Money(2_000), "sencillo") is AppResult.Ok)
        assertTrue(shifts.addMovement(CashMovementType.WITHDRAWAL, Money(500), "compra insumos") is AppResult.Ok)
        assertTrue(shifts.addMovement(CashMovementType.WITHDRAWAL, Money(500), " ") is AppResult.Err)

        val view = shifts.view(shift.id)!!
        // El retiro del dueño queda autorizado pero sin ejecución confirmada: no resta todavía.
        assertEquals(Money(10_000 + 1_200 + 2_000), view.summary.expectedCash)
        assertEquals(Money(500), view.summary.approvedPendingExecution)
        assertTrue(shifts.closeShift(Money(12_000), null) is AppResult.Err)
        val closed = (shifts.closeShift(Money(12_000), "faltan monedas") as AppResult.Ok).value
        assertEquals(ShiftStatus.CLOSED, closed.status)
        assertEquals(-1_200L, closed.differenceMinor)
        assertNull(shifts.open.first())
        assertTrue(shifts.addMovement(CashMovementType.DEPOSIT, Money(1), "tarde") is AppResult.Err)
    }

    @Test
    fun reportAndCsvCoverThePeriod() = runTest {
        val start = now
        val stay = enter("REPO11")
        minutes(60)
        pay(stay.id)
        enter("REPO12")
        val reports = ReportRepository(db, clock)
        val r = (reports.report(start, now + 1) as AppResult.Ok).value
        assertEquals(2, r.entries)
        assertEquals(1, r.exits)
        assertEquals(Money(1200), r.collected)
        val (staysCsv, paymentsCsv) = (reports.exportCsv(start, now + 1, java.time.ZoneOffset.UTC) as AppResult.Ok).value
        assertTrue(staysCsv.contains("REPO11") && staysCsv.contains("REPO12"))
        assertEquals(2, paymentsCsv.trimEnd().lines().size)
        assertEquals(OperationType.REPORT_EXPORTED, (reports.latestAudit(1) as AppResult.Ok).value.single().type)
    }

    @Test
    fun backupCopiesTheDatabaseAndIsAudited() = runTest {
        enter("RESP11")
        val out = ByteArrayOutputStream()
        val bytes = (BackupRepository(db, context.getDatabasePath(dbName), clock).writeTo(out) as AppResult.Ok).value
        assertEquals(bytes, out.size().toLong())
        assertTrue(String(out.toByteArray().copyOfRange(0, 15)) == "SQLite format 3")
        assertEquals(OperationType.BACKUP_CREATED, db.operationLogDao().latest(1).single().type)
    }

    @Test
    fun newOperationTypesAreSentOnceTheServerAcceptsThem() = runTest {
        val settings = SyncSettings(db, clock)
        settings.enable()
        TestSession.closeFixtureShift(db, clock)
        shifts.openShift(Money(1_000))
        tickets.issue(SpecialTicketDraft("Evento prueba", null, SpecialTicketMode.FREE, 0, null, null, 1, now - 1, null))
        val stay = enter("COLA11")

        // Con el servidor v2 salen las tres operaciones, en orden y una sola vez cada una.
        val sendable = RoomOutboxStore(db, outbox, settings).nextPending(50)
        assertEquals(listOf("SHIFT_OPENED", "SPECIAL_TICKET_ISSUED", "STAY_ENTRY_REGISTERED"), sendable.map { it.type })
        assertTrue(db.syncOperationDao().forStay(stay.uuid).single().operationId in sendable.map { it.operationId })
        assertEquals(3, sendable.map { it.operationId }.toSet().size)
        assertEquals(3, db.syncOperationDao().countAll())
    }
}
