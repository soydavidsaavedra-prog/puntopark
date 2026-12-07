package com.estacionamiento.app.account

import com.estacionamiento.domain.sync.AuthorizationLookup
import com.estacionamiento.domain.sync.AuthorizationRequestWire
import com.estacionamiento.domain.sync.AuthorizationSendResult
import com.estacionamiento.domain.sync.AuthorizationWire
import com.estacionamiento.domain.sync.ReviewLookup
import com.estacionamiento.domain.sync.ReviewWire
import com.estacionamiento.domain.sync.SyncTransport
import com.estacionamiento.domain.sync.SyncTransportFailure
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.exceptions.HttpRequestException
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.postgrest.postgrest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Envía la cola con la sesión de la cuenta abierta en la app y la *publishable key*.
 * Solo llama a las funciones del contrato (`register_device`, `ingest_operations` y,
 * para leer revisiones, `my_operation_reviews`); lo que se puede escribir lo decide el servidor.
 */
class SupabaseSyncTransport(
    private val client: SupabaseClient,
    private val deviceName: String,
    /** Cuenta de la sesión; solo se envían sus operaciones. */
    private val userIdOf: suspend () -> String? = { client.auth.currentUserOrNull()?.id },
    /** Prepara la sesión antes de la pasada (cargarla y renovarla); false = no hay sesión utilizable. */
    private val prepare: (suspend () -> Boolean)? = null,
    private val onClose: suspend () -> Unit = {},
) : SyncTransport {

    override suspend fun hasSession(): Boolean {
        prepare?.let { return it() && client.auth.currentSessionOrNull() != null && userIdOf() != null }
        withTimeoutOrNull(10_000) { client.auth.sessionStatus.first { it !is SessionStatus.Initializing } }
        return client.auth.currentSessionOrNull() != null
    }

    override suspend fun sessionUserId(): String? = userIdOf()

    override suspend fun close() = onClose()

    override suspend fun registerDevice(deviceId: String) {
        call {
            client.postgrest.rpc(
                "register_device",
                buildJsonObject {
                    put("p_device_id", deviceId)
                    put("p_name", deviceName)
                },
            )
        }
    }

    override suspend fun ingest(deviceId: String, batchJson: String): String = call {
        client.postgrest.rpc(
            "ingest_operations",
            buildJsonObject {
                put("p_device_id", deviceId)
                put("p_operations", Json.parseToJsonElement(batchJson))
            },
        ).data
    }

    override suspend fun operationReviews(operationIds: List<String>): ReviewLookup {
        if (operationIds.isEmpty()) return ReviewLookup.Found(emptyMap())
        return try {
            val json = call {
                client.postgrest.rpc(
                    "my_operation_reviews",
                    buildJsonObject { put("p_operation_ids", JsonArray(operationIds.take(MAX_REVIEW_IDS).map(::JsonPrimitive))) },
                ).data
            }
            ReviewLookup.Found(ReviewWire.decode(json))
        } catch (e: SyncTransportFailure) {
            // PostgREST responde 404 cuando la función no existe (servidor sin la propuesta P17).
            val missing = (e.cause as? RestException)?.statusCode == 404
            ReviewLookup.Unavailable(if (missing) REVIEWS_NOT_OFFERED else e.message ?: NO_CONNECTION)
        } catch (e: IllegalArgumentException) {
            ReviewLookup.Unavailable("Respuesta de revisión inesperada")
        }
    }

    override suspend fun requestAuthorization(request: AuthorizationRequestWire): AuthorizationSendResult {
        val json = call {
            client.postgrest.rpc(
                "request_authorization",
                buildJsonObject {
                    put("p_id", request.id)
                    put("p_type", request.kind.name)
                    put("p_stay_id", request.stayUuid?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("p_payment_id", request.paymentUuid?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("p_reason", request.reason)
                    put("p_payload", Json.parseToJsonElement(request.payload))
                    put("p_device_id", request.deviceId)
                },
            ).data
        }
        return try {
            AuthorizationWire.decodeSend(json)
        } catch (e: IllegalArgumentException) {
            throw SyncTransportFailure("Respuesta de autorización inesperada", permanent = false, e)
        }
    }

    override suspend fun authorizationStatuses(ids: List<String>): AuthorizationLookup {
        if (ids.isEmpty()) return AuthorizationLookup.Found(emptyMap())
        return try {
            val json = call {
                client.postgrest.rpc(
                    "authorization_requests_view",
                    buildJsonObject { put("p_ids", JsonArray(ids.take(MAX_REVIEW_IDS).map(::JsonPrimitive))) },
                ).data
            }
            AuthorizationLookup.Found(AuthorizationWire.decodeStatuses(json))
        } catch (e: SyncTransportFailure) {
            // 404: el servidor aún no tiene la propuesta P21.
            val missing = (e.cause as? RestException)?.statusCode == 404
            AuthorizationLookup.Unavailable(if (missing) AUTHORIZATIONS_NOT_OFFERED else e.message ?: NO_CONNECTION)
        } catch (e: IllegalArgumentException) {
            AuthorizationLookup.Unavailable("Respuesta de autorización inesperada")
        }
    }

    /**
     * Traduce los errores a [SyncTransportFailure], con un mensaje corto y sin datos de la
     * petición (URL, cabeceras ni cuerpo).
     */
    private suspend fun <T> call(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpRequestException) {
        throw SyncTransportFailure(NO_CONNECTION, permanent = false, e)
    } catch (e: RestException) {
        // e.error es el mensaje del servidor (p. ej. «Dispositivo no registrado o desactivado»).
        throw SyncTransportFailure("El servidor respondió ${e.statusCode}: ${e.error}", isPermanent(e.statusCode), e)
    } catch (e: java.io.IOException) {
        throw SyncTransportFailure(NO_CONNECTION, permanent = false, e)
    }

    companion object {
        const val NO_CONNECTION = "Sin conexión con el servidor"
        const val REVIEWS_NOT_OFFERED = "El servidor aún no informa el estado de revisión"
        const val AUTHORIZATIONS_NOT_OFFERED = "El servidor aún no informa las decisiones de autorización"
        /** Lo que `my_operation_reviews` atiende por llamada. */
        const val MAX_REVIEW_IDS = 200

        /**
         * Pasajeros: tiempo agotado (408), demasiadas peticiones (429) y errores del servidor (5xx).
         * Permanentes: el resto de 4xx, como sesión inválida (401), teléfono desactivado o cuenta
         * sin acceso (403) y petición rechazada (400).
         */
        fun isPermanent(status: Int): Boolean = status in 400..499 && status != 408 && status != 429
    }
}
