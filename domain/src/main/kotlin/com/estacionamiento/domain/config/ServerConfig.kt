package com.estacionamiento.domain.config

import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.sync.MiniJson
import com.estacionamiento.domain.sync.SyncWireException
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffTier
import java.security.MessageDigest
import java.time.OffsetDateTime

/**
 * Configuración que administra el servidor (`public.tariff`, `public.tariff_version`
 * y `public.payment_method`), tal como la entrega PostgREST. Los tipos de vehículo,
 * convenios y tickets especiales no existen en el servidor: siguen siendo locales.
 */
data class ServerTariff(
    val remoteId: String,
    val name: String,
    val active: Boolean,
    /** Versión vigente en el servidor (la más alta); las anteriores no se descargan. */
    val version: Int,
    val params: TariffParams,
    val validFrom: Long,
    val validTo: Long?,
)

data class ServerPaymentMethod(
    val remoteId: String,
    val name: String,
    val kind: PaymentMethodKind,
    val active: Boolean,
    val sortOrder: Int,
)

/** Configuración completa y validada. [fingerprint] identifica su contenido exacto. */
data class ServerConfig(
    val tariffs: List<ServerTariff>,
    val paymentMethods: List<ServerPaymentMethod>,
    val fingerprint: String,
)

class ServerConfigException(message: String) : Exception(message)

/**
 * Lee y valida la configuración. Es todo o nada: una sola fila inválida rechaza la
 * descarga completa y el teléfono sigue con la última configuración válida.
 */
object ServerConfigParser {
    /** El servidor guarda pesos chilenos (`*_clp`); la app solo la aplica si opera en CLP. */
    const val SERVER_CURRENCY = "CLP"

    fun parse(tariffsJson: String, versionsJson: String, methodsJson: String): ServerConfig {
        val tariffRows = rows(tariffsJson, "tarifas")
        val versionRows = rows(versionsJson, "versiones de tarifa")
        val methodRows = rows(methodsJson, "métodos de pago")

        val tariffs = tariffRows.map { r ->
            Triple(uuid(r, "id", "tarifa"), text(r, "name", 80, "tarifa"), bool(r, "active", "tarifa"))
        }
        if (tariffs.map { it.first }.toSet().size != tariffs.size) fail("Hay tarifas repetidas en la respuesta.")

        val versionsByTariff = versionRows.groupBy { uuid(it, "tariff_id", "versión de tarifa") }
        versionsByTariff.keys.firstOrNull { k -> tariffs.none { it.first == k } }
            ?.let { fail("Una versión de tarifa apunta a una tarifa que no llegó.") }

        val parsedTariffs = tariffs.map { (id, name, active) ->
            val versions = versionsByTariff[id].orEmpty()
            if (versions.isEmpty()) fail("La tarifa «$name» llegó sin versiones.")
            // Se validan todas las versiones, no solo la que se aplica.
            val parsed = versions.map { tariff(id, name, active, it) }
            if (parsed.map { it.version }.toSet().size != parsed.size) fail("La tarifa «$name» tiene versiones repetidas.")
            parsed.maxBy { it.version }
        }

        val methods = methodRows.map { r ->
            ServerPaymentMethod(
                remoteId = uuid(r, "id", "método de pago"),
                name = text(r, "name", 40, "método de pago"),
                kind = enumValue<PaymentMethodKind>(r, "kind", "método de pago"),
                active = bool(r, "active", "método de pago"),
                sortOrder = int(r, "sort_order", Int.MIN_VALUE, Int.MAX_VALUE, "método de pago"),
            )
        }
        if (methods.map { it.remoteId }.toSet().size != methods.size) fail("Hay métodos de pago repetidos en la respuesta.")
        if (methods.map { it.name.lowercase() }.toSet().size != methods.size) fail("Hay dos métodos de pago con el mismo nombre.")

        // Una respuesta sin nada utilizable no reemplaza la configuración que funciona.
        if (parsedTariffs.none { it.active }) fail("El servidor no tiene tarifas activas: se mantiene la configuración actual.")
        if (methods.none { it.active }) fail("El servidor no tiene métodos de pago activos: se mantiene la configuración actual.")

        val sortedTariffs = parsedTariffs.sortedBy { it.remoteId }
        val sortedMethods = methods.sortedBy { it.remoteId }
        return ServerConfig(sortedTariffs, sortedMethods, fingerprint(sortedTariffs, sortedMethods))
    }

    private fun tariff(id: String, name: String, active: Boolean, v: Map<*, *>): ServerTariff {
        val what = "versión de «$name»"
        val version = int(v, "version", 1, Int.MAX_VALUE, what)
        val mode = enumValue<TariffMode>(v, "mode", what)
        val validFrom = instant(v, "valid_from", what) ?: fail("La $what no tiene inicio de vigencia.")
        val validTo = instant(v, "valid_to", what)
        if (validTo != null && validTo <= validFrom) fail("La $what termina antes de empezar.")
        val params = TariffParams(
            tariffId = 0, version = version, name = name, mode = mode,
            unitPrice = Money(long(v, "unit_price_clp", 0, what)),
            unitMinutes = int(v, "unit_minutes", 1, Int.MAX_VALUE, what),
            fractionMinutes = int(v, "fraction_minutes", 1, Int.MAX_VALUE, what),
            graceMinutes = int(v, "grace_minutes", 0, Int.MAX_VALUE, what),
            graceMode = enumValue<GraceMode>(v, "grace_mode", what),
            maxAmount = optLong(v, "max_amount_clp", what)?.let(::Money),
            maxWindowMinutes = optInt(v, "max_window_minutes", what),
            roundingStep = long(v, "rounding_step", 1, what),
            rounding = enumValue<AmountRounding>(v, "rounding", what),
            tiers = tiers(v, what),
        )
        // Mismas reglas que al crear una tarifa a mano: nada que el teléfono no aceptaría.
        params.validationError()?.let { fail("La $what no es válida: $it.") }
        return ServerTariff(id, name, active, version, params, validFrom, validTo)
    }

    /** SHA-256 de una forma canónica: el mismo contenido da siempre la misma huella. */
    fun fingerprint(tariffs: List<ServerTariff>, methods: List<ServerPaymentMethod>): String {
        val canonical = buildString {
            tariffs.forEach { t ->
                val p = t.params
                append("T|${t.remoteId}|${t.name}|${t.active}|${t.version}|${p.mode}|${p.unitPrice.minor}|${p.unitMinutes}|")
                append("${p.fractionMinutes}|${p.graceMinutes}|${p.graceMode}|${p.maxAmount?.minor}|${p.maxWindowMinutes}|")
                append("${p.roundingStep}|${p.rounding}|${t.validFrom}|${t.validTo}")
                // Sin tramos, la huella queda igual que antes de existir la columna.
                if (p.tiers.isNotEmpty()) append("|${TariffTier.format(p.tiers)}")
                append("\n")
            }
            methods.forEach { m -> append("M|${m.remoteId}|${m.name}|${m.kind}|${m.active}|${m.sortOrder}\n") }
        }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Tramos (`tiers`): lista de `{"up_to_minutes": 20, "price_clp": 500}`. Si la columna no
     * existe todavía en el servidor (o viene vacía), la tarifa no tiene tramos.
     */
    private fun tiers(v: Map<*, *>, what: String): List<TariffTier> {
        val raw = v["tiers"] ?: return emptyList()
        val list = raw as? List<*> ?: fail("«tiers» no es una lista en $what.")
        return list.map { item ->
            val t = item as? Map<*, *> ?: fail("Un tramo no es válido en $what.")
            TariffTier(
                upToMinutes = int(t, "up_to_minutes", 1, Int.MAX_VALUE, "un tramo de $what"),
                price = Money(long(t, "price_clp", 0, "un tramo de $what")),
            )
        }
    }

    // ───────────── Lectura estricta de filas ─────────────

    private fun rows(json: String, what: String): List<Map<*, *>> {
        val root = try {
            MiniJson(json).parseDocument()
        } catch (e: SyncWireException) {
            fail("La respuesta de $what no es JSON válido.")
        }
        if (root !is List<*>) fail("La respuesta de $what no es una lista.")
        return root.map { it as? Map<*, *> ?: fail("Una fila de $what no es un objeto.") }
    }

    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    private fun uuid(r: Map<*, *>, k: String, what: String): String =
        (r[k] as? String)?.takeIf { UUID.matches(it) }?.lowercase() ?: fail("Falta «$k» o no es válido en $what.")

    private fun text(r: Map<*, *>, k: String, max: Int, what: String): String =
        (r[k] as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= max } ?: fail("Falta «$k» o no es válido en $what.")

    private fun bool(r: Map<*, *>, k: String, what: String): Boolean = r[k] as? Boolean ?: fail("Falta «$k» en $what.")

    private fun long(r: Map<*, *>, k: String, min: Long, what: String): Long =
        (r[k] as? Long)?.takeIf { it >= min } ?: fail("Falta «$k» o no es válido en $what.")

    private fun int(r: Map<*, *>, k: String, min: Int, max: Int, what: String): Int =
        (r[k] as? Long)?.takeIf { it in min..max }?.toInt() ?: fail("Falta «$k» o no es válido en $what.")

    private fun optLong(r: Map<*, *>, k: String, what: String): Long? = when (val v = r[k]) {
        null -> null
        is Long -> v.takeIf { it >= 0 } ?: fail("«$k» no es válido en $what.")
        else -> fail("«$k» no es válido en $what.")
    }

    private fun optInt(r: Map<*, *>, k: String, what: String): Int? =
        optLong(r, k, what)?.let { if (it in 1..Int.MAX_VALUE) it.toInt() else fail("«$k» no es válido en $what.") }

    private fun instant(r: Map<*, *>, k: String, what: String): Long? = when (val v = r[k]) {
        null -> null
        is String -> runCatching { OffsetDateTime.parse(v).toInstant().toEpochMilli() }.getOrNull()
            ?: fail("«$k» no es una fecha válida en $what.")
        else -> fail("«$k» no es una fecha válida en $what.")
    }

    private inline fun <reified E : Enum<E>> enumValue(r: Map<*, *>, k: String, what: String): E =
        enumValues<E>().firstOrNull { it.name == r[k] } ?: fail("«$k» tiene un valor desconocido en $what.")

    private fun fail(msg: String): Nothing = throw ServerConfigException(msg)
}

/** Qué cambiaría en el teléfono al aplicar una configuración. */
data class ConfigPlan(
    val newTariffs: Int,
    val updatedTariffs: Int,
    val unchangedTariffs: Int,
    val newMethods: Int,
    val updatedMethods: Int,
) {
    val isEmpty: Boolean get() = newTariffs + updatedTariffs + newMethods + updatedMethods == 0
}

object ServerConfigRules {
    /**
     * Rechaza una configuración más vieja que la ya aplicada: si una tarifa llega con
     * una versión menor que la última que este teléfono recibió del servidor, la
     * respuesta es antigua (caché o réplica atrasada) y no se aplica nada.
     */
    fun staleError(config: ServerConfig, appliedVersions: Map<String, Int>): String? {
        val stale = config.tariffs.firstOrNull { t -> (appliedVersions[t.remoteId] ?: 0) > t.version } ?: return null
        return "La tarifa «${stale.name}» llegó con la versión ${stale.version}, más antigua que la " +
            "${appliedVersions[stale.remoteId]} ya aplicada. No se cambió nada."
    }

    fun currencyError(currencyCode: String): String? =
        if (currencyCode == ServerConfigParser.SERVER_CURRENCY) null
        else "El servidor guarda los importes en ${ServerConfigParser.SERVER_CURRENCY} y este teléfono opera en $currencyCode. No se cambió nada."
}
