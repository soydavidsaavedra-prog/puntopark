package com.estacionamiento.app.feature.setup

import com.estacionamiento.app.account.AccountConfig
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Comprobación del servidor contra un HTTP local de PRUEBA (127.0.0.1): nada sale a la
 * red ni toca Supabase. Solo se hace un GET de salud con la clave pública.
 */
class ServerCheckTest {
    private var server: ServerSocket? = null
    private val requests = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String?>>())

    @After
    fun tearDown() { server?.close() }

    /**
     * HTTP mínimo de PRUEBA (el classpath de Android no trae el servidor del JDK): contesta
     * [code] a cada petición y anota método, ruta y clave.
     */
    private fun serve(code: Int): AccountConfig {
        val s = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        server = s
        thread(isDaemon = true) {
            while (!s.isClosed) {
                val socket = runCatching { s.accept() }.getOrNull() ?: break
                socket.use { c ->
                    val reader = c.getInputStream().bufferedReader()
                    val (method, path) = reader.readLine().split(" ")
                    var key: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("apikey:", ignoreCase = true)) key = line.substringAfter(":").trim()
                    }
                    requests += "$method $path" to key
                    c.getOutputStream().write("HTTP/1.1 $code X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    c.getOutputStream().flush()
                }
            }
        }
        return AccountConfig("http://127.0.0.1:${s.localPort}", "sb_publishable_PRUEBA")
    }

    @Test
    fun reachableWhenHealthAnswersOk() = runTest {
        assertEquals(ServerStatus.Reachable, ServerCheck.run(serve(200)))
        // Solo lectura: un GET a la ruta de salud con la clave pública, nada más.
        assertEquals(listOf("GET /auth/v1/health" to "sb_publishable_PRUEBA"), requests)
    }

    @Test
    fun rejectedKeyIsIncompleteConfiguration() = runTest {
        assertEquals(ServerStatus.Misconfigured(401), ServerCheck.run(serve(401)))
    }

    @Test
    fun serverFailureIsNotOffline() = runTest {
        assertEquals(ServerStatus.ServerError(503), ServerCheck.run(serve(503)))
    }

    @Test
    fun noConnectionIsOffline() = runTest {
        // Puerto que nadie escucha: conexión rechazada, como sin red.
        val port = ServerSocket(0).use { it.localPort }
        assertEquals(ServerStatus.Offline, ServerCheck.run(AccountConfig("http://127.0.0.1:$port", "sb_publishable_PRUEBA"), timeoutMillis = 2_000))
    }

    @Test
    fun missingConfigurationIsNotConfiguredWithoutNetwork() = runTest {
        assertEquals(ServerStatus.NotConfigured, ServerCheck.run(null))
    }

    @Test
    fun classifyCodes() {
        assertEquals(ServerStatus.Reachable, ServerCheck.classify(204))
        assertEquals(ServerStatus.Misconfigured(404), ServerCheck.classify(404))
        assertEquals(ServerStatus.ServerError(500), ServerCheck.classify(500))
        assertEquals(ServerStatus.ServerError(302), ServerCheck.classify(302))
    }
}
