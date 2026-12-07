package com.estacionamiento.domain.pricing

import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.SpecialTicketIssueStatus
import com.estacionamiento.domain.model.TariffQuickMode

/** Vigencia [from, to]: [to] null = sin fecha de término. */
data class Validity(val from: Long, val to: Long?) {
    fun error(): String? = if (to != null && to < from) "La fecha de término es anterior a la de inicio" else null

    fun contains(at: Long) = at >= from && (to == null || at <= to)

    fun overlaps(other: Validity): Boolean =
        (to == null || other.from <= to) && (other.to == null || from <= other.to)
}

/** Una tarifa vista para elegirla al registrar un ingreso. */
data class TariffCandidate(
    val id: Long,
    val name: String,
    val vehicleTypeId: Long?,
    val validity: Validity,
    val active: Boolean,
    /** Modalidad rápida de la tarifa; null = se elige a mano. */
    val quickMode: TariffQuickMode? = null,
)

/**
 * Tarifas por tipo de vehículo. Las tarifas sin tipo («para cualquier vehículo»)
 * se eligen a mano como hasta ahora; las de un tipo concreto se proponen solas.
 */
object TariffRules {
    /**
     * Error si [candidate] se superpone con otra tarifa activa del mismo tipo de
     * vehículo; así nunca hay dos precios posibles para un vehículo en un instante.
     * Las tarifas sin tipo no se comparan entre sí (se eligen a mano).
     */
    fun overlapError(candidate: TariffCandidate, others: List<TariffCandidate>): String? {
        candidate.validity.error()?.let { return it }
        if (!candidate.active) return null
        // Una modalidad rápida apunta a una sola tarifa en cada instante.
        candidate.quickMode?.let { qm ->
            others.firstOrNull { it.id != candidate.id && it.active && it.quickMode == qm && it.validity.overlaps(candidate.validity) }
                ?.let { return "Ya hay otra tarifa vigente para esa modalidad: «${it.name}»" }
        }
        if (candidate.vehicleTypeId == null) return null
        val clash = others.firstOrNull {
            it.id != candidate.id && it.active && it.vehicleTypeId == candidate.vehicleTypeId && it.validity.overlaps(candidate.validity)
        } ?: return null
        return "Se superpone con la tarifa «${clash.name}» para el mismo tipo de vehículo"
    }

    /** Tarifas que se pueden usar en [at] para [vehicleTypeId] (las del tipo y las de cualquier vehículo). */
    fun usable(all: List<TariffCandidate>, vehicleTypeId: Long?, at: Long): List<TariffCandidate> =
        all.filter { it.active && it.validity.contains(at) && (it.vehicleTypeId == null || it.vehicleTypeId == vehicleTypeId) }

    /** Tarifa propuesta para el tipo: la única vigente de ese tipo, o null si hay que elegir a mano. */
    fun suggested(all: List<TariffCandidate>, vehicleTypeId: Long?, at: Long): TariffCandidate? {
        if (vehicleTypeId == null) return null
        return usable(all, vehicleTypeId, at).filter { it.vehicleTypeId == vehicleTypeId }.singleOrNull()
    }
}

/** Un convenio visto para aplicarlo a una estancia. */
data class AgreementCandidate(
    val name: String,
    val active: Boolean,
    val validity: Validity,
    /** null = cualquier tipo de vehículo. */
    val vehicleTypeId: Long?,
)

object AgreementRules {
    /** Por qué no se puede aplicar el convenio a esta estancia, o null si se puede. */
    fun applyError(a: AgreementCandidate, stayVehicleTypeId: Long?, at: Long): String? = when {
        !a.active -> "El convenio «${a.name}» está desactivado"
        at < a.validity.from -> "El convenio «${a.name}» aún no está vigente"
        a.validity.to != null && at > a.validity.to -> "El convenio «${a.name}» está vencido"
        a.vehicleTypeId != null && a.vehicleTypeId != stayVehicleTypeId -> "El convenio «${a.name}» no aplica a este tipo de vehículo"
        else -> null
    }
}

/** Estado de un ticket especial emitido, para validarlo al cobrar. */
data class TicketIssueState(
    val status: SpecialTicketIssueStatus,
    val validity: Validity,
    /** null = usos ilimitados. */
    val maxUses: Int?,
    val usesCount: Int,
)

object SpecialTicketRules {
    fun definitionError(terms: SpecialTicketTerms, validity: Validity, maxUses: Int?): String? =
        terms.validationError() ?: validity.error() ?: if (maxUses != null && maxUses <= 0) "Los usos deben ser al menos 1" else null

    /** Por qué no se puede usar el ticket en [at], o null si se puede. */
    fun useError(t: TicketIssueState, at: Long): String? = when {
        t.status == SpecialTicketIssueStatus.VOIDED -> "El ticket especial está anulado"
        t.status == SpecialTicketIssueStatus.EXHAUSTED || (t.maxUses != null && t.usesCount >= t.maxUses) -> "El ticket especial ya no tiene usos disponibles"
        at < t.validity.from -> "El ticket especial aún no está vigente"
        t.status == SpecialTicketIssueStatus.EXPIRED || (t.validity.to != null && at > t.validity.to) -> "El ticket especial está vencido"
        else -> null
    }

    /** Estado tras registrar un uso más. */
    fun afterUse(t: TicketIssueState): TicketIssueState {
        val uses = t.usesCount + 1
        val status = if (t.maxUses != null && uses >= t.maxUses) SpecialTicketIssueStatus.EXHAUSTED else t.status
        return t.copy(usesCount = uses, status = status)
    }
}

/** Anulación de un pago: el registro queda con su motivo y el saldo se recalcula. */
object PaymentVoidRules {
    fun voidError(alreadyVoided: Boolean, reason: String?): String? = when {
        alreadyVoided -> "El pago ya estaba anulado"
        reason.isNullOrBlank() -> "Indica el motivo de la anulación"
        reason.trim().length < 5 -> "El motivo debe tener al menos 5 caracteres"
        else -> null
    }

    /** Pagado y saldo tras anular: el saldo vuelve a quedar pendiente. */
    fun recompute(total: Money, confirmedPayments: List<Money>): Pair<Money, Money> {
        val paid = confirmedPayments.fold(Money.ZERO, Money::plus)
        return paid to (total - paid)
    }
}
