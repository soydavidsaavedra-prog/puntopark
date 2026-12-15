package com.estacionamiento.domain.tariff

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.domain.model.TariffMode

object DurationFormat {
    /** "2 h 05 min", "45 min", "1 d 3 h 00 min". */
    fun minutes(total: Long): String {
        val days = total / 1440
        val hours = (total % 1440) / 60
        val mins = total % 60
        return when {
            days > 0 -> "$days d $hours h ${mins.toString().padStart(2, '0')} min"
            hours > 0 -> "$hours h ${mins.toString().padStart(2, '0')} min"
            else -> "$mins min"
        }
    }
}

/**
 * Desglose textual del cálculo, para pantalla, comprobante y auditoría. Una
 * línea por concepto; las líneas caben en 32 caracteres con importes normales.
 */
object ChargeBreakdown {
    fun describeTariff(p: TariffParams, currency: CurrencySpec): String = when (p.mode) {
        TariffMode.PER_MINUTE -> "${currency.format(p.unitPrice)} por minuto"
        TariffMode.PER_BLOCK -> (if (p.tiers.isNotEmpty()) describeTiers(p, currency) + ", luego " else "") +
            "${currency.format(p.unitPrice)} cada ${DurationFormat.minutes(p.unitMinutes.toLong())}" +
            if (p.fractionMinutes != p.unitMinutes) ", fraccion ${p.fractionMinutes} min" else ""
        TariffMode.FLAT -> "${currency.format(p.unitPrice)} por estancia"
    }

    /**
     * Minutos de cortesía para los tickets impresos (entrada y salida); null si la tarifa no
     * tiene. «Cortesia: 10 min sin costo» o «Cortesia: 10 min (se descuentan)».
     */
    fun graceText(p: TariffParams): String? = if (p.graceMinutes <= 0) null else
        "Cortesia: ${p.graceMinutes} min " + when (p.graceMode) {
            com.estacionamiento.domain.model.GraceMode.FREE_WITHIN_THEN_FULL -> "sin costo"
            com.estacionamiento.domain.model.GraceMode.ALWAYS_DEDUCTED -> "(se descuentan)"
        }

    /** «hasta 20 min $500, hasta 40 min $800». */
    fun describeTiers(p: TariffParams, currency: CurrencySpec): String =
        p.tiers.joinToString(", ") { "hasta ${DurationFormat.minutes(it.upToMinutes.toLong())} ${currency.format(it.price)}" }

    fun lines(
        r: ChargeResult,
        p: TariffParams,
        currency: CurrencySpec,
        agreement: AgreementTerms? = null,
        /** Cómo se llama el descuento en el desglose: «Convenio» o «Ticket». */
        discountLabel: String = "Convenio",
    ): List<String> {
        val out = mutableListOf<String>()
        out += "Tiempo: ${DurationFormat.minutes(r.durationMinutes)}"
        out += "Tarifa: ${p.name}"
        p.vehicleTypeName?.let { out += "Vehiculo: $it" }
        if (r.withinGrace) {
            out += "Dentro de cortesia (${p.graceMinutes} min)"
        } else {
            if (p.graceMinutes > 0 && r.chargeableMinutes < r.durationMinutes) {
                out += "Cortesia descontada: ${p.graceMinutes} min"
            }
            if (agreement != null && agreement.kind == com.estacionamiento.domain.model.AgreementKind.FREE_MINUTES) {
                out += "$discountLabel ${agreement.name}: -${agreement.value} min"
            }
            if (p.mode != TariffMode.FLAT) {
                out += "Cobrado: ${DurationFormat.minutes(r.billedMinutes)}"
            }
            if (!r.initialAmount.isZero) out += "Cargo inicial: ${currency.format(r.initialAmount)}"
            out += "Importe: ${currency.format(r.timeAmount)}"
            if (r.capApplied) out += "Maximo aplicado: ${currency.format(r.cappedAmount)}"
            if (r.minimumApplied) out += "Minimo aplicado: ${currency.format(r.cappedAmount)}"
            if (!r.discount.isZero) out += "$discountLabel ${agreement?.name.orEmpty()}: -${currency.format(r.discount)}"
            if (!r.roundingAdjustment.isZero) {
                val sign = if (r.roundingAdjustment.isNegative) "-" else "+"
                val abs = if (r.roundingAdjustment.isNegative) com.estacionamiento.core.Money(-r.roundingAdjustment.minor) else r.roundingAdjustment
                out += "Redondeo: $sign${currency.format(abs)}"
            }
        }
        out += "TOTAL: ${currency.format(r.total)}"
        return out
    }
}
