package com.estacionamiento.domain.tariff

import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode

/** El ticket diario cubre más tiempo del que la app sabe cobrar. */
class DailyExcessPendingException(message: String) : IllegalArgumentException(message)

/**
 * Ticket diario: un precio fijo por las primeras 24 h desde el ingreso, sin cortesía
 * y sin reinicio a medianoche. Se configura con el motor existente (bloque y
 * fracción de 1440 minutos), así que nunca se cobra por bloques de 30 minutos.
 *
 * Lo que se cobra después de las 24 h está pendiente de decisión del dueño (plan,
 * §B.5.5). Mientras tanto la app no calcula ese cobro: no asume otro período de
 * 24 h ni ninguna otra regla.
 */
object DailyTicket {
    const val COVERED_MINUTES = 1440

    const val EXCESS_PENDING_MESSAGE =
        "Este ticket diario supera las 24 h incluidas. La regla para cobrar el tiempo adicional " +
            "aún no está definida, así que la app no calcula este cobro. Consulta al administrador."

    /** Primer problema de una tarifa marcada como ticket diario, o null si es válida. */
    fun configError(p: TariffParams): String? = when {
        p.mode != TariffMode.PER_BLOCK || p.unitMinutes != COVERED_MINUTES || p.fractionMinutes != COVERED_MINUTES ->
            "El ticket diario se cobra por un bloque de 1440 minutos (24 h)"
        p.graceMinutes != 0 -> "El ticket diario no tiene cortesía"
        p.maxAmount != null || p.maxWindowMinutes != null -> "El ticket diario no lleva máximo"
        !p.initialAmount.isZero || p.minAmount != null -> "El ticket diario no lleva cargo inicial ni mínimo"
        else -> null
    }

    /** true si [p] es un ticket diario y [minutes] supera lo cubierto: no hay precio que mostrar. */
    fun excessPending(p: TariffParams, minutes: Long): Boolean = p.quickMode == TariffQuickMode.DAILY && minutes > COVERED_MINUTES

    /** Lanza [DailyExcessPendingException] si [p] es un ticket diario y [minutes] supera lo cubierto. */
    fun requireCovered(p: TariffParams, minutes: Long) {
        if (excessPending(p, minutes)) throw DailyExcessPendingException(EXCESS_PENDING_MESSAGE)
    }
}
