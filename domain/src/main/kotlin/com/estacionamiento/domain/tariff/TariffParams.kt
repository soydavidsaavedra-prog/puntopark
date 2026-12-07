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
        quickMode == TariffQuickMode.DAILY -> DailyTicket.configError(this)
        else -> null
    }
}
