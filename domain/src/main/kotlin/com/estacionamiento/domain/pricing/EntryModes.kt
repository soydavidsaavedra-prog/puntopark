package com.estacionamiento.domain.pricing

import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.TariffQuickMode

/** Modalidad elegida con los atajos de la pantalla de ingreso. */
enum class EntryMode {
    /** Tarifa general (sin tipo de vehículo). Es la opción por defecto. */
    NORMAL,

    /** Tarifa vigente del tipo de vehículo «Camión». */
    TRUCK,

    /** Cliente exclusivo: convenio de tarifa acordada (p. ej. tarifa fija por el día). */
    EXCLUSIVE,

    /** Ticket diario: la tarifa marcada con esa modalidad, nunca otra. */
    DAILY,
}

/** Un convenio visto como candidato a la modalidad de cliente exclusivo. */
data class ExclusiveOption(
    val agreementId: Long,
    val name: String,
    val kind: AgreementKind,
    val active: Boolean,
    val validity: Validity,
    /** null = cualquier tipo de vehículo. */
    val vehicleTypeId: Long?,
    val agreedTariffId: Long?,
)

/** Resultado de elegir una modalidad: qué tarifa y convenio quedan, o por qué no se puede registrar. */
sealed interface EntrySelection {
    val mode: EntryMode

    /** [tariffId] null = hay varias tarifas posibles y el operador debe elegir una a mano. */
    data class Ready(
        override val mode: EntryMode,
        val vehicleTypeId: Long?,
        val tariffId: Long?,
        val agreementId: Long? = null,
    ) : EntrySelection

    /** Hay varios convenios posibles: no se elige uno por el operador. */
    data class NeedsChoice(override val mode: EntryMode, val options: List<ExclusiveOption>) : EntrySelection

    /** La modalidad no está configurada: no se debe registrar con otra tarifa. */
    data class Unavailable(override val mode: EntryMode, val reason: String) : EntrySelection
}

/**
 * Atajos de tarifa al registrar un ingreso. Solo usa tarifas y convenios ya
 * configurados (nunca precios fijos en la interfaz), funciona sin conexión con
 * lo guardado en el teléfono y nunca adivina: si falta información, lo dice.
 */
object EntryModeRules {
    fun resolve(
        mode: EntryMode,
        tariffs: List<TariffCandidate>,
        truckTypeId: Long?,
        agreements: List<ExclusiveOption>,
        at: Long,
        chosenAgreementId: Long? = null,
    ): EntrySelection = when (mode) {
        EntryMode.NORMAL -> {
            val general = normalTariffs(tariffs, agreements, at)
            val marked = general.filter { it.quickMode == TariffQuickMode.GENERAL }
            when {
                general.isEmpty() -> EntrySelection.Unavailable(mode, "No hay una tarifa normal vigente. Créala en «Tarifas».")
                marked.size == 1 -> EntrySelection.Ready(mode, null, marked.single().id)
                else -> EntrySelection.Ready(mode, null, general.singleOrNull()?.id)
            }
        }
        EntryMode.DAILY -> {
            val daily = TariffRules.usable(tariffs, null, at).filter { it.quickMode == TariffQuickMode.DAILY }
            when (daily.size) {
                0 -> EntrySelection.Unavailable(mode, "No hay una tarifa de ticket diario vigente. Márcala en «Tarifas» con la modalidad «Ticket diario».")
                1 -> EntrySelection.Ready(mode, null, daily.single().id)
                else -> EntrySelection.Unavailable(mode, "Hay más de una tarifa de ticket diario vigente. Deja solo una activa en «Tarifas».")
            }
        }
        EntryMode.TRUCK -> when {
            truckTypeId == null -> EntrySelection.Unavailable(mode, "No existe el tipo de vehículo «Camión». Créalo en «Tipos de vehículo».")
            else -> TariffRules.suggested(tariffs, truckTypeId, at)
                ?.let { EntrySelection.Ready(mode, truckTypeId, it.id) }
                ?: EntrySelection.Unavailable(mode, "No hay una tarifa vigente para camiones. Créala en «Tarifas» asociada al tipo «Camión».")
        }
        EntryMode.EXCLUSIVE -> {
            val options = exclusiveOptions(tariffs, agreements, at)
            val chosen = chosenAgreementId?.let { id -> options.firstOrNull { it.agreementId == id } }
            when {
                options.isEmpty() -> EntrySelection.Unavailable(
                    mode, "No hay convenios de cliente exclusivo vigentes. Configura en «Convenios» uno de tipo «Tarifa acordada».",
                )
                chosen != null -> chosen.toReady()
                options.size == 1 -> options.single().toReady()
                else -> EntrySelection.NeedsChoice(mode, options)
            }
        }
    }

    /**
     * Tarifas generales para un ingreso normal. Las tarifas acordadas de convenios
     * de cliente exclusivo quedan fuera: solo se usan a través de su convenio.
     */
    fun normalTariffs(tariffs: List<TariffCandidate>, agreements: List<ExclusiveOption>, at: Long): List<TariffCandidate> {
        val reserved = agreements.filter { it.kind == AgreementKind.AGREED_TARIFF && it.active }.mapNotNull { it.agreedTariffId }.toSet()
        return TariffRules.usable(tariffs, null, at).filter { it.id !in reserved && it.quickMode.allowedInNormal() }
    }

    /**
     * Si [tariffQuickMode] es la tarifa que corresponde a [mode], null; si no, el motivo.
     * Una tarifa de ticket diario solo entra como ticket diario, y el ticket diario solo
     * con su tarifa: así nunca se cobra por bloques una estancia de ticket diario.
     */
    fun tariffMismatch(mode: EntryMode, tariffQuickMode: TariffQuickMode?): String? = when {
        mode == EntryMode.DAILY && tariffQuickMode != TariffQuickMode.DAILY -> "El ticket diario se registra solo con la tarifa de ticket diario"
        mode != EntryMode.DAILY && tariffQuickMode == TariffQuickMode.DAILY -> "La tarifa de ticket diario se registra solo con el botón «Ticket diario»"
        else -> null
    }

    /** Las tarifas de ticket diario y de camión no compiten con la normal. */
    private fun TariffQuickMode?.allowedInNormal() = this == null || this == TariffQuickMode.GENERAL

    /** Convenios de tarifa acordada activos, vigentes y con su tarifa utilizable ahora. */
    fun exclusiveOptions(tariffs: List<TariffCandidate>, agreements: List<ExclusiveOption>, at: Long): List<ExclusiveOption> =
        agreements.filter { a ->
            a.kind == AgreementKind.AGREED_TARIFF && a.agreedTariffId != null &&
                AgreementRules.applyError(AgreementCandidate(a.name, a.active, a.validity, a.vehicleTypeId), a.vehicleTypeId, at) == null &&
                TariffRules.usable(tariffs, a.vehicleTypeId, at).any { it.id == a.agreedTariffId }
        }

    private fun ExclusiveOption.toReady() = EntrySelection.Ready(EntryMode.EXCLUSIVE, vehicleTypeId, agreedTariffId, agreementId)
}
