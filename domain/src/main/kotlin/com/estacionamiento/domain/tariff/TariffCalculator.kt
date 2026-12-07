package com.estacionamiento.domain.tariff

import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.TariffMode
import java.math.BigDecimal
import java.math.RoundingMode

/** Condiciones de un convenio que modifican el cálculo. AGREED_TARIFF lo resuelve quien llama. */
data class AgreementTerms(val name: String, val kind: AgreementKind, val value: Long) {
    fun validationError(): String? = when (kind) {
        AgreementKind.PERCENT_DISCOUNT -> if (value !in 0..10_000) "El porcentaje debe estar entre 0 y 100" else null
        AgreementKind.FIXED_DISCOUNT, AgreementKind.FREE_MINUTES -> if (value < 0) "El valor no puede ser negativo" else null
        AgreementKind.AGREED_TARIFF -> null
    }
}

/** Resultado determinista del cálculo de una estancia. */
data class ChargeResult(
    /** Duración en minutos completos (los segundos sueltos no cuentan). */
    val durationMinutes: Long,
    /** true si la estancia quedó dentro del tiempo de cortesía. */
    val withinGrace: Boolean,
    /** Minutos sujetos a cobro tras cortesía y convenios de minutos. */
    val chargeableMinutes: Long,
    /** Minutos cobrados tras redondear a fracciones. */
    val billedMinutes: Long,
    /** Importe por tiempo antes del máximo (redondeado a la unidad menor). */
    val timeAmount: Money,
    val capApplied: Boolean,
    /** Importe tras aplicar el máximo. */
    val cappedAmount: Money,
    val discount: Money,
    val roundingAdjustment: Money,
    val total: Money,
    /** Cargo inicial incluido en [timeAmount]. */
    val initialAmount: Money = Money.ZERO,
    /** true si se subió el importe al mínimo de la tarifa. */
    val minimumApplied: Boolean = false,
)

class InvalidStayTimesException(message: String) : IllegalArgumentException(message)

/**
 * Cálculo tarifario. Reglas (documentadas en docs/PLAN.md):
 *
 * 1. Duración = salida − entrada, en minutos completos (se descartan los segundos).
 * 2. Cortesía G: si duración ≤ G el importe es 0. Si se supera, se cobra toda la
 *    duración (FREE_WITHIN_THEN_FULL) o la duración menos G (ALWAYS_DEDUCTED).
 * 3. Convenio de minutos gratis: se restan del tiempo cobrable.
 * 4. Fracciones: el tiempo cobrable se redondea hacia arriba a múltiplos de la
 *    fracción y se cobra proporcionalmente al precio de la unidad. Con tramos
 *    ([TariffParams.tiers]) se cobra el primer tramo que cubre el tiempo y, pasado
 *    el último, su precio más las fracciones del tiempo restante. Con tramos, una
 *    estancia de 0 minutos paga el primer tramo (salvo convenio de minutos gratis).
 * 5. Cargo inicial (si hay): se suma una vez, dentro de la primera ventana.
 *    Máximo: por estancia, o por cada ventana de W minutos cobrables consecutivos.
 *    Mínimo (si hay): el importe tras el máximo no baja del mínimo.
 * 6. Descuento de convenio (porcentaje HALF_UP o importe fijo, sin bajar de 0).
 * 7. Redondeo final al múltiplo configurado.
 * Importes exactos en BigDecimal; se redondea HALF_UP a la unidad menor una sola vez.
 */
object TariffCalculator {
    private const val MILLIS_PER_MINUTE = 60_000L

    fun durationMinutes(entryAtMillis: Long, exitAtMillis: Long): Long {
        if (exitAtMillis < entryAtMillis) {
            throw InvalidStayTimesException("La hora de salida es anterior a la de entrada: revise la hora del teléfono")
        }
        val ms = exitAtMillis - entryAtMillis
        return ms / MILLIS_PER_MINUTE
    }

    fun calculate(
        params: TariffParams,
        entryAtMillis: Long,
        exitAtMillis: Long,
        agreement: AgreementTerms? = null,
    ): ChargeResult {
        params.validationError()?.let { throw IllegalArgumentException("Tarifa inválida: $it") }
        agreement?.validationError()?.let { throw IllegalArgumentException("Convenio inválido: $it") }
        val duration = durationMinutes(entryAtMillis, exitAtMillis)

        val withinGrace = params.graceMinutes > 0 && duration <= params.graceMinutes
        if (withinGrace) {
            return ChargeResult(duration, true, 0, 0, Money.ZERO, false, Money.ZERO, Money.ZERO, Money.ZERO, Money.ZERO)
        }
        var chargeable = when (params.graceMode) {
            GraceMode.FREE_WITHIN_THEN_FULL -> duration
            GraceMode.ALWAYS_DEDUCTED -> duration - params.graceMinutes
        }
        if (agreement?.kind == AgreementKind.FREE_MINUTES) chargeable = maxOf(0, chargeable - agreement.value)

        val max = params.maxAmount?.let { BigDecimal.valueOf(it.minor) }
        val initial = BigDecimal.valueOf(params.initialAmount.minor)
        val billed: Long
        // Importe exacto de cada ventana (una sola si el máximo es por estancia). El cargo
        // inicial se suma a la primera ventana y queda dentro de su máximo.
        val windows: List<BigDecimal>
        if (params.mode == TariffMode.FLAT) {
            billed = 0
            windows = listOf(BigDecimal.valueOf(params.unitPrice.minor))
        } else if (chargeable == 0L && (params.tiers.isEmpty() || agreement?.kind == AgreementKind.FREE_MINUTES)) {
            billed = 0
            windows = emptyList()
        } else {
            val window = params.maxWindowMinutes?.toLong()
            if (max != null && window != null) {
                val fullWindows = chargeable / window
                val rest = chargeable % window
                val fullBilled = billedMinutes(window, params.fractionMinutes)
                val restBilled = if (rest > 0) billedMinutes(rest, params.fractionMinutes) else 0
                billed = fullWindows * fullBilled + restBilled
                val parts = ArrayList<BigDecimal>()
                repeat(fullWindows.toInt()) { parts += amountFor(params, fullBilled) }
                if (restBilled > 0) parts += amountFor(params, restBilled)
                parts[0] = parts[0].add(initial)
                windows = parts
            } else if (params.tiers.isNotEmpty()) {
                // Tramos: precio del primer tramo que cubre el tiempo; pasado el último,
                // su precio más los bloques por el tiempo restante.
                val last = params.tiers.last()
                val tier = params.tiers.firstOrNull { chargeable <= it.upToMinutes }
                if (tier != null) {
                    billed = tier.upToMinutes.toLong()
                    windows = listOf(BigDecimal.valueOf(tier.price.minor).add(initial))
                } else {
                    val extra = billedMinutes(chargeable - last.upToMinutes, params.fractionMinutes)
                    billed = last.upToMinutes + extra
                    windows = listOf(BigDecimal.valueOf(last.price.minor).add(amountFor(params, extra)).add(initial))
                }
            } else {
                billed = billedMinutes(chargeable, params.fractionMinutes)
                windows = listOf(amountFor(params, billed).add(initial))
            }
        }
        val exact = windows.fold(BigDecimal.ZERO, BigDecimal::add)
        val cappedExact = if (max != null) windows.fold(BigDecimal.ZERO) { acc, w -> acc.add(w.min(max)) } else exact
        val timeAmount = toMinor(exact)
        var capped = toMinor(cappedExact)
        val capApplied = capped < timeAmount
        val minimumApplied = params.minAmount != null && windows.isNotEmpty() && capped < params.minAmount
        if (minimumApplied) capped = params.minAmount!!

        val discount = when (agreement?.kind) {
            AgreementKind.PERCENT_DISCOUNT -> toMinor(
                BigDecimal.valueOf(capped.minor).multiply(BigDecimal.valueOf(agreement.value)).divide(BigDecimal.valueOf(10_000))
            )
            AgreementKind.FIXED_DISCOUNT -> Money.min(capped, Money(agreement.value))
            else -> Money.ZERO
        }
        val afterDiscount = capped - discount
        val rounded = roundToStep(afterDiscount, params.roundingStep, params.rounding)
        return ChargeResult(
            durationMinutes = duration,
            withinGrace = false,
            chargeableMinutes = chargeable,
            billedMinutes = billed,
            timeAmount = timeAmount,
            capApplied = capApplied,
            cappedAmount = capped,
            discount = discount,
            roundingAdjustment = rounded - afterDiscount,
            total = rounded,
            initialAmount = if (windows.isNotEmpty() && params.mode != TariffMode.FLAT) params.initialAmount else Money.ZERO,
            minimumApplied = minimumApplied,
        )
    }

    private fun billedMinutes(minutes: Long, fraction: Int): Long {
        val f = fraction.toLong()
        return ((minutes + f - 1) / f) * f
    }

    private fun amountFor(params: TariffParams, billedMinutes: Long): BigDecimal =
        BigDecimal.valueOf(params.unitPrice.minor)
            .multiply(BigDecimal.valueOf(billedMinutes))
            .divide(BigDecimal.valueOf(params.unitMinutes.toLong()), 10, RoundingMode.HALF_UP)

    private fun toMinor(value: BigDecimal) = Money(value.setScale(0, RoundingMode.HALF_UP).longValueExact())

    fun roundToStep(amount: Money, step: Long, rounding: AmountRounding): Money {
        require(step > 0)
        if (step == 1L || amount.isZero) return amount
        val mode = when (rounding) {
            AmountRounding.UP -> RoundingMode.CEILING
            AmountRounding.HALF_UP -> RoundingMode.HALF_UP
            AmountRounding.DOWN -> RoundingMode.FLOOR
        }
        val units = BigDecimal.valueOf(amount.minor).divide(BigDecimal.valueOf(step), 0, mode)
        return Money(units.longValueExact() * step)
    }
}
