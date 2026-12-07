package com.estacionamiento.domain.tariff

import com.estacionamiento.core.Money
import com.estacionamiento.domain.cliente.Cliente
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode

/** Una tarifa ya guardada, vista para decidir la carga inicial. */
data class ExistingTariff(val name: String, val quickMode: TariffQuickMode?, val vehicleTypeId: Long?, val active: Boolean)

/** Lo que la carga inicial crearía, y por qué se omite lo demás. */
data class SeedPlan(
    val tariffs: List<TariffParams>,
    val methods: List<Pair<String, PaymentMethodKind>>,
    /** Una línea por cosa omitida, para mostrarla al administrador. */
    val skipped: List<String>,
)

/**
 * Tarifas y métodos de pago iniciales del cliente (pesos chilenos), tomados de
 * `cliente/cliente.json` ([Cliente]): General (con sus tramos, si tiene) y Camión por
 * bloque de [Cliente.BLOQUE_MINUTOS] minutos con cortesía 0, y ticket diario por las
 * primeras 24 h; los medios de pago de [Cliente.MEDIOS_PAGO]. Camión y Ticket diario
 * solo si el cliente los usa ([Cliente.USA_CAMION], [Cliente.USA_DIARIO]).
 *
 * La carga solo crea lo que falta y nunca modifica lo existente: una modalidad que
 * ya tiene tarifa (activa o no), o una tarifa activa con el mismo nombre o para el
 * mismo tipo de vehículo, se respeta tal cual; un método con el mismo nombre
 * (sin distinguir mayúsculas ni tildes) no se toca.
 */
object ConfirmedDefaults {
    /** Ajuste que marca que la carga ya se hizo en este teléfono. */
    const val SEED_MARK_KEY = "seed_tarifas_v1"

    val GENERAL = TariffParams(
        tariffId = 0, version = 0, name = "General", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(Cliente.PRECIO_GENERAL), unitMinutes = Cliente.BLOQUE_MINUTOS, fractionMinutes = Cliente.BLOQUE_MINUTOS,
        graceMinutes = 0, graceMode = GraceMode.ALWAYS_DEDUCTED,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
        quickMode = TariffQuickMode.GENERAL,
        tiers = Cliente.TRAMOS.map { (hasta, precio) -> TariffTier(hasta, Money(precio)) },
    )
    val TRUCK = GENERAL.copy(name = "Camión", unitPrice = Money(Cliente.PRECIO_CAMION), quickMode = TariffQuickMode.TRUCK, tiers = emptyList())
    val DAILY = GENERAL.copy(tiers = emptyList(),
        name = "Ticket diario", unitPrice = Money(Cliente.PRECIO_DIARIO),
        unitMinutes = DailyTicket.COVERED_MINUTES, fractionMinutes = DailyTicket.COVERED_MINUTES,
        quickMode = TariffQuickMode.DAILY,
    )
    val METHODS: List<Pair<String, PaymentMethodKind>> = Cliente.MEDIOS_PAGO

    /** Las tarifas que crea la carga: General siempre; Camión y Ticket diario si el cliente las usa. */
    val ALL: List<TariffParams> = listOf(GENERAL, TRUCK, DAILY)
    val BASES: List<TariffParams> = listOfNotNull(GENERAL, TRUCK.takeIf { Cliente.USA_CAMION }, DAILY.takeIf { Cliente.USA_DIARIO })

    fun plan(
        tariffs: List<ExistingTariff>,
        methodNames: List<String>,
        truckTypeId: Long?,
        bases: List<TariffParams> = BASES,
    ): SeedPlan {
        val create = mutableListOf<TariffParams>()
        val skipped = mutableListOf<String>()
        for (base in bases) {
            val mode = base.quickMode!!
            val params = if (mode == TariffQuickMode.TRUCK) base.copy(vehicleTypeId = truckTypeId) else base
            val marked = tariffs.firstOrNull { it.quickMode == mode }
            val sameName = tariffs.firstOrNull { it.active && same(it.name, params.name) }
            val sameType = params.vehicleTypeId?.let { vt -> tariffs.firstOrNull { it.active && it.vehicleTypeId == vt } }
            when {
                marked != null -> skipped += "${params.name}: ya existe la tarifa «${marked.name}» con esa modalidad; no se modifica."
                mode == TariffQuickMode.TRUCK && truckTypeId == null ->
                    skipped += "Camión: no existe el tipo de vehículo «Camión». Créalo y vuelve a cargar."
                sameName != null -> skipped += "${params.name}: ya hay una tarifa «${sameName.name}». Asígnale la modalidad en «Tarifas» si corresponde."
                sameType != null -> skipped += "${params.name}: ya hay una tarifa para camiones («${sameType.name}»). Asígnale la modalidad en «Tarifas» si corresponde."
                else -> create += params
            }
        }
        val methods = METHODS.filter { (name, _) ->
            val exists = methodNames.any { same(it, name) }
            if (exists) skipped += "$name: el método ya existe; no se modifica."
            !exists
        }
        return SeedPlan(create, methods, skipped)
    }

    /** Mismo nombre sin distinguir mayúsculas, tildes ni espacios sobrantes («Debito» = «Débito»). */
    private fun same(a: String, b: String): Boolean = fold(a) == fold(b)

    private fun fold(s: String) =
        java.text.Normalizer.normalize(s.trim(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "").lowercase()
}
