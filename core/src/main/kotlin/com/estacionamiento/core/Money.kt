package com.estacionamiento.core

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Importe monetario en unidades menores enteras (p. ej. centavos, o pesos si la
 * moneda no tiene decimales). Nunca se usa Float/Double para dinero.
 *
 * El número de decimales de la moneda lo define la configuración del
 * establecimiento ([CurrencySpec]); [Money] solo guarda el entero.
 */
@JvmInline
value class Money(val minor: Long) : Comparable<Money> {
    operator fun plus(other: Money) = Money(Math.addExact(minor, other.minor))
    operator fun minus(other: Money) = Money(Math.subtractExact(minor, other.minor))
    operator fun times(factor: Long) = Money(Math.multiplyExact(minor, factor))
    override fun compareTo(other: Money) = minor.compareTo(other.minor)

    val isZero get() = minor == 0L
    val isNegative get() = minor < 0L

    companion object {
        val ZERO = Money(0)
        fun min(a: Money, b: Money) = if (a <= b) a else b
        fun max(a: Money, b: Money) = if (a >= b) a else b
    }
}

/** Moneda configurada por el operador: código (solo informativo) y decimales. */
data class CurrencySpec(val code: String, val decimals: Int) {
    init {
        require(decimals in 0..3) { "Decimales de moneda fuera de rango: $decimals" }
        require(code.isNotBlank()) { "Código de moneda vacío" }
    }

    companion object {
        /** Peso chileno: la moneda del negocio, sin decimales. */
        val CLP = CurrencySpec("CLP", 0)
    }

    /** Convierte un texto introducido por el operador ("1200", "12,50") a unidades menores. */
    fun parse(input: String): Money? {
        val normalized = input.trim().replace(" ", "").replace(',', '.')
        if (normalized.isEmpty()) return null
        val value = normalized.toBigDecimalOrNull() ?: return null
        if (value.signum() < 0) return null
        if (value.stripTrailingZeros().scale() > decimals) return null
        return try {
            Money(value.movePointRight(decimals).setScale(0, RoundingMode.UNNECESSARY).longValueExact())
        } catch (e: ArithmeticException) {
            null
        }
    }

    /** Texto editable para un importe en unidades menores: 1250 -> "1250" (0 decimales) o "12,50" (2 decimales). */
    fun toInput(minor: Long): String = BigDecimal.valueOf(minor, decimals).toPlainString().replace('.', ',')

    /** Formato para pantalla y ticket, sin símbolo localizado: "CLP 1.200" / "USD 12.50". */
    fun format(money: Money): String {
        val value = BigDecimal.valueOf(money.minor, decimals)
        val abs = value.abs()
        val integerPart = abs.setScale(0, RoundingMode.DOWN).toBigInteger().toString()
        val grouped = integerPart.reversed().chunked(3).joinToString(".").reversed()
        val sign = if (value.signum() < 0) "-" else ""
        val fraction = if (decimals > 0) "," + abs.toPlainString().substringAfter('.', "").padEnd(decimals, '0') else ""
        return "$code $sign$grouped$fraction"
    }
}
