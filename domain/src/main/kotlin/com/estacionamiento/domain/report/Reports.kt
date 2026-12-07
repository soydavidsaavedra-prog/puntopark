package com.estacionamiento.domain.report

import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.model.StayStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Estancia tal como entra en un reporte. */
data class ReportStay(
    val publicCode: String,
    val plate: String,
    val vehicleTypeName: String?,
    val entryAt: Long,
    val exitAt: Long?,
    val status: StayStatus,
    val total: Money?,
    val paid: Money,
    val balance: Money?,
    val source: PricingSource?,
)

data class ReportPayment(val paidAt: Long, val amount: Money, val methodName: String, val voided: Boolean)

data class PeriodReport(
    val from: Long,
    val to: Long,
    val entries: Int,
    val exits: Int,
    val voidedStays: Int,
    /** Suma de totales de las estancias cerradas en el período. */
    val charged: Money,
    /** Pagos vigentes recibidos en el período. */
    val collected: Money,
    val collectedByMethod: Map<String, Money>,
    val voidedPayments: Int,
    val voidedPaymentsAmount: Money,
    /** Saldo que quedó sin pagar en estancias cerradas en el período. */
    val pendingBalance: Money,
    val entriesByVehicleType: Map<String, Int>,
    val exitsBySource: Map<PricingSource, Int>,
)

/** Totales de un período [from, to). Función pura: no lee la base de datos. */
object ReportAggregator {
    const val NO_VEHICLE_TYPE = "Sin tipo"

    fun aggregate(from: Long, to: Long, stays: List<ReportStay>, payments: List<ReportPayment>): PeriodReport {
        require(to > from) { "El período está vacío" }
        fun inPeriod(t: Long?) = t != null && t >= from && t < to
        val entered = stays.filter { inPeriod(it.entryAt) }
        val closed = stays.filter { it.status == StayStatus.CLOSED && inPeriod(it.exitAt) }
        val voided = stays.filter { it.status == StayStatus.VOIDED && inPeriod(it.exitAt ?: it.entryAt) }
        val periodPayments = payments.filter { inPeriod(it.paidAt) }
        val valid = periodPayments.filterNot { it.voided }
        val byMethod = LinkedHashMap<String, Money>()
        valid.forEach { byMethod[it.methodName] = (byMethod[it.methodName] ?: Money.ZERO) + it.amount }
        val byType = LinkedHashMap<String, Int>()
        entered.forEach { val k = it.vehicleTypeName ?: NO_VEHICLE_TYPE; byType[k] = (byType[k] ?: 0) + 1 }
        val bySource = LinkedHashMap<PricingSource, Int>()
        closed.forEach { val k = it.source ?: PricingSource.TARIFF; bySource[k] = (bySource[k] ?: 0) + 1 }
        return PeriodReport(
            from = from,
            to = to,
            entries = entered.size,
            exits = closed.size,
            voidedStays = voided.size,
            charged = closed.fold(Money.ZERO) { a, s -> a + (s.total ?: Money.ZERO) },
            collected = valid.fold(Money.ZERO) { a, p -> a + p.amount },
            collectedByMethod = byMethod,
            voidedPayments = periodPayments.count { it.voided },
            voidedPaymentsAmount = periodPayments.filter { it.voided }.fold(Money.ZERO) { a, p -> a + p.amount },
            pendingBalance = closed.fold(Money.ZERO) { a, s -> a + (s.balance ?: Money.ZERO) },
            entriesByVehicleType = byType,
            exitsBySource = bySource,
        )
    }
}

/**
 * CSV (RFC 4180, separador coma, fin de línea CRLF). Las celdas que empiezan
 * por = + - @ se prefijan con un apóstrofo para que una hoja de cálculo no las
 * ejecute como fórmula. Importes en unidades menores enteras.
 */
object Csv {
    fun row(cells: List<String?>): String = cells.joinToString(",") { cell(it.orEmpty()) }

    fun document(header: List<String>, rows: List<List<String?>>): String =
        (listOf(row(header)) + rows.map(::row)).joinToString("\r\n", postfix = "\r\n")

    private fun cell(raw: String): String {
        val safe = if (raw.isNotEmpty() && raw[0] in "=+-@\t\r") "'$raw" else raw
        val needsQuotes = safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuotes) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
    }

    val STAY_HEADER = listOf(
        "codigo", "patente", "tipo_vehiculo", "entrada", "salida", "estado", "total", "pagado", "saldo", "origen_precio",
    )

    fun stays(stays: List<ReportStay>, zone: ZoneId): String {
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone)
        fun time(t: Long?) = t?.let { fmt.format(Instant.ofEpochMilli(it)) }
        return document(STAY_HEADER, stays.map {
            listOf(
                it.publicCode, it.plate, it.vehicleTypeName, time(it.entryAt), time(it.exitAt), it.status.name,
                it.total?.minor?.toString(), it.paid.minor.toString(), it.balance?.minor?.toString(), it.source?.name,
            )
        })
    }

    val PAYMENT_HEADER = listOf("fecha", "importe", "metodo", "anulado")

    fun payments(payments: List<ReportPayment>, zone: ZoneId): String {
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone)
        return document(PAYMENT_HEADER, payments.map {
            listOf(fmt.format(Instant.ofEpochMilli(it.paidAt)), it.amount.minor.toString(), it.methodName, if (it.voided) "si" else "no")
        })
    }
}
