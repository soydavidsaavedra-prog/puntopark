package com.estacionamiento.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.SettingsRepository
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.app.feature.shift.ShiftReportImage
import com.estacionamiento.app.feature.shift.ShiftReportShare
import com.estacionamiento.app.printer.PrintService
import com.estacionamiento.app.printer.PrinterPort
import com.estacionamiento.app.printer.ShiftReportPrint
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.access.AccessPolicy
import com.estacionamiento.domain.access.OperatingRules
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.cash.ReportRow
import com.estacionamiento.domain.cash.ShiftReportLayout
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.ShiftStatus
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.printer.escpos.PaperStatus
import com.estacionamiento.printer.escpos.TicketLayout
import com.estacionamiento.printer.escpos.TicketLine
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Flujo operativo sobre Room real: sesión → caja → operar → cierre conciliado → reporte.
 * Solo datos sintéticos de PRUEBA, en una base temporal (no toca cuentas ni datos reales).
 */
@RunWith(RobolectricTestRunner::class)
class OperatingFlowRoomTest {
    private class FakePrinter : PrinterPort {
        val sent = mutableListOf<ByteArray>()
        var error: String? = null
        var paper = PaperStatus.UNKNOWN
        override suspend fun send(data: ByteArray): String? {
            if (error == null) sent += data
            return error
        }
        override suspend fun paperStatus() = paper
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "operating-flow-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private val currency = CurrencySpec.CLP
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox
    private lateinit var stays: StayRepository
    private lateinit var shifts: ShiftRepository
    private var tariffId = 0L
    private var cashId = 0L
    private var debitId = 0L
    private var transferId = 0L

    private val employee = "e0000000-0000-4000-8000-0000000000c3"
    private val other = "e0000000-0000-4000-8000-0000000000c4"
    private val supervisor = "e0000000-0000-4000-8000-0000000000c5"

    private val hourly = TariffParams(
        tariffId = 0, version = 0, name = "Prueba hora", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(1000), unitMinutes = 60, fractionMinutes = 60,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        open()
        // El dueño de PRUEBA deja lista la configuración; después se cierra la sesión.
        TestSession.signIn(db, clock)
        tariffId = (TariffRepository(db, clock).save(null, hourly) as AppResult.Ok).value
        val methods = PaymentMethodRepository(db, clock)
        cashId = (methods.add("Efectivo", PaymentMethodKind.CASH) as AppResult.Ok).value
        debitId = (methods.add("Débito", PaymentMethodKind.ELECTRONIC) as AppResult.Ok).value
        transferId = (methods.add("Transferencia", PaymentMethodKind.ELECTRONIC) as AppResult.Ok).value
    }

    private fun open() {
        db = AppDatabase.build(context, dbName)
        outbox = SyncOutbox(db, clock)
        stays = StayRepository(db, clock, outbox)
        shifts = ShiftRepository(db, clock, outbox)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
        File(context.cacheDir, "reportes").deleteRecursively()
    }

    private suspend fun signInEmployee(id: String = employee, name: String = "Empleado PRUEBA", role: StaffRole = StaffRole.EMPLOYEE) =
        TestSession.signIn(db, clock, id, name, role)

    /** El arqueo lo hace la supervisora (el empleado no cierra la caja). */
    private suspend fun asSupervisor() = signInEmployee(supervisor, "Supervisora PRUEBA", StaffRole.SUPERVISOR)

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random(), null) as AppResult.Ok).value as EntryOutcome.Created).stay

    private suspend fun pay(stayId: Long, methodId: Long) =
        stays.checkout(CheckoutRequest(stayId, now, Money(1000), methodId, null, Uuids.random()), false, currency)

    /** Turno completo de PRUEBA: fondo 10.000, cobros en efectivo, débito y transferencia, movimientos y una anulación. */
    private suspend fun busyShift(): Long {
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)
        val a = enter("PRB001"); val b = enter("PRB002"); val c = enter("PRB003"); val d = enter("PRB004")
        now += 60 * 60_000
        assertTrue(pay(a.id, cashId) is AppResult.Ok)
        assertTrue(pay(b.id, debitId) is AppResult.Ok)
        assertTrue(pay(c.id, transferId) is AppResult.Ok)
        assertTrue(pay(d.id, cashId) is AppResult.Ok)
        assertTrue(shifts.addMovement(CashMovementType.DEPOSIT, Money(2_000), "Sencillo PRUEBA") is AppResult.Ok)
        assertTrue(shifts.addMovement(CashMovementType.WITHDRAWAL, Money(500), "Insumos PRUEBA") is AppResult.Ok)
        // La supervisora anula el último cobro en efectivo dentro de esta caja.
        signInEmployee(supervisor, "Supervisora PRUEBA", StaffRole.SUPERVISOR)
        val voidable = db.paymentDao().forStay(d.id).single()
        assertTrue(stays.voidPayment(voidable.id, "Cobro duplicado PRUEBA") is AppResult.Ok)
        signInEmployee()
        return db.shiftDao().open()!!.id
    }

    @Test
    fun withoutSessionOrCashOpeningNothingFinancialHappens() = runTest {
        // Prueba 3: sin sesión.
        com.estacionamiento.app.data.repository.OperatorRepository(db, clock).clear("prueba")
        assertTrue((stays.registerEntry("PRB010", tariffId, null) as AppResult.Err).error.message.contains("Inicia sesión"))
        assertTrue(shifts.openShift(Money(0)) is AppResult.Err)
        // Pruebas 4 y 5: con sesión pero sin caja abierta, todo lo financiero se rechaza en el repositorio.
        signInEmployee()
        assertEquals(OperatingRules.NO_SHIFT, (stays.registerEntry("PRB010", tariffId, null) as AppResult.Err).error.message)
        assertTrue(shifts.addMovement(CashMovementType.DEPOSIT, Money(100), "PRUEBA") is AppResult.Err)
        assertTrue(shifts.closeShift(Money(0), null) is AppResult.Err)
        assertEquals(0, db.stayDao().countAll())
        assertEquals(0, db.syncOperationDao().countAll())
        // Fondo negativo no.
        assertTrue(shifts.openShift(Money(-1)) is AppResult.Err)
    }

    @Test
    fun anOpenShiftContinuesAfterARestartWithoutDuplicates() = runTest {
        // Prueba 6.
        signInEmployee()
        assertTrue(shifts.openShift(Money(5_000)) is AppResult.Ok)
        assertTrue(shifts.openShift(Money(5_000)) is AppResult.Err)
        db.close(); open()
        assertTrue(shifts.openShift(Money(5_000)) is AppResult.Err)
        val s = db.shiftDao().open()!!
        assertEquals(employee, s.userRef)
        assertEquals("Empleado PRUEBA", s.openedByName)
        assertEquals(1, db.syncOperationDao().countAll()) // un solo SHIFT_OPENED
        assertTrue(enter("PRB020").entryShiftRef == s.uuid)
    }

    @Test
    fun rolesAreCheckedInTheRepositoriesNotOnlyOnScreen() = runTest {
        // Pruebas 7, 8 y 9.
        signInEmployee()
        assertTrue(shifts.openShift(Money(0)) is AppResult.Ok)
        val stay = enter("PRB030")
        assertTrue(stays.voidStay(stay.id, "PRUEBA de permiso") is AppResult.Err)
        assertTrue(TariffRepository(db, clock).save(null, hourly.copy(name = "Otra PRUEBA")) is AppResult.Err)
        assertTrue(PaymentMethodRepository(db, clock).add("Cheque PRUEBA") is AppResult.Err)
        assertTrue(SettingsRepository(db, clock).setAllowPendingBalance(true) is AppResult.Err)
        // Otra empleada no opera la caja ajena, ni la cierra.
        signInEmployee(other, "Otra PRUEBA")
        assertTrue(stays.registerEntry("PRB031", tariffId, null) is AppResult.Err)
        assertTrue(shifts.closeShift(Money(0), null) is AppResult.Err)
        // La supervisora anula en la caja del empleado pero no cobra en ella ni edita tarifas.
        signInEmployee(supervisor, "Supervisora PRUEBA", StaffRole.SUPERVISOR)
        assertTrue(stays.voidStay(stay.id, "PRUEBA de permiso") is AppResult.Ok)
        assertTrue(stays.registerEntry("PRB032", tariffId, null) is AppResult.Err)
        assertTrue(TariffRepository(db, clock).save(null, hourly.copy(name = "Otra PRUEBA")) is AppResult.Err)
    }

    @Test
    fun theCloseReconcilesPerMethodAndKeepsTheDifference() = runTest {
        signInEmployee()
        val id = busyShift()
        // El empleado no cierra su propia caja; la cierra la supervisora.
        assertEquals(AccessPolicy.CLOSE_BY_SUPERVISOR, (shifts.closeShift(Money(12_000), "PRUEBA") as AppResult.Err).error.message)
        assertEquals(ShiftStatus.OPEN, db.shiftDao().getById(id)!!.status)
        asSupervisor()
        // Prueba 15: no hay reporte definitivo de una caja abierta.
        assertTrue(shifts.closeReport(id) is AppResult.Err)
        // Prueba 14: la diferencia exige explicación y queda guardada.
        assertTrue(shifts.closeShift(Money(12_500), null) is AppResult.Err)
        val closed = (shifts.closeShift(Money(12_500), "Faltan monedas PRUEBA") as AppResult.Ok).value
        assertEquals(ShiftStatus.CLOSED, closed.status)
        val r = (shifts.closeReport(id) as AppResult.Ok).value
        // Pruebas 10 a 13: fondo 10.000 + efectivo 1.000 + ingreso 2.000 = 13.000 confirmados.
        // El retiro de 500 lo registró el empleado: queda en revisión y se muestra aparte.
        assertEquals(13_000L, r.expectedCashMinor)
        assertEquals(12_500L, r.countedCashMinor)
        assertEquals(-500L, r.differenceMinor)
        assertEquals(3_000L, r.totalCollectedMinor) // sin el fondo y sin el pago anulado
        assertEquals(listOf("Efectivo" to 1_000L, "Débito" to 1_000L, "Transferencia" to 1_000L), r.methods.map { it.name to it.amountMinor })
        assertEquals(1, r.voidedCount)
        assertEquals(1_000L, r.voidedAmountMinor)
        assertEquals(2_000L, r.depositsMinor)
        assertEquals(0L, r.withdrawalsMinor)
        assertEquals(500L, r.pendingReviewMinor)
        assertEquals(500L, r.unconfirmedOutMinor)
        // La diferencia de −500 la explica el retiro en revisión.
        assertEquals(0L, r.unexplainedDifferenceMinor)
        assertEquals("Empleado PRUEBA", r.openedByName)
        assertEquals("Faltan monedas PRUEBA", r.note)
        assertEquals(-500L, closed.differenceMinor)
        assertEquals(supervisor, closed.closedByRef)
    }

    @Test
    fun aClosedShiftIsNeverModifiedNorClosedTwice() = runTest {
        signInEmployee()
        val id = busyShift()
        asSupervisor()
        val paidInShift = db.paymentDao().forShift(db.shiftDao().getById(id)!!.uuid).first { it.payment.methodName == "Efectivo" && it.payment.voidedAt == null }
        assertTrue(shifts.closeShift(Money(13_000), null) is AppResult.Ok)
        val queued = db.syncOperationDao().countAll()
        // Prueba 16: un segundo cierre no hace nada, ni en el repositorio ni en la base.
        assertTrue(shifts.closeShift(Money(1), "otra vez") is AppResult.Err)
        assertEquals(0, db.shiftDao().closeIfOpen(id, now, 1, 1, 0, null, null, null, "x"))
        assertEquals(queued, db.syncOperationDao().countAll())
        assertTrue(shifts.addMovement(CashMovementType.DEPOSIT, Money(1), "tarde") is AppResult.Err)
        // Un pago de una caja cerrada no se anula (ni con otra caja abierta).
        signInEmployee(supervisor, "Supervisora PRUEBA", StaffRole.SUPERVISOR)
        assertTrue(shifts.openShift(Money(0)) is AppResult.Ok)
        assertTrue(stays.voidPayment(paidInShift.payment.id, "PRUEBA tardía") is AppResult.Err)
        // Prueba 17: cambiar después la configuración no altera el reporte guardado.
        TestSession.signIn(db, clock)
        assertTrue(PaymentMethodRepository(db, clock).setKind(cashId, PaymentMethodKind.ELECTRONIC) is AppResult.Ok)
        val r = (shifts.closeReport(id) as AppResult.Ok).value
        assertEquals(13_000L, r.expectedCashMinor)
        assertEquals(1_000L, r.cashSalesMinor)
        assertEquals(13_000L, db.shiftDao().getById(id)!!.expectedCashMinor)
    }

    @Test
    fun anOfflineCloseSurvivesARestartAndIsQueuedOnce() = runTest {
        // Prueba 21: todo es local; el cierre queda en la cola una sola vez y sobrevive al reinicio.
        signInEmployee()
        val id = busyShift()
        asSupervisor()
        assertTrue(shifts.closeShift(Money(13_000), null) is AppResult.Ok)
        db.close(); open()
        val s = db.shiftDao().getById(id)!!
        assertEquals(ShiftStatus.CLOSED, s.status)
        assertNotNull(s.closeReport)
        assertTrue(shifts.closeShift(Money(13_000), null) is AppResult.Err)
        val closes = db.syncOperationDao().nextPending(1000).filter { it.type == SyncOperationType.SHIFT_CLOSED }
        assertEquals(1, closes.size)
        assertEquals(s.uuid, closes.single().entityUuid)
    }

    @Test
    fun printAndImageShowTheSameReportWithinThePaperWidth() = runTest {
        signInEmployee()
        val id = busyShift()
        asSupervisor()
        assertTrue(shifts.closeShift(Money(12_000), "Faltan monedas PRUEBA") is AppResult.Ok)
        val r = (shifts.closeReport(id) as AppResult.Ok).value
        val rows = ShiftReportLayout.rows(r, { "22/10/2026 10:00" }, { "10:00" }, "22/10/2026 18:00")

        // Prueba 20: ninguna línea supera el ancho imprimible (32 columnas; 16 en doble ancho).
        val lines = ShiftReportPrint.lines(rows)
        lines.filterIsInstance<TicketLine.Text>().forEach {
            assertTrue("${it.text} (${it.text.length})", it.text.length <= if (it.big) TicketLayout.BIG_WIDTH else TicketLayout.WIDTH)
        }
        // Prueba 18: el papel lleva cada importe del reporte (los mismos que la imagen).
        val paper = lines.filterIsInstance<TicketLine.Text>().joinToString("\n") { it.text }
        rows.filterIsInstance<ReportRow.Value>().forEach { assertTrue(it.value, paper.contains(it.value)) }
        listOf("CLP 3.000", "CLP 13.000", "CLP 12.000", "CLP -1.000", "CLP 500").forEach { assertTrue(it, paper.contains(it)) }

        val printer = FakePrinter()
        val service = PrintService(db, clock, SettingsRepository(db, clock), printer, log = {})
        assertEquals(PrintStatus.SENT_UNCONFIRMED, (service.printShiftReport(r) as AppResult.Ok).value)
        assertEquals(1, printer.sent.size)
        printer.paper = PaperStatus.OUT
        assertTrue(service.printShiftReport(r) is AppResult.Err)
        printer.paper = PaperStatus.UNKNOWN
        printer.error = "Impresora no conectada"
        assertTrue(service.printShiftReport(r) is AppResult.Err)
        assertEquals(1, printer.sent.size)
    }

    @Test
    fun theImageIsSharedThroughTheFileProviderAndCleanedUp() = runTest {
        // Prueba 19.
        signInEmployee()
        val id = busyShift()
        asSupervisor()
        assertTrue(shifts.closeShift(Money(13_000), null) is AppResult.Ok)
        val r = (shifts.closeReport(id) as AppResult.Ok).value
        val rows = ShiftReportLayout.rows(r, { "22/10/2026 10:00" }, { "10:00" }, "22/10/2026 18:00")
        val bitmap = ShiftReportImage.render(context, rows)
        assertEquals(ShiftReportImage.WIDTH, bitmap.width)
        assertTrue(bitmap.height > 600)
        val file = ShiftReportShare.writeTemp(context, ShiftReportShare.fileName(r.shortId), byteArrayOf(1, 2, 3))
        val chooser = ShiftReportShare.shareIntent(context, file, "NEGOCIO PRUEBA")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/png", send.type)
        val uri = send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("content", uri.scheme)
        assertEquals(ShiftReportShare.authority(context), uri.authority)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        // Los temporales viejos se borran; los recientes se conservan para la app elegida.
        assertEquals(0, ShiftReportShare.cleanup(context, now = file.lastModified() + 1_000))
        assertEquals(1, ShiftReportShare.cleanup(context, now = file.lastModified() + ShiftReportShare.KEEP_MS + 1))
        assertFalse(file.exists())
    }
}
