package com.estacionamiento.app.feature.setup

import com.estacionamiento.app.account.AccountConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Resultado de comprobar el servidor desde la configuración inicial. */
sealed interface ServerStatus {
    /** El APK no trae dirección ni clave pública del servidor. */
    data object NotConfigured : ServerStatus
    data object Checking : ServerStatus
    data object Reachable : ServerStatus
    /** Sin red o el servidor no contestó. */
    data object Offline : ServerStatus
    /** Contestó, pero rechazó la dirección o la clave (4xx): la configuración no sirve. */
    data class Misconfigured(val code: Int) : ServerStatus
    /** Contestó con un error propio (5xx u otro). */
    data class ServerError(val code: Int) : ServerStatus
}

/**
 * Comprobación de solo lectura: un GET a `/auth/v1/health` con la clave pública. No
 * inicia sesión ni escribe nada; si falla, la app sigue funcionando sin conexión.
 */
object ServerCheck {
    const val PATH = "/auth/v1/health"

    fun classify(code: Int): ServerStatus = when (code) {
        in 200..299 -> ServerStatus.Reachable
        in 400..499 -> ServerStatus.Misconfigured(code)
        else -> ServerStatus.ServerError(code)
    }

    suspend fun run(config: AccountConfig?, timeoutMillis: Int = 8_000): ServerStatus {
        config ?: return ServerStatus.NotConfigured
        return withContext(Dispatchers.IO) {
            try {
                val conn = URL(config.url + PATH).openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "GET"
                    conn.connectTimeout = timeoutMillis
                    conn.readTimeout = timeoutMillis
                    conn.useCaches = false
                    conn.setRequestProperty("apikey", config.publishableKey)
                    classify(conn.responseCode)
                } finally {
                    conn.disconnect()
                }
            } catch (e: IOException) {
                ServerStatus.Offline
            }
        }
    }
}
