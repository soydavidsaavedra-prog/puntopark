package com.estacionamiento.app.data.repository

import com.estacionamiento.app.data.db.TariffEntity
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Money
import com.estacionamiento.core.err
import com.estacionamiento.domain.tariff.InvalidStayTimesException
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffTier

fun TariffEntity.toParams() = TariffParams(
    tariffId = id,
    version = version,
    name = name,
    mode = mode,
    unitPrice = Money(unitPriceMinor),
    unitMinutes = unitMinutes,
    fractionMinutes = fractionMinutes,
    graceMinutes = graceMinutes,
    graceMode = graceMode,
    maxAmount = maxAmountMinor?.let(::Money),
    maxWindowMinutes = maxWindowMinutes,
    roundingStep = roundingStep,
    rounding = rounding,
    initialAmount = Money(initialAmountMinor),
    minAmount = minAmountMinor?.let(::Money),
    vehicleTypeId = vehicleTypeId,
    quickMode = quickMode,
    tiers = TariffTier.parse(tiers) ?: emptyList(),
)

/** Convierte excepciones inesperadas en errores de almacenamiento sin perder el detalle técnico. */
internal inline fun <T> storageCall(userMessage: String, block: () -> AppResult<T>): AppResult<T> = try {
    block()
} catch (e: InvalidStayTimesException) {
    AppError.Validation(e.message ?: userMessage).err()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    AppError.Storage(userMessage, e.toString()).err()
}

/** Estado de un ticket especial para [com.estacionamiento.domain.pricing.SpecialTicketRules]. */
fun com.estacionamiento.app.data.db.SpecialTicketEntity.issueState() = com.estacionamiento.domain.pricing.TicketIssueState(
    status = status,
    validity = com.estacionamiento.domain.pricing.Validity(validFrom, validTo),
    maxUses = maxUses,
    usesCount = usesCount,
)
