package com.estacionamiento.domain.sync

/**
 * Contenido de cada operación de la cola. Lleva el estado completo relevante
 * (no un diff) y siempre referencia la estancia por su UUID, para que el
 * servidor pueda relacionar entrada, cobro, salida y correcciones.
 * Importes en pesos enteros. Cambiar un formato exige subir [SCHEMA_VERSION].
 */
object OperationPayloads {
    const val SCHEMA_VERSION = 1

    fun stayEntry(
        stayUuid: String, publicCode: String, plate: String, plateRaw: String, entryAt: Long,
        tariffVersion: Int, tariffSnapshot: String, duplicateReason: String?,
        /** Atajo de tarifa usado (TRUCK, EXCLUSIVE); ausente en un ingreso normal, igual que en v1. */
        entryMode: String? = null,
        agreementName: String? = null,
    ) = jsonObject {
        put("stayUuid", stayUuid); put("publicCode", publicCode); put("plate", plate); put("plateRaw", plateRaw)
        put("entryAt", entryAt); put("tariffVersion", tariffVersion); put("tariffSnapshot", tariffSnapshot)
        put("duplicateReason", duplicateReason)
        // Claves opcionales: el servidor v1 guarda las claves desconocidas en operation.payload sin rechazarlas.
        entryMode?.let { put("entryMode", it) }
        agreementName?.let { put("agreementName", it) }
    }

    fun stayClosed(
        stayUuid: String, exitAt: Long, totalClp: Long, paidClp: Long, balanceClp: Long,
        chargeBreakdown: String, paymentUuid: String?,
        /** Solicitud EXIT_WITH_BALANCE autorizada que permite este saldo (P21); null si no hace falta. */
        authorizationRequestId: String? = null,
    ) = jsonObject {
        put("stayUuid", stayUuid); put("exitAt", exitAt); put("totalClp", totalClp); put("paidClp", paidClp)
        put("balanceClp", balanceClp); put("chargeBreakdown", chargeBreakdown); put("paymentUuid", paymentUuid)
        if (authorizationRequestId != null) put("authorizationRequestId", authorizationRequestId)
    }

    fun payment(
        paymentUuid: String, stayUuid: String, amountClp: Long, methodName: String, methodKind: String,
        verification: String, reference: String?, paidAt: Long, idempotencyKey: String,
    ) = jsonObject {
        put("paymentUuid", paymentUuid); put("stayUuid", stayUuid); put("amountClp", amountClp)
        put("methodName", methodName); put("methodKind", methodKind); put("verification", verification)
        put("reference", reference); put("paidAt", paidAt); put("idempotencyKey", idempotencyKey)
    }

    /** [authorizationRequestId]: la solicitud autorizada que se usa (P21); sin ella el payload no cambia. */
    fun stayVoided(stayUuid: String, voidedAt: Long, reason: String, authorizationRequestId: String? = null) = jsonObject {
        put("stayUuid", stayUuid); put("voidedAt", voidedAt); put("reason", reason)
        authorizationRequestId?.let { put("authorizationRequestId", it) }
    }

    fun plateCorrected(stayUuid: String, before: String, after: String, afterRaw: String, reason: String, authorizationRequestId: String? = null) = jsonObject {
        put("stayUuid", stayUuid); put("plateBefore", before); put("plateAfter", after); put("plateAfterRaw", afterRaw); put("reason", reason)
        authorizationRequestId?.let { put("authorizationRequestId", it) }
    }

    // Fase 7. Solo claves nuevas: el formato de las anteriores no cambia (SCHEMA_VERSION sigue en 1).

    fun paymentVoided(paymentUuid: String, stayUuid: String, amountClp: Long, voidedAt: Long, reason: String, authorizationRequestId: String? = null) = jsonObject {
        put("paymentUuid", paymentUuid); put("stayUuid", stayUuid); put("amountClp", amountClp)
        put("voidedAt", voidedAt); put("reason", reason)
        authorizationRequestId?.let { put("authorizationRequestId", it) }
    }

    fun shiftOpened(shiftUuid: String, openedAt: Long, openingFloatClp: Long) = jsonObject {
        put("shiftUuid", shiftUuid); put("openedAt", openedAt); put("openingFloatClp", openingFloatClp)
    }

    /**
     * Las claves de tarjeta van solo con arqueo de tarjeta. El servidor las guarda tal cual en
     * operation.payload (las claves desconocidas se toleran) y el panel las lee desde ahí.
     */
    fun shiftClosed(
        shiftUuid: String, closedAt: Long, expectedCashClp: Long, declaredCashClp: Long, differenceClp: Long, note: String?,
        card: CardCount? = null,
    ) = jsonObject {
        put("shiftUuid", shiftUuid); put("closedAt", closedAt); put("expectedCashClp", expectedCashClp)
        put("declaredCashClp", declaredCashClp); put("differenceClp", differenceClp); put("note", note)
        if (card != null) {
            put("cardExpectedClp", card.expectedClp); put("cardDeclaredClp", card.declaredClp)
            put("cardDifferenceClp", card.declaredClp - card.expectedClp)
        }
    }

    fun cashMovement(movementUuid: String, shiftUuid: String, type: String, amountClp: Long, reason: String, at: Long) = jsonObject {
        put("movementUuid", movementUuid); put("shiftUuid", shiftUuid); put("type", type); put("amountClp", amountClp)
        put("reason", reason); put("at", at)
    }

    fun specialTicketIssued(
        issueUuid: String, code: String, name: String, mode: String, value: Long, maxDurationMinutes: Int?,
        maxUses: Int?, validFrom: Long, validTo: Long?, issuedAt: Long,
    ) = jsonObject {
        put("issueUuid", issueUuid); put("code", code); put("name", name); put("mode", mode); put("value", value)
        put("maxDurationMinutes", maxDurationMinutes?.toLong()); put("maxUses", maxUses?.toLong())
        put("validFrom", validFrom); put("validTo", validTo); put("issuedAt", issuedAt)
    }

    fun specialTicketVoided(issueUuid: String, voidedAt: Long, reason: String) = jsonObject {
        put("issueUuid", issueUuid); put("voidedAt", voidedAt); put("reason", reason)
    }

    /** v3: un ticket especial aplicado a una estancia. [useUuid] es también el entityUuid. */
    fun specialTicketUsed(useUuid: String, issueUuid: String, stayUuid: String, usedAt: Long) = jsonObject {
        put("useUuid", useUuid); put("issueUuid", issueUuid); put("stayUuid", stayUuid); put("usedAt", usedAt)
    }
}

/** Arqueo de tarjeta del cierre: lo que registró el sistema y el total de la máquina (débito más crédito). */
data class CardCount(val expectedClp: Long, val declaredClp: Long)
