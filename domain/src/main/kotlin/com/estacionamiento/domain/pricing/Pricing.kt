package com.estacionamiento.domain.pricing

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.model.SpecialTicketMode
import com.estacionamiento.domain.tariff.AgreementTerms
import com.estacionamiento.domain.tariff.ChargeBreakdown
import com.estacionamiento.domain.tariff.ChargeResult
import com.estacionamiento.domain.tariff.DailyTicket
import com.estacionamiento.domain.tariff.DurationFormat
import com.estacionamiento.domain.tariff.TariffCalculator
import com.estacionamiento.domain.tariff.TariffParams

/**
 * Condiciones de un ticket especial al momento de usarlo.
 * [value] depende de [mode]: precio en unidades menores (FLAT_PRICE), puntos
 * básicos de descuento (PERCENT_DISCOUNT, 10000 = 100 %) o 0 (FREE).
 */
data class SpecialTicketTerms(
    val name: String,
    val mode: SpecialTicketMode,
    val value: Long,
    /** Tiempo cubierto por el ticket; null = sin límite. No aplica a PERCENT_DISCOUNT. */
    val maxDurationMinutes: Int?,
) {
    fun validationError(): String? = when {
        name.isBlank() -> "El nombre del ticket es obligatorio"
        mode == SpecialTicketMode.FLAT_PRICE && value < 0 -> "El precio no puede ser negativo"
        mode == SpecialTicketMode.FREE && value != 0L -> "Un ticket sin cargo no lleva precio"
        mode == SpecialTicketMode.PERCENT_DISCOUNT && value !in 1..10_000 -> "El descuento debe estar entre 0,01 y 100 %"
        mode == SpecialTicketMode.PERCENT_DISCOUNT && maxDurationMinutes != null -> "Un ticket de descuento no lleva tiempo máximo"
        maxDurationMinutes != null && maxDurationMinutes <= 0 -> "El tiempo cubierto debe ser mayor que 0"
        else -> null
    }
}

/** Precio final de una estancia, con su origen y su desglose. */
data class PricedCharge(
    val source: PricingSource,
    val durationMinutes: Long,
    val total: Money,
    /** Desglose para pantalla, comprobante y auditoría (una línea por concepto). */
    val lines: List<String>,
    /** Cálculo por tarifa (tarifa normal, convenio o ticket de descuento); null en tickets de precio fijo. */
    val tariffResult: ChargeResult?,
    /** Cálculo del tiempo que excede lo cubierto por un ticket de precio fijo o sin cargo. */
    val overtime: ChargeResult?,
)

/**
 * Decide el precio de una estancia. Prioridad, sin acumular descuentos:
 * ticket especial > convenio > tarifa del vehículo (o la tarifa elegida al entrar).
 *
 * - Ticket de precio fijo o sin cargo: cubre hasta [SpecialTicketTerms.maxDurationMinutes];
 *   el exceso se cobra con la tarifa de exceso (o la de la estancia) desde el fin de lo cubierto.
 * - Ticket de descuento: porcentaje sobre la tarifa de la estancia.
 * - Convenio con tarifa acordada: se cobra con esa tarifa; otros convenios modifican la tarifa.
 * - Ticket diario pasado de sus 24 h: no se calcula ([DailyTicket]); la regla del exceso está pendiente.
 */
object PricingResolver {
    private const val MILLIS_PER_MINUTE = 60_000L

    fun price(
        tariff: TariffParams,
        entryAtMillis: Long,
        exitAtMillis: Long,
        currency: CurrencySpec,
        agreement: AgreementTerms? = null,
        agreedTariff: TariffParams? = null,
        ticket: SpecialTicketTerms? = null,
        overtimeTariff: TariffParams? = null,
    ): PricedCharge {
        if (ticket != null) return priceTicket(ticket, tariff, overtimeTariff, entryAtMillis, exitAtMillis, currency)
        if (agreement != null) {
            if (agreement.kind == AgreementKind.AGREED_TARIFF) {
                val agreed = agreedTariff ?: throw IllegalArgumentException("El convenio «${agreement.name}» no tiene tarifa acordada")
                DailyTicket.requireCovered(agreed, TariffCalculator.durationMinutes(entryAtMillis, exitAtMillis))
                val r = TariffCalculator.calculate(agreed, entryAtMillis, exitAtMillis)
                val lines = listOf("Convenio: ${agreement.name}") + ChargeBreakdown.lines(r, agreed, currency)
                return PricedCharge(PricingSource.AGREEMENT, r.durationMinutes, r.total, lines, r, null)
            }
            DailyTicket.requireCovered(tariff, TariffCalculator.durationMinutes(entryAtMillis, exitAtMillis))
            val r = TariffCalculator.calculate(tariff, entryAtMillis, exitAtMillis, agreement)
            val lines = listOf("Convenio: ${agreement.name}") + ChargeBreakdown.lines(r, tariff, currency, agreement)
            return PricedCharge(PricingSource.AGREEMENT, r.durationMinutes, r.total, lines, r, null)
        }
        DailyTicket.requireCovered(tariff, TariffCalculator.durationMinutes(entryAtMillis, exitAtMillis))
        val r = TariffCalculator.calculate(tariff, entryAtMillis, exitAtMillis)
        return PricedCharge(PricingSource.TARIFF, r.durationMinutes, r.total, ChargeBreakdown.lines(r, tariff, currency), r, null)
    }

    private fun priceTicket(
        ticket: SpecialTicketTerms,
        tariff: TariffParams,
        overtimeTariff: TariffParams?,
        entry: Long,
        exit: Long,
        currency: CurrencySpec,
    ): PricedCharge {
        ticket.validationError()?.let { throw IllegalArgumentException("Ticket inválido: $it") }
        if (ticket.mode == SpecialTicketMode.PERCENT_DISCOUNT) {
            val terms = AgreementTerms(ticket.name, AgreementKind.PERCENT_DISCOUNT, ticket.value)
            DailyTicket.requireCovered(tariff, TariffCalculator.durationMinutes(entry, exit))
            val r = TariffCalculator.calculate(tariff, entry, exit, terms)
            val lines = listOf("Ticket especial: ${ticket.name}") + ChargeBreakdown.lines(r, tariff, currency, terms, "Ticket")
            return PricedCharge(PricingSource.SPECIAL_TICKET, r.durationMinutes, r.total, lines, r, null)
        }
        val duration = TariffCalculator.durationMinutes(entry, exit)
        val price = if (ticket.mode == SpecialTicketMode.FREE) Money.ZERO else Money(ticket.value)
        val covered = ticket.maxDurationMinutes?.toLong()
        val lines = mutableListOf("Tiempo: ${DurationFormat.minutes(duration)}", "Ticket especial: ${ticket.name}")
        lines += if (ticket.mode == SpecialTicketMode.FREE) "Sin cargo" else "Precio ticket: ${currency.format(price)}"
        var overtime: ChargeResult? = null
        if (covered != null) {
            lines += "Incluye: ${DurationFormat.minutes(covered)}"
            if (duration > covered) {
                val extraTariff = overtimeTariff ?: tariff
                DailyTicket.requireCovered(extraTariff, duration - covered)
                // El exceso se calcula como una estancia que empieza donde termina lo cubierto, sin cortesía.
                val r = TariffCalculator.calculate(extraTariff.copy(graceMinutes = 0), entry + covered * MILLIS_PER_MINUTE, exit)
                overtime = r
                lines += "Exceso: ${DurationFormat.minutes(r.durationMinutes)}"
                lines += "Tarifa exceso: ${extraTariff.name}"
                lines += "Importe exceso: ${currency.format(r.total)}"
            }
        }
        val total = price + (overtime?.total ?: Money.ZERO)
        lines += "TOTAL: ${currency.format(total)}"
        return PricedCharge(PricingSource.SPECIAL_TICKET, duration, total, lines, null, overtime)
    }
}
