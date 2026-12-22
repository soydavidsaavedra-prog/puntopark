package com.estacionamiento.app.printer

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.PrintJobEntity
import com.estacionamiento.app.data.db.PrintJobWithStay
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.repository.SettingsRepository
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.domain.cash.ShiftCloseReport
import com.estacionamiento.domain.cash.ShiftReportLayout
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.code.QrPayload
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.PrintDocumentType
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.tariff.ChargeBreakdown
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import com.estacionamiento.printer.escpos.EntryTicketData
import com.estacionamiento.printer.escpos.EscPos
import com.estacionamiento.printer.escpos.EscPosStatus
import com.estacionamiento.printer.escpos.ExitReceiptData
import com.estacionamiento.printer.escpos.PaperStatus
import com.estacionamiento.printer.escpos.TicketLayout
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Lo que el servicio necesita de la impresora (la sesión real o un falso en pruebas). */
interface PrinterPort {
    /** null si la pila Bluetooth aceptó los bytes; si no, el error. */
    suspend fun send(data: ByteArray): String?

    /** Estado del papel según DLE EOT 4; UNKNOWN si no responde o no hay enlace. */
    suspend fun paperStatus(): PaperStatus

    /** Un envío anterior quedó a medias: hay que limpiar la impresora antes del siguiente. */
    fun markIncomplete() {}
}

fun PrinterSession.asPort(): PrinterPort = object : PrinterPort {
    override suspend fun send(data: ByteArray) = this@asPort.send(data)
    override fun markIncomplete() = this@asPort.markIncomplete()
    override suspend fun paperStatus(): PaperStatus {
        if (!isConnected) return PaperStatus.UNKNOWN
        val r = query(EscPos.statusRequest(4)) ?: return PaperStatus.UNKNOWN
        return EscPosStatus.paper(r)
    }
}

/**
 * Cola persistente de impresión. El estado de cada trabajo solo avanza así:
 * PENDING → SENDING → SENT_UNCONFIRMED | ERROR; CONFIRMED solo lo pone el
 * operador. Un fallo de impresión nunca toca la estancia ni crea otra.
 * Imprimir no se cancela al salir de la pantalla que lo pidió.
 * Reimprimir crea un trabajo nuevo con el mismo código de estancia.
 */
class PrintService(
    private val db: AppDatabase,
    private val time: TimeSource,
    private val settings: SettingsRepository,
    private val port: PrinterPort,
    private val log: (String) -> Unit,
) {
    private val jobs = db.printJobDao()

    val openJobs: Flow<List<PrintJobWithStay>> = jobs.observeOpen()
    fun jobsForStay(stayId: Long): Flow<List<PrintJobEntity>> = jobs.observeForStay(stayId)

    /** Marca como error los trabajos que quedaron «Enviando» si la app se cerró a mitad. */
    suspend fun recoverInterrupted() {
        db.withTransaction {
            val interrupted = jobs.interrupted()
            if (interrupted.isNotEmpty()) port.markIncomplete()
            interrupted.forEach { job ->
                update(job, PrintStatus.ERROR, error = "Envío interrumpido (la app se cerró). Reintente o reimprima.")
            }
        }
    }

    /** Envía un trabajo. Devuelve el estado resultante o un error de datos. */
    suspend fun print(jobId: Long): AppResult<PrintStatus> = withContext(NonCancellable) { printJob(jobId) }

    private suspend fun printJob(jobId: Long): AppResult<PrintStatus> {
        val job = jobs.getById(jobId) ?: return AppError.NotFound("Trabajo de impresión inexistente").err()
        if (job.status == PrintStatus.CONFIRMED || job.status == PrintStatus.CANCELLED) {
            return AppError.Conflict("Este trabajo ya está ${job.status.label.lowercase()}").err()
        }
        val bytes = try {
            build(job)
        } catch (e: Exception) {
            update(job, PrintStatus.ERROR, error = "No se pudo generar el ticket: ${e.message}")
            return AppError.Unexpected("No se pudo generar el ticket", e.toString()).err()
        }
        val sending = update(job, PrintStatus.SENDING, error = null, countAttempt = true)

        val paper = port.paperStatus()
        if (paper == PaperStatus.OUT) {
            log("Estado: la impresora informa SIN PAPEL; no se envía")
            update(sending, PrintStatus.ERROR, error = "La impresora informa que no tiene papel")
            return PrintStatus.ERROR.ok()
        }
        if (paper == PaperStatus.NEAR_END) log("Estado: papel casi agotado")

        val error = port.send(bytes)
        val final = if (error == null) PrintStatus.SENT_UNCONFIRMED else PrintStatus.ERROR
        update(sending, final, error = error)
        return final.ok()
    }

    /** Crea un trabajo de reimpresión del ticket de entrada (mismo código) y lo envía. */
    suspend fun reprint(stayId: Long): AppResult<Long> = withContext(NonCancellable) {
        val id = db.withTransaction<AppResult<Long>> {
            val stay = db.stayDao().getById(stayId) ?: return@withTransaction AppError.NotFound("La estancia no existe").err()
            val copy = jobs.maxCopy(stayId, PrintDocumentType.ENTRY_TICKET.name) + 1
            val now = time.nowMillis()
            val jobId = jobs.insert(newJob(stayId, PrintDocumentType.ENTRY_TICKET, copy, now))
            db.stayDao().updatePrintStatus(stayId, PrintStatus.PENDING.name, now)
            logOp(OperationType.TICKET_REPRINTED, stay.id, now, "codigo=${stay.publicCode};copia=$copy;trabajo=$jobId")
            jobId.ok()
        }
        if (id is AppResult.Ok) print(id.value)
        id
    }

    /** Encola e imprime el comprobante de salida de una estancia cerrada. */
    suspend fun printExitReceipt(stayId: Long): AppResult<Long> = withContext(NonCancellable) {
        val id = db.withTransaction<AppResult<Long>> {
            val stay = db.stayDao().getById(stayId) ?: return@withTransaction AppError.NotFound("La estancia no existe").err()
            if (stay.status != StayStatus.CLOSED) return@withTransaction AppError.Conflict("La estancia no está cerrada").err()
            val copy = jobs.maxCopy(stayId, PrintDocumentType.EXIT_RECEIPT.name) + 1
            val now = time.nowMillis()
            val jobId = jobs.insert(newJob(stayId, PrintDocumentType.EXIT_RECEIPT, copy, now))
            logOp(OperationType.TICKET_PRINT_REQUESTED, stay.id, now, "comprobante;copia=$copy;trabajo=$jobId")
            jobId.ok()
        }
        if (id is AppResult.Ok) print(id.value)
        id
    }

    /** Página de prueba: se envía directamente, sin cola ni estancia. */
    suspend fun printTestPage(id: String): String? {
        val s = settings.current()
        return port.send(TicketLayout.encode(TicketLayout.testLines(s.parkingName, fmt(time.nowMillis()), id)))
    }

    /** El operador vio el ticket impreso y legible. */
    suspend fun confirm(jobId: Long): AppResult<Unit> = operatorUpdate(jobId, PrintStatus.CONFIRMED, null, OperationType.TICKET_PRINT_CONFIRMED)

    /** El operador indica que no salió o es ilegible. */
    suspend fun reportNotPrinted(jobId: Long): AppResult<Unit> =
        operatorUpdate(jobId, PrintStatus.ERROR, "El operador indicó que no se imprimió o es ilegible", null)

    suspend fun cancel(jobId: Long): AppResult<Unit> = operatorUpdate(jobId, PrintStatus.CANCELLED, null, null)

    private suspend fun operatorUpdate(jobId: Long, status: PrintStatus, error: String?, op: OperationType?): AppResult<Unit> =
        db.withTransaction<AppResult<Unit>> {
            val job = jobs.getById(jobId) ?: return@withTransaction AppError.NotFound("Trabajo inexistente").err()
            if (job.status == PrintStatus.CANCELLED || job.status == PrintStatus.CONFIRMED) {
                return@withTransaction AppError.Conflict("Este trabajo ya está finalizado").err()
            }
            if (status == PrintStatus.CONFIRMED && job.status != PrintStatus.SENT_UNCONFIRMED) {
                return@withTransaction AppError.Conflict("Solo se puede confirmar un ticket que se envió a la impresora").err()
            }
            update(job, status, error)
            if (op != null) logOp(op, job.stayId, time.nowMillis(), "trabajo=${job.id};copia=${job.copyNumber}")
            Unit.ok()
        }

    private suspend fun update(job: PrintJobEntity, status: PrintStatus, error: String?, countAttempt: Boolean = false): PrintJobEntity {
        val now = time.nowMillis()
        val updated = job.copy(
            status = status,
            attempts = if (countAttempt) job.attempts + 1 else job.attempts,
            lastAttemptAt = if (countAttempt) now else job.lastAttemptAt,
            lastError = error ?: if (status == PrintStatus.ERROR) job.lastError else null,
            updatedAt = now,
        )
        jobs.update(updated)
        // El estado visible de la estancia refleja su ticket de entrada.
        if (job.documentType == PrintDocumentType.ENTRY_TICKET && job.stayId != null) {
            db.stayDao().updatePrintStatus(job.stayId, status.name, now)
        }
        if (error != null) log("Trabajo ${job.id}: $error")
        return updated
    }

    private suspend fun build(job: PrintJobEntity): ByteArray {
        val s = settings.current()
        val currency = s.currency
        val parking = s.parkingName
        return when (job.documentType) {
            PrintDocumentType.TEST_PAGE -> TicketLayout.encode(TicketLayout.testLines(parking, fmt(time.nowMillis()), "COLA${job.id}"))
            PrintDocumentType.ENTRY_TICKET -> {
                val stay = requireStay(job)
                val params = TariffSnapshotCodec.decode(stay.tariffSnapshot)
                TicketLayout.encode(
                    TicketLayout.entryLines(
                        EntryTicketData(
                            parkingName = parking,
                            codeDisplay = PublicCode.display(stay.publicCode),
                            qrPayload = QrPayload.forStay(stay.publicCode),
                            plate = stay.plate,
                            entryAt = fmt(stay.entryAt),
                            tariffName = params.name + (stay.vehicleTypeName?.let { " - $it" } ?: ""),
                            tariffDescription = ChargeBreakdown.describeTariff(params, currency),
                            copyNumber = job.copyNumber,
                            printedAt = fmt(time.nowMillis()),
                            grace = ChargeBreakdown.graceText(params),
                        )
                    )
                )
            }
            PrintDocumentType.EXIT_RECEIPT -> {
                val stay = requireStay(job)
                val payments = db.paymentDao().forStay(stay.id).filter { it.status == PaymentStatus.CONFIRMED }
                val balance = stay.balanceMinor ?: 0
                TicketLayout.encode(
                    TicketLayout.exitLines(
                        ExitReceiptData(
                            parkingName = parking,
                            codeDisplay = PublicCode.display(stay.publicCode),
                            plate = stay.plate,
                            entryAt = fmt(stay.entryAt),
                            exitAt = stay.exitAt?.let(::fmt).orEmpty(),
                            breakdown = stay.chargeBreakdown?.lines().orEmpty(),
                            paid = currency.format(Money(stay.paidMinor)),
                            method = payments.lastOrNull()?.methodName,
                            balance = if (balance > 0) currency.format(Money(balance)) else null,
                            printedAt = fmt(time.nowMillis()),
                            grace = runCatching { ChargeBreakdown.graceText(TariffSnapshotCodec.decode(stay.tariffSnapshot)) }.getOrNull(),
                        )
                    )
                )
            }
        }
    }

    /**
     * Imprime el reporte de cierre directamente (no es un ticket de estancia, no va a la
     * cola). SENT_UNCONFIRMED solo significa que la impresora aceptó los bytes: el
     * operador debe ver el papel para saber si salió bien.
     */
    suspend fun printShiftReport(report: ShiftCloseReport): AppResult<PrintStatus> {
        val rows = ShiftReportLayout.rows(report, ::fmt, ::fmtTime, fmt(time.nowMillis()))
        val bytes = TicketLayout.encode(ShiftReportPrint.lines(rows))
        val paper = port.paperStatus()
        val error = if (paper == PaperStatus.OUT) "La impresora informa que no tiene papel" else port.send(bytes)
        logOp(
            OperationType.REPORT_EXPORTED, null, time.nowMillis(),
            "reporte_cierre_impreso;turno=${report.shiftUuid};resultado=${error ?: "enviado_sin_confirmar"}",
        )
        if (error != null) {
            log("Reporte de cierre: $error")
            return AppError.Conflict("No se pudo imprimir: $error").err()
        }
        return PrintStatus.SENT_UNCONFIRMED.ok()
    }

    private suspend fun requireStay(job: PrintJobEntity): StayEntity =
        job.stayId?.let { db.stayDao().getById(it) } ?: throw IllegalStateException("El trabajo no tiene estancia")

    private fun newJob(stayId: Long?, type: PrintDocumentType, copy: Int, now: Long) = PrintJobEntity(
        stayId = stayId, documentType = type, copyNumber = copy, status = PrintStatus.PENDING,
        attempts = 0, lastAttemptAt = null, lastError = null, createdAt = now, updatedAt = now,
    )

    private suspend fun logOp(type: OperationType, stayId: Long?, at: Long, details: String) {
        db.operationLogDao().insert(OperationLogEntity(type = type, stayId = stayId, paymentId = null, at = at, details = details))
    }

    private fun fmt(millis: Long): String = FORMAT.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
    private fun fmtTime(millis: Long): String = TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

    private companion object {
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}
