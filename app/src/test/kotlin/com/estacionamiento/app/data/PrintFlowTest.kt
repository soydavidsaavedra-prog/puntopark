package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.Branding
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.SettingsRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.printer.PrintService
import com.estacionamiento.app.printer.PrinterPort
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PrintDocumentType
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.printer.escpos.PaperStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import com.estacionamiento.printer.escpos.TicketLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PrintFlowTest {
    private class FakePrinter : PrinterPort {
        val sent = mutableListOf<ByteArray>()
        var error: String? = null
        var paper = PaperStatus.UNKNOWN
        override suspend fun send(data: ByteArray): String? {
            if (error == null) sent += data
            return error
        }
        var incomplete = false
        override suspend fun paperStatus() = paper
        override fun markIncomplete() { incomplete = true }
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "print-flow-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var stays: StayRepository
    private lateinit var printer: FakePrinter
    private lateinit var service: PrintService
    private var tariffId = 0L
    private var methodId = 0L

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        TestSession.signInWithOpenShift(db, clock)
        val settings = SettingsRepository(db, clock)
        stays = StayRepository(db, clock)
        printer = FakePrinter()
        service = PrintService(db, clock, settings, printer, log = {})
        tariffId = (TariffRepository(db, clock).save(
            null,
            TariffParams(0, 0, "Prueba", TariffMode.PER_MINUTE, Money(10), 1, 1, 0, GraceMode.ALWAYS_DEDUCTED, null, null, 1, AmountRounding.UP),
        ) as AppResult.Ok).value
        methodId = (PaymentMethodRepository(db, clock).add("Metodo A") as AppResult.Ok).value
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun enter(): EntryOutcome.Created =
        (stays.registerEntry("AB1234", tariffId, null) as AppResult.Ok).value as EntryOutcome.Created

    private fun ascii(bytes: ByteArray) = String(bytes, Charsets.ISO_8859_1)

    @Test
    fun entryTicketIsQueuedPendingUntilSent() = runTest {
        val e = enter()
        val open = service.openJobs.first()
        assertEquals(1, open.size)
        assertEquals(PrintStatus.PENDING, open.single().job.status)
        assertEquals("AB1234", open.single().plate)
        assertEquals(e.stay.publicCode, open.single().publicCode)
    }

    @Test
    fun successfulSendIsNotAConfirmation() = runTest {
        val e = enter()
        assertEquals(PrintStatus.SENT_UNCONFIRMED, (service.print(e.printJobId) as AppResult.Ok).value)
        assertEquals(PrintStatus.SENT_UNCONFIRMED, db.stayDao().getById(e.stay.id)!!.printStatus)
        val text = ascii(printer.sent.single())
        assertTrue(text.contains(e.stay.publicCode.substring(0, 4)))
        assertTrue(text.contains("AB1234"))
        // El nombre va en letra grande y puede ocupar varias líneas: se busca cada línea.
        for (line in TicketLayout.wrapped(Branding.NAME, TicketLayout.BIG_WIDTH)) assertTrue(line, text.contains(line))

        assertTrue(service.confirm(e.printJobId) is AppResult.Ok)
        assertEquals(PrintStatus.CONFIRMED, db.stayDao().getById(e.stay.id)!!.printStatus)
        assertTrue(db.operationLogDao().forStay(e.stay.id).any { it.type == OperationType.TICKET_PRINT_CONFIRMED })
    }

    @Test
    fun cannotConfirmWhatWasNeverSent() = runTest {
        val e = enter()
        assertTrue(service.confirm(e.printJobId) is AppResult.Err)
        printer.error = "Impresora no conectada"
        service.print(e.printJobId)
        assertTrue(service.confirm(e.printJobId) is AppResult.Err)
    }

    @Test
    fun printerErrorKeepsStayAndAllowsRetry() = runTest {
        printer.error = "Impresora no conectada"
        val e = enter()
        assertEquals(PrintStatus.ERROR, (service.print(e.printJobId) as AppResult.Ok).value)
        val stay = db.stayDao().getById(e.stay.id)!!
        assertEquals(StayStatus.ACTIVE, stay.status)
        assertEquals(PrintStatus.ERROR, stay.printStatus)
        val job = db.printJobDao().getById(e.printJobId)!!
        assertEquals(1, job.attempts)
        assertEquals("Impresora no conectada", job.lastError)
        assertEquals(1, db.stayDao().countAll())

        printer.error = null
        assertEquals(PrintStatus.SENT_UNCONFIRMED, (service.print(e.printJobId) as AppResult.Ok).value)
        assertEquals(2, db.printJobDao().getById(e.printJobId)!!.attempts)
        assertEquals(1, db.stayDao().countAll())
    }

    @Test
    fun reprintKeepsSameCodeAndDoesNotCreateStay() = runTest {
        val e = enter()
        service.print(e.printJobId)
        val reprintId = (service.reprint(e.stay.id) as AppResult.Ok).value
        val reprint = db.printJobDao().getById(reprintId)!!
        assertEquals(2, reprint.copyNumber)
        assertEquals(e.stay.id, reprint.stayId)
        assertEquals(1, db.stayDao().countAll())
        val first = ascii(printer.sent[0])
        val second = ascii(printer.sent[1])
        assertTrue(second.contains("REIMPRESION - COPIA 2"))
        assertTrue(first.contains("EST1:").not()) // el QR va como imagen, no como texto
        // Mismo código impreso en ambos tickets.
        val display = e.stay.publicCode.substring(0, 4) + "-" + e.stay.publicCode.substring(4)
        assertTrue(first.contains(display) && second.contains(display))
        assertTrue(db.operationLogDao().forStay(e.stay.id).any { it.type == OperationType.TICKET_REPRINTED })
    }

    @Test
    fun noPaperReportedByPrinterBlocksSending() = runTest {
        printer.paper = PaperStatus.OUT
        val e = enter()
        assertEquals(PrintStatus.ERROR, (service.print(e.printJobId) as AppResult.Ok).value)
        assertTrue(printer.sent.isEmpty())
    }

    @Test
    fun interruptedSendIsRecoveredAsError() = runTest {
        val e = enter()
        val job = db.printJobDao().getById(e.printJobId)!!
        db.printJobDao().update(job.copy(status = PrintStatus.SENDING))
        service.recoverInterrupted()
        assertTrue(printer.incomplete) // se limpia la impresora antes del siguiente ticket
        assertEquals(PrintStatus.ERROR, db.printJobDao().getById(e.printJobId)!!.status)
        assertEquals(PrintStatus.ERROR, db.stayDao().getById(e.stay.id)!!.printStatus)
    }

    @Test
    fun exitReceiptOnlyForClosedStays() = runTest {
        val e = enter()
        assertTrue(service.printExitReceipt(e.stay.id) is AppResult.Err)
        now += 5 * 60_000
        stays.checkout(CheckoutRequest(e.stay.id, now, Money(50), methodId, null, "k"), false, CurrencySpec("CLP", 0))
        val id = (service.printExitReceipt(e.stay.id) as AppResult.Ok).value
        assertEquals(PrintDocumentType.EXIT_RECEIPT, db.printJobDao().getById(id)!!.documentType)
        val text = ascii(printer.sent.last())
        assertTrue(text.contains("COMPROBANTE DE PAGO"))
        assertTrue(text.contains("TOTAL: CLP 50"))
        assertTrue(text.contains("Metodo A"))
        // El comprobante no altera el estado del ticket de entrada.
        assertEquals(PrintStatus.PENDING, db.stayDao().getById(e.stay.id)!!.printStatus)
    }

    @Test
    fun cancelledJobCannotBePrinted() = runTest {
        val e = enter()
        assertTrue(service.cancel(e.printJobId) is AppResult.Ok)
        assertTrue(service.print(e.printJobId) is AppResult.Err)
        assertTrue(printer.sent.isEmpty())
    }
}
