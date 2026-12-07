package com.estacionamiento.domain

import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.sync.MiniJson
import com.estacionamiento.domain.sync.MultiAuthorSync
import com.estacionamiento.domain.sync.OutboxProgress
import com.estacionamiento.domain.sync.OutboxStore
import com.estacionamiento.domain.sync.ServerResponse
import com.estacionamiento.domain.sync.SyncEngine
import com.estacionamiento.domain.sync.SyncReport
import com.estacionamiento.domain.sync.SyncTransitions
import com.estacionamiento.domain.sync.SyncTransportFailure
import com.estacionamiento.domain.sync.SyncTransport
import com.estacionamiento.domain.sync.WireOperation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

class SyncEngineTest {

    /** Cola en memoria que usa las mismas transiciones que Room. */
    private class FakeStore(n: Int, actorOf: (Int) -> String? = { null }) : OutboxStore {
        val ops = (1..n).map { i ->
            WireOperation(
                "op-$i", i.toLong(), "STAY_ENTRY_REGISTERED", "STAY", "s-$i", "s-$i", null, "dev-1",
                actorOf(i), null, "NOT_REQUIRED", 1, """{"stayUuid":"s-$i"}""", 1000L + i,
            )
        }
        val progress = ops.associate { it.operationId to OutboxProgress.NEW }.toMutableMap()
        var registered = false
        var now = 0L

        override suspend fun deviceId() = "dev-1"
        override suspend fun isDeviceRegistered() = registered
        override suspend fun markDeviceRegistered() { registered = true }
        override suspend fun nextPending(limit: Int) = ops.filter { progress[it.operationId]!!.state == SyncState.PENDING }.take(limit)
        override suspend fun beginAttempt(operationId: String) = change(operationId) { SyncTransitions.start(it, ++now) }
        override suspend fun recordFailure(operationId: String, error: String) = change(operationId) { SyncTransitions.fail(it, error) }
        override suspend fun recoverInterrupted() {
            progress.replaceAll { _, p -> if (p.state == SyncState.SENDING) SyncTransitions.recoverInterrupted(p) else p }
        }
        override suspend fun applyResponse(operationId: String, response: ServerResponse): SyncState {
            change(operationId) { SyncTransitions.applyResponse(it, operationId, response, ++now) }
            return state(operationId)
        }

        fun state(id: String) = progress[id]!!.state
        private fun change(id: String, f: (OutboxProgress) -> OutboxProgress) { progress[id] = f(progress[id]!!) }
    }

    /** Servidor simulado: guarda lo recibido y responde según [answer]. */
    private class FakeServer(private val userId: String? = null) : SyncTransport {
        var session = true
        override suspend fun sessionUserId() = userId
        var registerFails: Exception? = null
        val received = mutableListOf<List<Map<*, *>>>()
        val registrations = mutableListOf<String>()
        var answer: (List<Map<*, *>>) -> String = { batch -> respond(batch) { "ACCEPTED" } }

        override suspend fun hasSession() = session
        override suspend fun registerDevice(deviceId: String) {
            registerFails?.let { throw it }
            registrations += deviceId
        }
        override suspend fun ingest(deviceId: String, batchJson: String): String {
            @Suppress("UNCHECKED_CAST")
            val batch = MiniJson(batchJson).parseDocument() as List<Map<*, *>>
            received += batch
            return answer(batch)
        }

        companion object {
            fun respond(batch: List<Map<*, *>>, status: (String) -> String?): String =
                batch.mapNotNull { op ->
                    val id = op["operationId"] as String
                    status(id)?.let { """{"operationId":"$id","status":"$it","note":null}""" }
                }.joinToString(",", "[", "]")
        }
    }

    private fun <T> run(block: suspend () -> T): T {
        var out: Result<T>? = null
        block.startCoroutine(Continuation(EmptyCoroutineContext) { out = it })
        return out!!.getOrThrow()
    }

    @Test
    fun reportsOfSeveralSessionsAreMerged() {
        val done = SyncReport(SyncReport.Outcome.DONE, synced = 2)
        val none = SyncReport(SyncReport.Outcome.NOT_SIGNED_IN)
        val retry = SyncReport(SyncReport.Outcome.RETRY_LATER, synced = 1, retrying = 3, error = "sin red")
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 2), SyncReport.merge(none, done))
        assertEquals(SyncReport(SyncReport.Outcome.RETRY_LATER, synced = 3, retrying = 3, error = "sin red"), SyncReport.merge(done, retry))
        assertEquals(SyncReport.Outcome.NOT_SIGNED_IN, SyncReport.merge(none, none).outcome)
        assertEquals(SyncReport.Outcome.BLOCKED, SyncReport.merge(done, SyncReport(SyncReport.Outcome.BLOCKED)).outcome)
    }

    @Test
    fun eachSessionSendsOnlyItsOwnAuthorsOperations() = run {
        // 1–60 de A, 61–70 de B (más de un lote de A delante), 71 anterior a las cuentas.
        val store = FakeStore(71) { i -> when { i <= 60 -> "user-a"; i <= 70 -> "user-b"; else -> null } }
        val asB = FakeServer("user-b")
        val report = SyncEngine(store, asB, batchSize = 50).runOnce()
        assertEquals(SyncReport.Outcome.DONE, report.outcome)
        assertEquals((61..71).map { "op-$it" }, asB.received.flatten().map { it["operationId"] })
        assertTrue(asB.received.flatten().all { it["actorUserRef"] == null || it["actorUserRef"] == "user-b" })
        // Las de A siguen en la cola, sin reasignarse; salen con la sesión de A.
        assertTrue((1..60).all { store.state("op-$it") == SyncState.PENDING })
        val asA = FakeServer("user-a")
        SyncEngine(store, asA, batchSize = 50).runOnce()
        assertEquals((1..60).map { "op-$it" }, asA.received.flatten().map { it["operationId"] })
        assertTrue(store.progress.values.all { it.state == SyncState.SYNCED })
    }

    @Test
    fun withoutSessionNothingIsSentOrChanged() {
        val store = FakeStore(2)
        val server = FakeServer().apply { session = false }
        assertEquals(SyncReport.Outcome.NOT_SIGNED_IN, run { SyncEngine(store, server).runOnce() }.outcome)
        assertTrue(server.received.isEmpty())
        assertTrue(server.registrations.isEmpty())
        assertTrue(store.progress.values.all { it == OutboxProgress.NEW })
    }

    @Test
    fun registersDeviceOnceThenSendsAllInSeqOrderAndSyncs() {
        val store = FakeStore(5)
        val server = FakeServer()
        val report = run { SyncEngine(store, server, batchSize = 2).runOnce() }
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 5), report)
        assertEquals(listOf("dev-1"), server.registrations)
        assertEquals(listOf(2, 2, 1), server.received.map { it.size })
        assertEquals((1..5).map { "op-$it" }, server.received.flatten().map { it["operationId"] })
        assertTrue(store.ops.all { store.state(it.operationId) == SyncState.SYNCED })

        run { SyncEngine(store, server).runOnce() }
        assertEquals("El teléfono se registra una sola vez", 1, server.registrations.size)
    }

    @Test
    fun failedRegistrationSendsNothing() {
        val store = FakeStore(1)
        val server = FakeServer().apply { registerFails = IOException("sin red") }
        val report = run { SyncEngine(store, server).runOnce() }
        assertEquals(SyncReport.Outcome.RETRY_LATER, report.outcome)
        assertTrue(report.error!!.contains("sin red"))
        assertFalse(store.registered)
        assertTrue(server.received.isEmpty())
    }

    @Test
    fun networkFailureKeepsWholeBatchPendingAndRetrySendsSameIds() {
        val store = FakeStore(3)
        val server = FakeServer().apply { answer = { throw IOException("timeout") } }
        val report = run { SyncEngine(store, server).runOnce() }
        assertEquals(SyncReport.Outcome.RETRY_LATER, report.outcome)
        assertEquals(3, report.retrying)
        store.ops.forEach {
            val p = store.progress[it.operationId]!!
            assertEquals(SyncState.PENDING, p.state)
            assertEquals(1, p.attempts)
            assertTrue(p.lastError!!.contains("timeout"))
        }

        // El servidor sí había guardado el lote: al reenviarlo responde DUPLICATE.
        server.answer = { batch -> FakeServer.respond(batch) { "DUPLICATE" } }
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 3), run { SyncEngine(store, server).runOnce() })
        assertEquals(server.received[0], server.received[1])
    }

    @Test
    fun unreadableResponseNeverMarksAnythingSynced() {
        val store = FakeStore(2)
        val server = FakeServer().apply { answer = { "<html>502 Bad Gateway</html>" } }
        assertEquals(SyncReport.Outcome.RETRY_LATER, run { SyncEngine(store, server).runOnce() }.outcome)
        assertTrue(store.ops.all { store.state(it.operationId) == SyncState.PENDING })
    }

    @Test
    fun eachOperationGetsItsOwnOutcome() {
        val store = FakeStore(5)
        val server = FakeServer().apply {
            answer = { batch ->
                FakeServer.respond(batch) {
                    when (it) {
                        "op-1" -> "ACCEPTED"
                        "op-2" -> "CONFLICT"
                        "op-3" -> "REJECTED"
                        "op-4" -> "DEFERRED"
                        else -> null // op-5: el servidor no respondió por ella
                    }
                }
            }
        }
        val report = run { SyncEngine(store, server).runOnce() }
        assertEquals(SyncReport(SyncReport.Outcome.RETRY_LATER, synced = 1, conflicts = 1, rejected = 1, retrying = 2), report)
        assertEquals(SyncState.SYNCED, store.state("op-1"))
        assertEquals(SyncState.CONFLICT, store.state("op-2"))
        assertEquals(SyncState.REJECTED, store.state("op-3"))
        assertEquals(SyncState.PENDING, store.state("op-4"))
        assertEquals(SyncState.PENDING, store.state("op-5"))
        assertEquals(SyncEngine.NO_RESPONSE, store.progress["op-5"]!!.lastError)
        assertEquals("Se detiene en vez de reenviar en bucle", 1, server.received.size)

        // En la siguiente pasada solo viajan las que siguen pendientes.
        server.answer = { batch -> FakeServer.respond(batch) { "ACCEPTED" } }
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 2), run { SyncEngine(store, server).runOnce() })
        assertEquals(listOf("op-4", "op-5"), server.received[1].map { it["operationId"] })
    }

    @Test
    fun deferredOperationsDoNotHoldBackTheOnesBehindThem() {
        // 150 en espera (p. ej. de otro autor sin sesión aquí) delante de 10 que el servidor acepta.
        val store = FakeStore(160)
        val server = FakeServer().apply {
            answer = { batch -> FakeServer.respond(batch) { id -> if (id.removePrefix("op-").toInt() <= 150) "DEFERRED" else "ACCEPTED" } }
        }
        val report = run { SyncEngine(store, server, batchSize = 50).runOnce() }
        assertEquals(SyncReport(SyncReport.Outcome.RETRY_LATER, synced = 10, retrying = 150), report)
        assertTrue((151..160).all { store.state("op-$it") == SyncState.SYNCED })
        assertTrue((1..150).all { store.state("op-$it") == SyncState.PENDING })
        // En la misma pasada cada operación viaja una sola vez, en orden.
        assertEquals((1..160).map { "op-$it" }, server.received.flatten().map { it["operationId"] })

        // Cuando el servidor ya puede recibirlas, salen en la pasada siguiente.
        server.answer = { batch -> FakeServer.respond(batch) { "ACCEPTED" } }
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 150), run { SyncEngine(store, server, batchSize = 50).runOnce() })
        assertTrue(store.progress.values.all { it.state == SyncState.SYNCED })
    }

    @Test
    fun aNetworkFailureAfterDeferredOnesStopsThePassAndCountsBoth() {
        val store = FakeStore(4)
        var calls = 0
        val server = FakeServer().apply {
            answer = { batch ->
                if (++calls == 2) throw IOException("sin red")
                FakeServer.respond(batch) { "DEFERRED" }
            }
        }
        val report = run { SyncEngine(store, server, batchSize = 2).runOnce() }
        assertEquals(SyncReport.Outcome.RETRY_LATER, report.outcome)
        assertEquals(4, report.retrying)
        assertTrue(store.ops.all { store.state(it.operationId) == SyncState.PENDING })
    }

    @Test
    fun severalSessionsSendInQueueOrderAcrossAuthors() {
        // Ana 1–3 (su caja), Bea 4–5, Ana 6. Bea es quien está activa y se intenta primero.
        val store = FakeStore(6) { i -> if (i in 4..5) "bea" else "ana" }
        val order = mutableListOf<String>()
        fun server(user: String) = FakeServer(user).apply {
            answer = { batch -> order += batch.map { it["operationId"] as String }; FakeServer.respond(batch) { "ACCEPTED" } }
        }
        val report = run { MultiAuthorSync(store).run(listOf(server("bea"), server("ana"))) }
        assertEquals(SyncReport.Outcome.DONE, report.outcome)
        assertEquals(6, report.synced)
        assertEquals((1..6).map { "op-$it" }, order)
    }

    @Test
    fun aDeferredOperationStopsTheOrderingButNothingIsHeldBack() {
        // La 1 de Ana queda en espera: igual salen las de Bea y el resto de Ana.
        val store = FakeStore(4) { i -> if (i == 3) "bea" else "ana" }
        val ana = FakeServer("ana").apply { answer = { b -> FakeServer.respond(b) { if (it == "op-1") "DEFERRED" else "ACCEPTED" } } }
        val bea = FakeServer("bea")
        val report = run { MultiAuthorSync(store).run(listOf(bea, ana)) }
        assertEquals(SyncReport.Outcome.RETRY_LATER, report.outcome)
        assertEquals(SyncState.PENDING, store.state("op-1"))
        assertTrue((2..4).all { store.state("op-$it") == SyncState.SYNCED })
    }

    @Test
    fun responseForAnotherOperationIsIgnored() {
        val store = FakeStore(1)
        val server = FakeServer().apply { answer = { """[{"operationId":"op-999","status":"ACCEPTED"}]""" } }
        run { SyncEngine(store, server).runOnce() }
        assertEquals(SyncState.PENDING, store.state("op-1"))
    }

    @Test
    fun unknownStatusKeepsOperationPending() {
        val store = FakeStore(1)
        val server = FakeServer().apply { answer = { batch -> FakeServer.respond(batch) { "OK" } } }
        run { SyncEngine(store, server).runOnce() }
        assertEquals(SyncState.PENDING, store.state("op-1"))
        assertEquals("Respuesta no reconocida: OK", store.progress["op-1"]!!.lastError)
    }

    @Test
    fun operationsLeftSendingByAnInterruptedPassAreResent() {
        val store = FakeStore(1)
        store.registered = true
        run { store.beginAttempt("op-1") } // una pasada anterior murió a mitad del envío
        val server = FakeServer()
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 1), run { SyncEngine(store, server).runOnce() })
        assertEquals(2, store.progress["op-1"]!!.attempts)
    }

    @Test
    fun stopsAfterMaxBatchesPerRun() {
        val store = FakeStore(5)
        val server = FakeServer()
        val report = run { SyncEngine(store, server, batchSize = 1, maxBatchesPerRun = 2).runOnce() }
        assertEquals(SyncReport(SyncReport.Outcome.RETRY_LATER, synced = 2), report)
        assertEquals(2, server.received.size)
    }

    @Test
    fun permanentFailureBlocksButKeepsEveryOperationQueued() {
        val store = FakeStore(2)
        val server = FakeServer().apply {
            answer = { throw SyncTransportFailure("El servidor respondió 403: Dispositivo no registrado o desactivado", permanent = true) }
        }
        val report = run { SyncEngine(store, server).runOnce() }
        assertEquals(SyncReport.Outcome.BLOCKED, report.outcome)
        assertTrue(report.error!!.contains("403"))
        assertTrue(store.ops.all { store.state(it.operationId) == SyncState.PENDING })

        // Cuando se corrige, las mismas operaciones se envían y se sincronizan.
        server.answer = { batch -> FakeServer.respond(batch) { "ACCEPTED" } }
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 2), run { SyncEngine(store, server).runOnce() })
    }

    @Test
    fun transientFailureAsksForRetry() {
        val store = FakeStore(1)
        val server = FakeServer().apply { answer = { throw SyncTransportFailure("El servidor respondió 503", permanent = false) } }
        assertEquals(SyncReport.Outcome.RETRY_LATER, run { SyncEngine(store, server).runOnce() }.outcome)
    }

    @Test
    fun permanentRegistrationFailureBlocks() {
        val store = FakeStore(1)
        val server = FakeServer().apply { registerFails = SyncTransportFailure("Dispositivo desactivado", permanent = true) }
        assertEquals(SyncReport.Outcome.BLOCKED, run { SyncEngine(store, server).runOnce() }.outcome)
        assertTrue(server.received.isEmpty())
    }
}
