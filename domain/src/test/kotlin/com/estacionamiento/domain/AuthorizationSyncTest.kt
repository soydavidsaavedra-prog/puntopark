package com.estacionamiento.domain

import com.estacionamiento.domain.sync.AuthorizationKind
import com.estacionamiento.domain.sync.AuthorizationLookup
import com.estacionamiento.domain.sync.AuthorizationRequestWire
import com.estacionamiento.domain.sync.AuthorizationSendResult
import com.estacionamiento.domain.sync.AuthorizationState
import com.estacionamiento.domain.sync.AuthorizationState.APPLIED
import com.estacionamiento.domain.sync.AuthorizationState.AUTHORIZED
import com.estacionamiento.domain.sync.AuthorizationState.EXPIRED
import com.estacionamiento.domain.sync.AuthorizationState.FAILED
import com.estacionamiento.domain.sync.AuthorizationState.PENDING_SEND
import com.estacionamiento.domain.sync.AuthorizationState.REJECTED
import com.estacionamiento.domain.sync.AuthorizationState.SENT
import com.estacionamiento.domain.sync.AuthorizationStore
import com.estacionamiento.domain.sync.AuthorizationSync
import com.estacionamiento.domain.sync.AuthorizationTransitions
import com.estacionamiento.domain.sync.AuthorizationValidity
import com.estacionamiento.domain.sync.AuthorizationWire
import com.estacionamiento.domain.sync.ServerAuthorization
import com.estacionamiento.domain.sync.SyncTransport
import com.estacionamiento.domain.sync.SyncTransportFailure
import com.estacionamiento.domain.sync.SyncWireException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

class AuthorizationSyncTest {

    private fun <T> run(block: suspend () -> T): T {
        var out: Result<T>? = null
        block.startCoroutine(Continuation(EmptyCoroutineContext) { out = it })
        return out!!.getOrThrow()
    }

    @Test
    fun transitionsOnlyMoveForward() {
        val t = AuthorizationTransitions
        assertEquals(SENT, t.afterSend(PENDING_SEND, AuthorizationSendResult.Stored("PENDING_AUTHORIZATION")))
        assertEquals(PENDING_SEND, t.afterSend(PENDING_SEND, AuthorizationSendResult.Deferred("estancia_aun_no_recibida")))
        // Reenvío idempotente de una que el servidor ya decidió.
        assertEquals(AUTHORIZED, t.afterSend(PENDING_SEND, AuthorizationSendResult.Stored("AUTHORIZED")))
        assertEquals(AUTHORIZED, t.afterServer(SENT, "AUTHORIZED"))
        assertEquals(REJECTED, t.afterServer(SENT, "REJECTED"))
        assertEquals(EXPIRED, t.afterServer(SENT, "EXPIRED"))
        assertEquals("una autorizada sin usar vence a las 24 h de autorizarla", EXPIRED, t.afterServer(AUTHORIZED, "EXPIRED"))
        assertEquals("usada por otra operación: no se aplica aquí", FAILED, t.afterServer(AUTHORIZED, "APPLIED"))
        for (final in listOf(APPLIED, REJECTED, EXPIRED, FAILED)) {
            for (s in listOf("AUTHORIZED", "REJECTED", "PENDING_AUTHORIZATION", "APPLIED", "EXPIRED")) {
                assertEquals("$final no cambia con $s", final, t.afterServer(final, s))
            }
        }
        assertEquals("una por enviar no cambia con una consulta", PENDING_SEND, t.afterServer(PENDING_SEND, "AUTHORIZED"))
        assertEquals("estado desconocido: no cambia", SENT, t.afterServer(SENT, "OTRO"))
    }

    @Test
    fun wireIsReadStrictly() {
        assertEquals(AuthorizationSendResult.Stored("PENDING_AUTHORIZATION"), AuthorizationWire.decodeSend("""{"id":"a","status":"PENDING_AUTHORIZATION"}"""))
        assertEquals(AuthorizationSendResult.Deferred("cobro_aun_no_recibido"), AuthorizationWire.decodeSend("""{"id":"a","status":"DEFERRED","note":"cobro_aun_no_recibido"}"""))
        val list = AuthorizationWire.decodeStatuses(
            """[{"id":"a","status":"AUTHORIZED","decision_note":"ok","payload":{"plateAfter":"AB1"},"applied_operation_id":null}]"""
        )
        assertEquals(ServerAuthorization("a", "AUTHORIZED", "ok", null), list["a"])
        assertThrows(SyncWireException::class.java) { AuthorizationWire.decodeSend("""[]""") }
        assertThrows(SyncWireException::class.java) { AuthorizationWire.decodeStatuses("""[{"status":"AUTHORIZED"}]""") }
        assertEquals("""{"plateBefore":"AB1","plateAfter":"AB2","plateAfterRaw":"ab 2"}""", AuthorizationWire.plateCorrectionPayload("AB1", "AB2", "ab 2"))
    }

    @Test
    fun theViewReportsTheDeadlineAndTheServerClock() {
        val list = AuthorizationWire.decodeStatuses(
            """[{"id":"a","status":"AUTHORIZED","decision_note":null,"applied_operation_id":null,
               "expires_at":"2026-10-30T22:00:15.123456+00:00","server_now":"2026-10-29T22:00:15.123+00:00"},
              {"id":"b","status":"REJECTED","expires_at":null,"server_now":"2026-10-29T19:00:15-03:00"}]""",
        )
        assertEquals(1793397615123L, list["a"]!!.expiresAt)
        assertEquals(1793311215123L, list["a"]!!.serverNow)
        assertNull(list["b"]!!.expiresAt)
        assertEquals("con otra zona horaria es el mismo instante", 1793311215000L, list["b"]!!.serverNow)
        assertThrows(SyncWireException::class.java) {
            AuthorizationWire.decodeStatuses("""[{"id":"a","status":"AUTHORIZED","expires_at":"mañana"}]""")
        }
    }

    @Test
    fun theDeadlineUsesTheServerClockNotThePhoneClock() {
        val day = 24 * 60 * 60 * 1000L
        val server = 1_800_000_000_000L
        val expires = server + day
        // Mismo reloj: el plazo es el del servidor.
        assertEquals(expires, AuthorizationValidity.localDeadline(expires, server, server))
        // Teléfono 2 horas atrasado: el plazo se adelanta en su reloj, no le da 2 horas extra.
        val behind = server - 2 * 3_600_000L
        val d1 = AuthorizationValidity.localDeadline(expires, server, behind)!!
        assertEquals(behind + day, d1)
        assertTrue(AuthorizationValidity.isExpired(d1, behind + day))
        assertFalse(AuthorizationValidity.isExpired(d1, behind + day - 1))
        // Teléfono 3 horas adelantado: tampoco pierde el plazo.
        val ahead = server + 3 * 3_600_000L
        val d2 = AuthorizationValidity.localDeadline(expires, server, ahead)!!
        assertFalse(AuthorizationValidity.isExpired(d2, ahead + day - 1))
        assertTrue("a las 24 h exactas ya venció", AuthorizationValidity.isExpired(d2, ahead + day))
        // Sin la hora del servidor se usa su plazo tal cual; sin plazo, el teléfono no decide.
        assertEquals(expires, AuthorizationValidity.localDeadline(expires, null, behind))
        assertNull(AuthorizationValidity.localDeadline(null, server, behind))
        assertFalse(AuthorizationValidity.isExpired(null, Long.MAX_VALUE))
    }

    private class FakeStore : AuthorizationStore {
        val state = linkedMapOf<String, Pair<String, AuthorizationState>>()
        var applyCalls = 0
        fun add(id: String, who: String, s: AuthorizationState = PENDING_SEND) { state[id] = who to s }

        override suspend fun toSend(requesterRef: String) = state.filter { it.value.first == requesterRef && it.value.second == PENDING_SEND }
            .keys.map { AuthorizationRequestWire(it, AuthorizationKind.STAY_VOID, "s-$it", null, "PRUEBA", "{}", "dev", requesterRef) }

        override suspend fun awaitingDecision(requesterRef: String) =
            state.filter { it.value.first == requesterRef && it.value.second in setOf(SENT, AUTHORIZED) }.keys.toList()

        override suspend fun recordSend(id: String, result: AuthorizationSendResult) {
            state[id] = state[id]!!.first to AuthorizationTransitions.afterSend(state[id]!!.second, result)
        }

        override suspend fun recordSendFailure(id: String, error: String, permanent: Boolean) {
            if (permanent) state[id] = state[id]!!.first to FAILED
        }

        override suspend fun recordServer(status: ServerAuthorization) {
            state[status.id] = state[status.id]!!.first to AuthorizationTransitions.afterServer(state[status.id]!!.second, status.status)
        }

        override suspend fun applyAuthorized(): Int {
            applyCalls++
            val ready = state.filter { it.value.second == AUTHORIZED }.keys
            ready.forEach { state[it] = state[it]!!.first to APPLIED }
            return ready.size
        }
    }

    private class FakeServer(
        val user: String?,
        val decisions: MutableMap<String, String> = mutableMapOf(),
        val failSend: SyncTransportFailure? = null,
    ) : SyncTransport {
        val sent = mutableListOf<String>()
        override suspend fun hasSession() = user != null
        override suspend fun sessionUserId() = user
        override suspend fun registerDevice(deviceId: String) = Unit
        override suspend fun ingest(deviceId: String, batchJson: String) = "[]"
        override suspend fun requestAuthorization(request: AuthorizationRequestWire): AuthorizationSendResult {
            failSend?.let { throw it }
            require(request.requesterRef == user) { "una solicitud nunca viaja con la sesión de otra persona" }
            sent += request.id
            decisions.putIfAbsent(request.id, "PENDING_AUTHORIZATION")
            return AuthorizationSendResult.Stored("PENDING_AUTHORIZATION")
        }
        override suspend fun authorizationStatuses(ids: List<String>) =
            AuthorizationLookup.Found(ids.filter { it in decisions }.associateWith { ServerAuthorization(it, decisions.getValue(it), null, null) })
    }

    @Test
    fun eachRequestTravelsWithItsOwnSessionAndOnlyAuthorizedOnesApply() = run {
        val store = FakeStore().apply { add("r1", "ana"); add("r2", "beto"); add("r3", "ana") }
        val ana = FakeServer("ana")
        val beto = FakeServer("beto")
        val first = AuthorizationSync(store).run(listOf(ana, beto))
        assertEquals(listOf("r1", "r3"), ana.sent)
        assertEquals(listOf("r2"), beto.sent)
        assertEquals(3, first.sent)
        assertEquals(0, first.applied)
        assertEquals(SENT, store.state["r1"]!!.second)

        ana.decisions["r1"] = "AUTHORIZED"
        ana.decisions["r3"] = "REJECTED"
        val second = AuthorizationSync(store).run(listOf(ana, beto))
        assertEquals(1, second.applied)
        assertEquals(APPLIED, store.state["r1"]!!.second)
        assertEquals(REJECTED, store.state["r3"]!!.second)
        assertEquals(SENT, store.state["r2"]!!.second)
        assertEquals("nada se reenvía", listOf("r1", "r3"), ana.sent)
    }

    @Test
    fun withoutSessionNothingIsSentButAuthorizedOnesStillApply() = run {
        val store = FakeStore().apply { add("r1", "ana"); add("r2", "ana", AUTHORIZED) }
        val report = AuthorizationSync(store).run(listOf(FakeServer(null)))
        assertEquals(0, report.sent)
        assertEquals(PENDING_SEND, store.state["r1"]!!.second)
        assertEquals(1, report.applied)
    }

    @Test
    fun transientFailureKeepsThemPendingAndPermanentFailsOnlyThatOne() = run {
        val store = FakeStore().apply { add("r1", "ana"); add("r2", "ana") }
        val down = FakeServer("ana", failSend = SyncTransportFailure("Sin conexión", permanent = false))
        val r = AuthorizationSync(store).run(listOf(down))
        assertEquals("Sin conexión", r.error)
        assertEquals(PENDING_SEND, store.state["r1"]!!.second)
        assertEquals(PENDING_SEND, store.state["r2"]!!.second)
        val refused = FakeServer("ana", failSend = SyncTransportFailure("El servidor respondió 400", permanent = true))
        AuthorizationSync(store).run(listOf(refused))
        assertEquals(FAILED, store.state["r1"]!!.second)
        assertEquals(FAILED, store.state["r2"]!!.second)
    }

    @Test
    fun aServerWithoutDecisionsLeavesEverythingAsItWas() = run {
        val store = FakeStore().apply { add("r1", "ana", SENT) }
        val old = object : SyncTransport {
            override suspend fun hasSession() = true
            override suspend fun sessionUserId() = "ana"
            override suspend fun registerDevice(deviceId: String) = Unit
            override suspend fun ingest(deviceId: String, batchJson: String) = "[]"
        }
        val r = AuthorizationSync(store).run(listOf(old))
        assertEquals(SENT, store.state["r1"]!!.second)
        assertEquals("Este envío no consulta autorizaciones", r.error)
    }
}
