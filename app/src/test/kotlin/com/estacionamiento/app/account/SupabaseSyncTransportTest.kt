package com.estacionamiento.app.account

import com.estacionamiento.domain.sync.ReviewLookup
import com.estacionamiento.domain.sync.SyncEngine
import com.estacionamiento.domain.sync.SyncReport
import com.estacionamiento.domain.sync.SyncTransportFailure
import com.estacionamiento.domain.sync.SyncWire
import com.estacionamiento.domain.sync.WireOperation
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.Collections

/**
 * Prueba el envío con el cliente real supabase-kt contra un servidor HTTP local
 * que imita a PostgREST. No hay ninguna llamada a Supabase real.
 */
@RunWith(RobolectricTestRunner::class)
class SupabaseSyncTransportTest {
    private data class Seen(val path: String, val auth: String?, val apikey: String?, val body: String)

    private lateinit var server: TinyHttpServer
    private val seen = Collections.synchronizedList(mutableListOf<Seen>())
    @Volatile private var status = 200
    @Volatile private var reply: (String) -> String = { "[]" }

    @Before
    fun start() {
        server = TinyHttpServer { path, headers, body ->
            seen += Seen(path, headers["authorization"], headers["apikey"], body)
            status to reply(body)
        }
    }

    @After
    fun stop() = server.stop()

    private fun client() = createSupabaseClient("http://127.0.0.1:${server.port}", "sb_publishable_test") {
        install(Auth) {
            // En memoria y sin ciclo de vida de Android: la prueba no toca almacenamiento ni Context.
            autoLoadFromStorage = false
            autoSaveToStorage = false
            alwaysAutoRefresh = false
            enableLifecycleCallbacks = false
            sessionManager = MemorySessionManager()
            codeVerifierCache = MemoryCodeVerifierCache()
        }
        install(Postgrest)
    }

    private suspend fun signedInClient() = client().also {
        it.auth.importSession(UserSession(accessToken = "token-de-usuario", refreshToken = "r", expiresIn = 3600, tokenType = "bearer", user = null))
    }

    private fun op(n: Int) = WireOperation(
        "op-$n", n.toLong(), "STAY_ENTRY_REGISTERED", "STAY", "s-$n", "s-$n", null, "dev-1",
        null, null, "NOT_REQUIRED", 1, """{"stayUuid":"s-$n"}""", 1000L + n,
    )

    @Test
    fun withoutSessionThereIsNoSession() = runTest {
        assertFalse(SupabaseSyncTransport(client(), "Samsung").hasSession())
    }

    @Test
    fun registerDeviceCallsTheRpcWithUserTokenAndPublishableKey() = runTest {
        reply = { """{"deviceId":"dev-1","status":"REGISTERED"}""" }
        val t = SupabaseSyncTransport(signedInClient(), "Samsung A05")
        assertTrue(t.hasSession())
        t.registerDevice("dev-1")
        val s = seen.single()
        assertEquals("/rest/v1/rpc/register_device", s.path)
        assertEquals("Bearer token-de-usuario", s.auth)
        assertEquals("sb_publishable_test", s.apikey)
        val body = Json.parseToJsonElement(s.body).jsonObject
        assertEquals(JsonPrimitive("dev-1"), body["p_device_id"])
        assertEquals(JsonPrimitive("Samsung A05"), body["p_name"])
    }

    @Test
    fun ingestSendsTheBatchAsJsonArrayAndReturnsTheServerAnswer() = runTest {
        reply = { """[{"operationId":"op-1","status":"ACCEPTED","note":null}]""" }
        val batch = SyncWire.encodeBatch(listOf(op(1)))
        val answer = SupabaseSyncTransport(signedInClient(), "x").ingest("dev-1", batch)
        val s = seen.single()
        assertEquals("/rest/v1/rpc/ingest_operations", s.path)
        val body = Json.parseToJsonElement(s.body).jsonObject
        assertEquals(JsonPrimitive("dev-1"), body["p_device_id"])
        // Viaja como lista JSON, no como texto, y con el mismo contenido que generó SyncWire.
        assertEquals(Json.parseToJsonElement(batch), body["p_operations"] as JsonArray)
        assertEquals("ACCEPTED", SyncWire.decodeResults(answer).single().status)
    }

    @Test
    fun serverErrorBecomesShortMessageWithoutRequestData() = runTest {
        status = 403
        reply = { """{"code":"42501","message":"Dispositivo no registrado o desactivado"}""" }
        try {
            SupabaseSyncTransport(signedInClient(), "x").ingest("dev-1", SyncWire.encodeBatch(listOf(op(1))))
            fail("Debía fallar")
        } catch (e: SyncTransportFailure) {
            assertTrue("403 es permanente", e.permanent)
            assertTrue(e.message!!, e.message!!.contains("403"))
            assertTrue(e.message!!, e.message!!.contains("Dispositivo no registrado"))
            assertFalse(e.message!!, e.message!!.contains("token-de-usuario"))
            assertFalse(e.message!!, e.message!!.contains("127.0.0.1"))
        }
    }

    @Test
    fun serverOverloadIsTransient() = runTest {
        status = 503
        reply = { """{"message":"Service Unavailable"}""" }
        try {
            SupabaseSyncTransport(signedInClient(), "x").ingest("dev-1", SyncWire.encodeBatch(listOf(op(1))))
            fail("Debía fallar")
        } catch (e: SyncTransportFailure) {
            assertFalse(e.permanent)
        }
    }

    @Test
    fun statusClassification() {
        listOf(400, 401, 403, 404, 409).forEach { assertTrue("$it", SupabaseSyncTransport.isPermanent(it)) }
        listOf(408, 429, 500, 502, 503, 504).forEach { assertFalse("$it", SupabaseSyncTransport.isPermanent(it)) }
    }

    @Test
    fun unreachableServerIsANetworkError() = runTest {
        val c = signedInClient()
        server.stop()
        try {
            SupabaseSyncTransport(c, "x").ingest("dev-1", SyncWire.encodeBatch(listOf(op(1))))
            fail("Debía fallar")
        } catch (e: SyncTransportFailure) {
            assertEquals(SupabaseSyncTransport.NO_CONNECTION, e.message)
            assertFalse("Sin red se reintenta", e.permanent)
        }
        start() // para que @After pueda detenerlo
    }

    @Test
    fun engineWithRealClientSyncsAgainstFakeServer() = runTest {
        reply = { body ->
            if (body.contains("p_operations")) {
                val ops = Json.parseToJsonElement(body).jsonObject["p_operations"] as JsonArray
                ops.joinToString(",", "[", "]") { """{"operationId":${it.jsonObject["operationId"]},"status":"ACCEPTED","note":null}""" }
            } else {
                """{"deviceId":"dev-1","status":"REGISTERED"}"""
            }
        }
        val store = InMemoryStore(listOf(op(1), op(2)))
        val report = SyncEngine(store, SupabaseSyncTransport(signedInClient(), "x")).runOnce()
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 2), report)
        assertEquals(listOf("/rest/v1/rpc/register_device", "/rest/v1/rpc/ingest_operations"), seen.map { it.path })
    }

    @Test
    fun reviewsAskOnlyForTheGivenOperationsAndReadTheAnswer() = runTest {
        reply = {
            """[{"operation_id":"op-1","result":"CONFLICT","note":"retiro_sin_permiso","incident_type":"UNAUTHORIZED_CASH_WITHDRAWAL",""" +
                """"incident_status":"OPEN","incident_resolved_at":null,"review_decision":"APPROVED","reviewed_at":"2026-10-27T21:00:00Z"}]"""
        }
        val r = SupabaseSyncTransport(signedInClient(), "x").operationReviews(listOf("op-1", "op-2"))
        val s = seen.single()
        assertEquals("/rest/v1/rpc/my_operation_reviews", s.path)
        assertEquals("Bearer token-de-usuario", s.auth)
        val body = Json.parseToJsonElement(s.body).jsonObject
        assertEquals(JsonArray(listOf(JsonPrimitive("op-1"), JsonPrimitive("op-2"))), body["p_operation_ids"])
        val found = (r as ReviewLookup.Found).byOperation
        assertEquals(setOf("op-1"), found.keys)
        // Un servidor sin P19 no informa la ejecución: aprobado no es todavía dinero que salió.
        assertEquals("Aprobado; falta confirmar que el dinero salió; incidencia abierta", found.getValue("op-1").describe())
    }

    @Test
    fun reviewsReadTheReasonAndTheExecutionWhenTheServerHasThem() = runTest {
        // Respuesta de my_operation_reviews con P19: motivo, ejecución y conciliación.
        reply = {
            """[{"operation_id":"op-1","result":"CONFLICT","note":"retiro_sin_permiso","incident_type":"UNAUTHORIZED_CASH_WITHDRAWAL",""" +
                """"incident_status":"RESOLVED","incident_resolved_at":null,"review_decision":"APPROVED","reviewed_at":"2026-10-28T21:00:00Z",""" +
                """"review_note":"Depósito PRUEBA","executed_at":"2026-10-28T22:00:00Z","reconciliation_result":null},""" +
                """{"operation_id":"op-2","result":"CONFLICT","note":"gasto_sin_permiso","incident_type":"UNAUTHORIZED_CASH_EXPENSE",""" +
                """"incident_status":"OPEN","incident_resolved_at":null,"review_decision":"REJECTED","reviewed_at":"2026-10-28T21:00:00Z",""" +
                """"review_note":"Sin boleta","executed_at":null,"reconciliation_result":null}]"""
        }
        val found = (SupabaseSyncTransport(signedInClient(), "x").operationReviews(listOf("op-1", "op-2")) as ReviewLookup.Found).byOperation
        assertEquals("Aprobado y ejecutado: Depósito PRUEBA; incidencia resuelta", found.getValue("op-1").describe())
        assertEquals("No aprobado por supervisión: Sin boleta; incidencia abierta", found.getValue("op-2").describe())
    }

    @Test
    fun aServerWithoutTheReviewFunctionIsReportedNotThrown() = runTest {
        // Así responde PostgREST cuando la función no existe (servidor sin P17).
        status = 404
        reply = { """{"code":"PGRST202","message":"Could not find the function public.my_operation_reviews"}""" }
        val r = SupabaseSyncTransport(signedInClient(), "x").operationReviews(listOf("op-1"))
        assertEquals(ReviewLookup.Unavailable(SupabaseSyncTransport.REVIEWS_NOT_OFFERED), r)
    }

    @Test
    fun anUnexpectedReviewAnswerIsReportedNotThrown() = runTest {
        reply = { """{"no":"lista"}""" }
        val r = SupabaseSyncTransport(signedInClient(), "x").operationReviews(listOf("op-1"))
        assertTrue(r is ReviewLookup.Unavailable)
        // Sin operaciones no se llama al servidor.
        seen.clear()
        assertEquals(ReviewLookup.Found(emptyMap()), SupabaseSyncTransport(signedInClient(), "x").operationReviews(emptyList()))
        assertTrue(seen.isEmpty())
    }
}

/** Cola mínima en memoria para la prueba de extremo a extremo del transporte. */
private class InMemoryStore(private val ops: List<WireOperation>) : com.estacionamiento.domain.sync.OutboxStore {
    private val progress = ops.associate { it.operationId to com.estacionamiento.domain.sync.OutboxProgress.NEW }.toMutableMap()
    private var registered = false
    override suspend fun deviceId() = "dev-1"
    override suspend fun isDeviceRegistered() = registered
    override suspend fun markDeviceRegistered() { registered = true }
    override suspend fun nextPending(limit: Int) =
        ops.filter { progress[it.operationId]!!.state == com.estacionamiento.domain.model.SyncState.PENDING }.take(limit)
    override suspend fun beginAttempt(operationId: String) {
        progress[operationId] = com.estacionamiento.domain.sync.SyncTransitions.start(progress[operationId]!!, 1)
    }
    override suspend fun recordFailure(operationId: String, error: String) {
        progress[operationId] = com.estacionamiento.domain.sync.SyncTransitions.fail(progress[operationId]!!, error)
    }
    override suspend fun recoverInterrupted() = Unit
    override suspend fun applyResponse(operationId: String, response: com.estacionamiento.domain.sync.ServerResponse) =
        com.estacionamiento.domain.sync.SyncTransitions.applyResponse(progress[operationId]!!, operationId, response, 2)
            .also { progress[operationId] = it }.state
}

/**
 * Servidor HTTP/1.1 mínimo para las pruebas: una petición por conexión y respuesta JSON.
 * (`com.sun.net.httpserver` no está disponible al compilar las pruebas de Android.)
 */
private class TinyHttpServer(
    private val handle: (path: String, headers: Map<String, String>, body: String) -> Pair<Int, String>,
) {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int = socket.localPort

    init {
        Thread {
            while (!socket.isClosed) {
                val conn = try { socket.accept() } catch (e: SocketException) { break }
                Thread { conn.use { serve(it) } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun serve(conn: java.net.Socket) {
        val input = java.io.BufferedInputStream(conn.getInputStream())
        fun readLine(): String {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c == -1 || c == '\n'.code) break
                if (c != '\r'.code) sb.append(c.toChar())
            }
            return sb.toString()
        }
        val requestLine = readLine()
        val path = requestLine.split(" ").getOrNull(1)?.substringBefore('?') ?: "/"
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(length).also { var read = 0; while (read < length) { val n = input.read(it, read, length - read); if (n < 0) break; read += n } }
        val (code, text) = handle(path, headers, body.decodeToString())
        val out = text.toByteArray()
        val head = "HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${out.size}\r\nConnection: close\r\n\r\n"
        conn.getOutputStream().apply { write(head.toByteArray()); write(out); flush() }
    }

    fun stop() = socket.close()
}
