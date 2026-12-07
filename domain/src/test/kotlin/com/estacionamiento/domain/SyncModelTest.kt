package com.estacionamiento.domain

import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.ChargeStatus
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.PaymentVerification
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.sync.ChargeStatusRules
import com.estacionamiento.domain.sync.InvalidSyncTransitionException
import com.estacionamiento.domain.sync.OperationPayloads
import com.estacionamiento.domain.sync.OutboxProgress
import com.estacionamiento.domain.sync.PaymentVerificationRules
import com.estacionamiento.domain.sync.RecordSyncStatus
import com.estacionamiento.domain.sync.ServerResponse
import com.estacionamiento.domain.sync.SyncTransitions
import com.estacionamiento.domain.sync.SyncWire
import com.estacionamiento.domain.sync.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SyncModelTest {
    private val op = "3f1c2b8e-0d4a-4c1e-9b7f-2a6d5e8c9f01"

    @Test
    fun uuidsAreValidV4AndDistinct() {
        val ids = (1..1000).map { Uuids.random() }
        assertTrue(ids.all(Uuids::isValid))
        assertEquals(ids.size, ids.toSet().size)
        assertFalse(Uuids.isValid(""))
        assertFalse(Uuids.isValid("3F1C2B8E-0D4A-4C1E-9B7F-2A6D5E8C9F01"))
    }

    @Test
    fun failedAttemptsKeepOperationPendingAndCountAttempts() {
        var p = OutboxProgress.NEW
        p = SyncTransitions.start(p, 10)
        p = SyncTransitions.fail(p, "Sin conexión")
        p = SyncTransitions.start(p, 20)
        p = SyncTransitions.fail(p, "Tiempo agotado")
        assertEquals(SyncState.PENDING, p.state)
        assertEquals(2, p.attempts)
        assertEquals(20L, p.lastAttemptAt)
        assertEquals("Tiempo agotado", p.lastError)
        assertNull(p.acknowledgedAt)
    }

    @Test
    fun onlyServerAcknowledgementForTheSameOperationSyncs() {
        val sending = SyncTransitions.start(OutboxProgress.NEW, 10)
        // Sin respuesta no hay forma de pasar a SYNCED: no existe esa transición.
        expectInvalid { SyncTransitions.applyResponse(OutboxProgress.NEW, op, ServerResponse.Accepted(op, "s1"), 11) }
        // La respuesta de otra operación no cuenta.
        expectInvalid { SyncTransitions.applyResponse(sending, op, ServerResponse.Accepted(Uuids.random(), "s1"), 11) }

        val synced = SyncTransitions.applyResponse(sending, op, ServerResponse.Accepted(op, "s1"), 11)
        assertEquals(SyncState.SYNCED, synced.state)
        assertEquals(11L, synced.acknowledgedAt)
        val duplicate = SyncTransitions.applyResponse(sending, op, ServerResponse.Duplicate(op, null), 12)
        assertEquals(SyncState.SYNCED, duplicate.state)
        // Final: no se reenvía.
        expectInvalid { SyncTransitions.start(synced, 13) }
    }

    @Test
    fun rejectionAndConflictAreFinalAndVisible() {
        val sending = SyncTransitions.start(OutboxProgress.NEW, 10)
        assertEquals(SyncState.REJECTED, SyncTransitions.applyResponse(sending, op, ServerResponse.Rejected(op, "x"), 11).state)
        val conflict = SyncTransitions.applyResponse(sending, op, ServerResponse.Conflict(op, "cobro doble"), 11)
        assertEquals(SyncState.CONFLICT, conflict.state)
        assertEquals("cobro doble", conflict.serverNote)
        expectInvalid { SyncTransitions.start(conflict, 12) }
    }

    @Test
    fun unauthorizedShiftCloseFromServerIsAFinalConflict() {
        // Respuesta de la propuesta P15 cuando una cuenta sin rol de supervisión cierra caja.
        val json = """[{"operationId":"$op","status":"CONFLICT","note":"cierre_de_caja_sin_permiso"}]"""
        val response = SyncWire.decodeResults(json).map(SyncWire::toServerResponse).single()
        assertEquals(ServerResponse.Conflict(op, "cierre_de_caja_sin_permiso"), response)
        val sending = SyncTransitions.start(OutboxProgress.NEW, 10)
        val after = SyncTransitions.applyResponse(sending, op, response, 11)
        assertEquals(SyncState.CONFLICT, after.state)
        assertEquals("cierre_de_caja_sin_permiso", after.serverNote)
        assertEquals(RecordSyncStatus.NEEDS_ATTENTION, RecordSyncStatus.of(listOf(after.state)))
        // No queda como enviado ni se reintenta.
        expectInvalid { SyncTransitions.start(after, 12) }
    }

    @Test
    fun interruptedSendGoesBackToPendingWithoutLosingAttempts() {
        val sending = SyncTransitions.start(OutboxProgress.NEW, 10)
        val recovered = SyncTransitions.recoverInterrupted(sending)
        assertEquals(SyncState.PENDING, recovered.state)
        assertEquals(1, recovered.attempts)
        assertEquals(SyncTransitions.INTERRUPTED_MESSAGE, recovered.lastError)
        assertEquals(OutboxProgress.NEW, SyncTransitions.recoverInterrupted(OutboxProgress.NEW))
    }

    @Test
    fun recordSyncStatusSummarisesOperations() {
        assertEquals(RecordSyncStatus.LOCAL_ONLY, RecordSyncStatus.of(emptyList()))
        assertEquals(RecordSyncStatus.PENDING, RecordSyncStatus.of(listOf(SyncState.SYNCED, SyncState.PENDING)))
        assertEquals(RecordSyncStatus.PENDING, RecordSyncStatus.of(listOf(SyncState.SENDING)))
        assertEquals(RecordSyncStatus.SYNCED, RecordSyncStatus.of(listOf(SyncState.SYNCED, SyncState.SYNCED)))
        assertEquals(RecordSyncStatus.NEEDS_ATTENTION, RecordSyncStatus.of(listOf(SyncState.SYNCED, SyncState.CONFLICT)))
    }

    @Test
    fun phoneNeverClaimsAVerifiedPayment() {
        assertEquals(PaymentVerification.CASH_RECEIVED, PaymentVerificationRules.initialFor(PaymentMethodKind.CASH))
        assertEquals(PaymentVerification.DECLARED_UNVERIFIED, PaymentVerificationRules.initialFor(PaymentMethodKind.ELECTRONIC))
        assertEquals(PaymentVerification.UNCLASSIFIED, PaymentVerificationRules.initialFor(PaymentMethodKind.UNSPECIFIED))
        assertTrue(PaymentMethodKind.entries.none { PaymentVerificationRules.initialFor(it) == PaymentVerification.VERIFIED })

        assertTrue(PaymentVerificationRules.canChange(PaymentVerification.DECLARED_UNVERIFIED, PaymentVerification.VERIFIED))
        assertTrue(PaymentVerificationRules.canChange(PaymentVerification.DECLARED_UNVERIFIED, PaymentVerification.DISCREPANT))
        assertFalse(PaymentVerificationRules.canChange(PaymentVerification.CASH_RECEIVED, PaymentVerification.VERIFIED))
        assertFalse(PaymentVerificationRules.canChange(PaymentVerification.UNCLASSIFIED, PaymentVerification.VERIFIED))
        assertFalse(PaymentVerificationRules.canChange(PaymentVerification.VERIFIED, PaymentVerification.DISCREPANT))
    }

    @Test
    fun chargeStatusIsDerivedFromAmounts() {
        assertEquals(ChargeStatus.NOT_CALCULATED, ChargeStatusRules.of(StayStatus.ACTIVE, null, 0))
        assertEquals(ChargeStatus.VOIDED, ChargeStatusRules.of(StayStatus.VOIDED, null, 0))
        assertEquals(ChargeStatus.NO_CHARGE, ChargeStatusRules.of(StayStatus.CLOSED, 0, 0))
        assertEquals(ChargeStatus.PAID, ChargeStatusRules.of(StayStatus.CLOSED, 1500, 1500))
        assertEquals(ChargeStatus.PARTIALLY_PAID, ChargeStatusRules.of(StayStatus.CLOSED, 1500, 1000))
    }

    @Test
    fun jsonIsDeterministicAndEscaped() {
        val json = jsonObject {
            put("a", "x\"y\\z\n"); put("n", 5L); put("i", 3); put("nulo", null as String?); put("b", true)
            put("ctl", "\u0001")
        }
        assertEquals("{\"a\":\"x\\\"y\\\\z\\n\",\"n\":5,\"i\":3,\"nulo\":null,\"b\":true,\"ctl\":\"\\u0001\"}", json)
    }

    @Test
    fun paymentPayloadReferencesItsStay() {
        val stay = Uuids.random()
        val payment = Uuids.random()
        val json = OperationPayloads.payment(payment, stay, 1500, "Efectivo", "CASH", "CASH_RECEIVED", null, 1L, "k1")
        assertTrue(json.contains("\"stayUuid\":\"$stay\""))
        assertTrue(json.contains("\"paymentUuid\":\"$payment\""))
        assertTrue(json.contains("\"amountClp\":1500"))
    }

    private fun expectInvalid(block: () -> Unit) {
        try {
            block(); fail("Se permitió una transición inválida")
        } catch (expected: InvalidSyncTransitionException) {
        }
    }
}
