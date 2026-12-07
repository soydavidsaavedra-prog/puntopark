package com.estacionamiento.domain.tariff

import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Serialización determinista y versionada de [TariffParams] para guardarla en
 * la estancia. Formato: `v=1;clave=valor;...` con valores codificados en URL.
 * Sin dependencias externas para que el dominio siga siendo JVM puro.
 */
object TariffSnapshotCodec {
    private const val VERSION = "1"

    fun encode(p: TariffParams): String = linkedMapOf(
        "v" to VERSION,
        "id" to p.tariffId.toString(),
        "ver" to p.version.toString(),
        "name" to p.name,
        "mode" to p.mode.name,
        "price" to p.unitPrice.minor.toString(),
        "unit" to p.unitMinutes.toString(),
        "frac" to p.fractionMinutes.toString(),
        "grace" to p.graceMinutes.toString(),
        "graceMode" to p.graceMode.name,
        "max" to (p.maxAmount?.minor?.toString() ?: ""),
        "maxWin" to (p.maxWindowMinutes?.toString() ?: ""),
        "roundStep" to p.roundingStep.toString(),
        "round" to p.rounding.name,
        // Claves añadidas en la fase 7; las instantáneas anteriores no las tienen.
        "init" to p.initialAmount.minor.toString(),
        "min" to (p.minAmount?.minor?.toString() ?: ""),
        "vt" to (p.vehicleTypeId?.toString() ?: ""),
        "vtName" to (p.vehicleTypeName ?: ""),
    ).apply {
        // Modalidad rápida: solo si la tarifa la tiene, así las instantáneas sin ella no cambian.
        p.quickMode?.let { put("qm", it.name) }
        // Tramos: solo si la tarifa los tiene («20=500, 40=800»), por la misma razón.
        if (p.tiers.isNotEmpty()) put("tr", TariffTier.format(p.tiers))
    }.entries.joinToString(";") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }

    fun decode(text: String): TariffParams {
        val map = text.split(';').associate { part ->
            val idx = part.indexOf('=')
            require(idx > 0) { "Instantánea de tarifa mal formada" }
            part.substring(0, idx) to URLDecoder.decode(part.substring(idx + 1), "UTF-8")
        }
        require(map["v"] == VERSION) { "Versión de instantánea no soportada: ${map["v"]}" }
        fun req(k: String) = map[k] ?: throw IllegalArgumentException("Falta '$k' en la instantánea")
        return TariffParams(
            tariffId = req("id").toLong(),
            version = req("ver").toInt(),
            name = req("name"),
            mode = TariffMode.valueOf(req("mode")),
            unitPrice = Money(req("price").toLong()),
            unitMinutes = req("unit").toInt(),
            fractionMinutes = req("frac").toInt(),
            graceMinutes = req("grace").toInt(),
            graceMode = GraceMode.valueOf(req("graceMode")),
            maxAmount = req("max").takeIf { it.isNotEmpty() }?.let { Money(it.toLong()) },
            maxWindowMinutes = req("maxWin").takeIf { it.isNotEmpty() }?.toInt(),
            roundingStep = req("roundStep").toLong(),
            rounding = AmountRounding.valueOf(req("round")),
            initialAmount = map["init"]?.takeIf { it.isNotEmpty() }?.let { Money(it.toLong()) } ?: Money.ZERO,
            minAmount = map["min"]?.takeIf { it.isNotEmpty() }?.let { Money(it.toLong()) },
            vehicleTypeId = map["vt"]?.takeIf { it.isNotEmpty() }?.toLong(),
            vehicleTypeName = map["vtName"]?.takeIf { it.isNotEmpty() },
            quickMode = map["qm"]?.takeIf { it.isNotEmpty() }?.let { TariffQuickMode.valueOf(it) },
            tiers = map["tr"]?.let { TariffTier.parse(it) ?: throw IllegalArgumentException("Tramos mal formados en la instantánea") }
                ?: emptyList(),
        )
    }
}
