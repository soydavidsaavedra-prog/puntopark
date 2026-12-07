package com.estacionamiento.domain.tariff

import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode

/**
 * Parámetros de una tarifa tal como estaban en un momento dado. Se guarda como
 * instantánea en cada estancia (al entrar y al cobrar) para que los cambios
 * posteriores de tarifa no alteren cobros históricos.
 *
 * Los valores los define siempre el operador: la app no trae precios de fábrica.
 */
data class TariffParams(
    val tariffId: Long,
    val version: Int,
    val name: String,
    val mode: TariffMode,
    /** Precio de una unidad ([unitMinutes] minutos). En FLAT, precio por estancia. */
    val unitPrice: Money,
    val unitMinutes: Int,
    /** Fracción mínima de cobro en minutos; el tiempo se redondea hacia arriba a fracciones. */
    val fractionMinutes: Int,
    val graceMinutes: Int,
    val graceMode: GraceMode,
    /** Importe máximo por ventana, o null si no hay máximo. */
    val maxAmount: Money?,
    /** Ventana del máximo en minutos (p. ej. 1440); null = máximo por estancia completa. */
    val maxWindowMinutes: Int?,
    /** Múltiplo al que se redondea el importe final, en unidades menores (1 = sin redondeo). */
    val roundingStep: Long,
    val rounding: AmountRounding,
    /** Cargo inicial: se suma una vez al superar la cortesía y cuenta dentro del máximo. */
    val initialAmount: Money = Money.ZERO,
    /** Importe mínimo una vez superada la cortesía (antes de descuentos), o null. */
    val minAmount: Money? = null,
    /** Tipo de vehículo al que se limita la tarifa; null = cualquier vehículo. */
    val vehicleTypeId: Long? = null,
    /** Nombre del tipo de vehículo en el momento de la instantánea. */
    val vehicleTypeName: String? = null,
    /** Modalidad rápida (General, Camión o Ticket diario); null = tarifa que se elige a mano. */
    val quickMode: TariffQuickMode? = null,
    /**
     * Tramos iniciales (solo en PER_BLOCK), ordenados por [TariffTier.upToMinutes]. Si hay
     * tramos, una estancia de hasta el último tramo paga el precio del primer tramo que la
     * cubre; después se suma el precio por bloque por el tiempo que pasa del último tramo.
     * Vacío = tarifa por bloques normal.
     */
    val tiers: List<TariffTier> = emptyList(),
) {
    /** Devuelve el primer problema de configuración, o null si es válida. */
    fun validationError(): String? = when {
        name.isBlank() -> "El nombre de la tarifa es obligatorio"
        unitPrice.isNegative -> "El precio no puede ser negativo"
        mode != TariffMode.FLAT && unitMinutes <= 0 -> "La duración de la unidad debe ser mayor que 0"
        mode == TariffMode.PER_MINUTE && unitMinutes != 1 -> "En cobro por minuto la unidad es 1 minuto"
        mode != TariffMode.FLAT && fractionMinutes <= 0 -> "La fracción debe ser mayor que 0"
        mode != TariffMode.FLAT && fractionMinutes > unitMinutes -> "La fracción no puede superar la unidad"
        mode != TariffMode.FLAT && unitMinutes % fractionMinutes != 0 -> "La unidad debe ser múltiplo de la fracción"
        graceMinutes < 0 -> "La cortesía no puede ser negativa"
        maxAmount != null && maxAmount.isNegative -> "El máximo no puede ser negativo"
        maxWindowMinutes != null && maxWindowMinutes <= 0 -> "La ventana del máximo debe ser mayor que 0"
        maxWindowMinutes != null && maxAmount == null -> "Una ventana de máximo requiere un importe máximo"
        roundingStep <= 0 -> "El paso de redondeo debe ser al menos 1"
        initialAmount.isNegative -> "El cargo inicial no puede ser negativo"
        mode == TariffMode.FLAT && !initialAmount.isZero -> "Una tarifa fija no lleva cargo inicial"
        minAmount != null && minAmount.isNegative -> "El mínimo no puede ser negativo"
        minAmount != null && maxAmount != null && minAmount > maxAmount -> "El mínimo no puede superar el máximo"
        quickMode == TariffQuickMode.GENERAL && vehicleTypeId != null -> "La tarifa General es para cualquier vehículo"
        quickMode == TariffQuickMode.TRUCK && vehicleTypeId == null -> "La tarifa de Camión debe ir asociada al tipo de vehículo «Camión»"
        quickMode == TariffQuickMode.DAILY && tiers.isNotEmpty() -> "El ticket diario no lleva tramos"
        quickMode == TariffQuickMode.DAILY -> DailyTicket.configError(this)
        else -> TariffTier.validationError(tiers, mode, maxWindowMinutes)
    }
}

/** Un tramo: hasta [upToMinutes] minutos (inclusive) se cobra [price] en total. */
data class TariffTier(val upToMinutes: Int, val price: Money) {
    companion object {
        const val MAX_TIERS = 12

        fun validationError(tiers: List<TariffTier>, mode: TariffMode, maxWindowMinutes: Int?): String? {
            if (tiers.isEmpty()) return null
            if (mode != TariffMode.PER_BLOCK) return "Los tramos solo se usan en tarifas por bloques"
            if (maxWindowMinutes != null) return "Una tarifa con tramos no lleva máximo por ventana"
            if (tiers.size > MAX_TIERS) return "Máximo $MAX_TIERS tramos"
            tiers.forEachIndexed { i, t ->
                if (t.upToMinutes <= 0) return "Cada tramo debe durar más de 0 minutos"
                if (t.price.isNegative) return "El precio de un tramo no puede ser negativo"
                if (i > 0) {
                    val prev = tiers[i - 1]
                    if (t.upToMinutes <= prev.upToMinutes) return "Los tramos deben ir de menor a mayor tiempo"
                    if (t.price < prev.price) return "Un tramo no puede costar menos que el anterior"
                }
            }
            return null
        }

        /** «20=500, 40=800, 60=1500» → tramos. null si el texto no se entiende. Vacío → lista vacía. */
        fun parse(text: String?): List<TariffTier>? {
            if (text.isNullOrBlank()) return emptyList()
            return text.split(',').map { part ->
                val bits = part.split('=', ':').map { it.trim().replace(".", "").removePrefix("$").trim() }
                if (bits.size != 2) return null
                val minutes = bits[0].toIntOrNull() ?: return null
                val price = bits[1].toLongOrNull() ?: return null
                TariffTier(minutes, Money(price))
            }
        }

        /** Texto que entiende [parse]; vacío si no hay tramos. */
        fun format(tiers: List<TariffTier>): String = tiers.joinToString(", ") { "${it.upToMinutes}=${it.price.minor}" }
    }
}
