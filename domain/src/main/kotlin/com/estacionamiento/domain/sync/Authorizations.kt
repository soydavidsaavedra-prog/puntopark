package com.estacionamiento.domain.sync

import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Solicitudes de autorización desde el teléfono (propuesta P21 del servidor).
 *
 * Una acción sensible (anular una estancia, corregir una matrícula, anular un pago) ya no se
 * ejecuta en el teléfono al pedirla: queda como solicitud en la cola de autorizaciones, viaja
 * a `request_authorization`, una persona autorizada la decide en el panel y, solo si queda
 * AUTHORIZED, el teléfono la aplica una vez y envía la operación con `authorization =
 * AUTHORIZED` y el `authorizationRequestId` de esa solicitud.
 */
enum class AuthorizationKind {
    STAY_VOID,
    STAY_PLATE_CORRECTION,
    PAYMENT_VOID,

    /**
     * Salida con saldo pendiente, con un tope (`maxBalanceClp`). Solo la decide el dueño. No se
     * aplica sola: se usa una vez al cobrar la salida, si el saldo no supera el tope.
     */
    EXIT_WITH_BALANCE,
}

/** Estado de una solicitud en el teléfono. Los cuatro últimos no cambian más. */
enum class AuthorizationState(val label: String) {
    /** Guardada en el teléfono; aún no la recibe el servidor (sin red, o la estancia no llegó). */
    PENDING_SEND("Por enviar"),

    /** El servidor la recibió; espera la decisión. */
    SENT("Esperando decisión"),

    /** Autorizada: el teléfono la aplicará una sola vez, antes de que venza. */
    AUTHORIZED("Autorizada, por aplicar"),

    REJECTED("Rechazada"),

    /**
     * Venció: nadie la decidió en 24 horas, o se autorizó y no se usó en las 24 horas siguientes
     * (hora del servidor). Hay que pedirla de nuevo.
     */
    EXPIRED("Vencida"),

    /** Aplicada en el teléfono con la operación que la usa. */
    APPLIED("Aplicada"),

    /** No se pudo enviar o aplicar (el registro cambió, el servidor la rechazó). */
    FAILED("No se pudo aplicar");

    val isFinal: Boolean get() = this in setOf(REJECTED, EXPIRED, APPLIED, FAILED)

    /** Sigue viva: impide pedir otra para lo mismo. */
    val isOpen: Boolean get() = this in setOf(PENDING_SEND, SENT, AUTHORIZED)
}

/** Una solicitud tal como viaja a `request_authorization`. [payload] es un objeto JSON. */
data class AuthorizationRequestWire(
    val id: String,
    val kind: AuthorizationKind,
    val stayUuid: String?,
    val paymentUuid: String?,
    val reason: String,
    val payload: String,
    val deviceId: String,
    val requesterRef: String,
)

/** Respuesta de `request_authorization`. */
sealed class AuthorizationSendResult {
    /** El servidor la guardó (o ya la tenía) con ese estado. */
    data class Stored(val status: String) : AuthorizationSendResult()

    /** El registro todavía no llega al servidor: se reintenta en otra pasada. */
    data class Deferred(val note: String) : AuthorizationSendResult()
}

/**
 * Estado de una solicitud según `authorization_requests_view`. [expiresAt] es el vencimiento y
 * [serverNow] la hora del servidor al responder (ambos en ms de época, reloj del servidor).
 */
data class ServerAuthorization(
    val id: String,
    val status: String,
    val decisionNote: String?,
    val appliedOperationId: String?,
    val expiresAt: Long? = null,
    val serverNow: Long? = null,
)

/**
 * Vigencia con la hora del servidor como referencia. El teléfono no confía en su reloj: guarda
 * el vencimiento ya traducido a su propio reloj con la diferencia que midió al recibirlo
 * (`serverNow` frente a la hora del teléfono en ese momento). Así un reloj adelantado o
 * atrasado no alarga ni acorta el plazo, y sin red se sigue comparando con ese plazo.
 */
object AuthorizationValidity {
    /** Vencimiento en el reloj del teléfono. null si el servidor no informó plazo. */
    fun localDeadline(serverExpiresAt: Long?, serverNow: Long?, phoneNowAtReceipt: Long): Long? {
        if (serverExpiresAt == null) return null
        if (serverNow == null) return serverExpiresAt
        return serverExpiresAt - (serverNow - phoneNowAtReceipt)
    }

    /** Vencida a las 24 horas exactas (límite incluido, igual que el servidor). */
    fun isExpired(localDeadline: Long?, phoneNow: Long): Boolean = localDeadline != null && phoneNow >= localDeadline
}

sealed class AuthorizationLookup {
    data class Found(val byId: Map<String, ServerAuthorization>) : AuthorizationLookup()
    data class Unavailable(val reason: String) : AuthorizationLookup()
}

object AuthorizationTransitions {
    /** Tras enviarla. Un estado final nunca cambia. */
    fun afterSend(current: AuthorizationState, result: AuthorizationSendResult): AuthorizationState {
        if (current != AuthorizationState.PENDING_SEND) return current
        return when (result) {
            is AuthorizationSendResult.Deferred -> AuthorizationState.PENDING_SEND
            is AuthorizationSendResult.Stored -> fromServer(current, result.status)
        }
    }

    /**
     * Con el estado que informa el servidor. Solo avanza: lo aplicado, rechazado, vencido o
     * fallido no cambia, y una autorizada sigue por aplicar hasta que el teléfono la aplique
     * (que el servidor diga APPLIED sin que este teléfono la haya aplicado no la aplica aquí).
     */
    fun afterServer(current: AuthorizationState, status: String): AuthorizationState {
        if (current.isFinal || current == AuthorizationState.PENDING_SEND) return current
        return fromServer(current, status)
    }

    private fun fromServer(current: AuthorizationState, status: String): AuthorizationState = when (status) {
        "PENDING_AUTHORIZATION" -> AuthorizationState.SENT
        "AUTHORIZED" -> AuthorizationState.AUTHORIZED
        "REJECTED" -> AuthorizationState.REJECTED
        // También una autorizada sin usar: vence 24 horas después de autorizarla.
        "EXPIRED", "CANCELLED" -> AuthorizationState.EXPIRED
        // Usada por una operación que no salió de este teléfono (lo aplicado aquí ya es final):
        // no se vuelve a aplicar.
        "APPLIED" -> AuthorizationState.FAILED
        else -> current
    }
}

object AuthorizationWire {
    /** Datos que acompañan la solicitud (`p_payload`). */
    fun plateCorrectionPayload(before: String, after: String, afterRaw: String) = jsonObject {
        put("plateBefore", before); put("plateAfter", after); put("plateAfterRaw", afterRaw)
    }

    fun exitWithBalancePayload(maxBalanceClp: Long) = jsonObject { put("maxBalanceClp", maxBalanceClp) }

    /** Lee `{"id":..,"status":..,"note":..}` de `request_authorization`. */
    fun decodeSend(json: String): AuthorizationSendResult {
        val root = MiniJson(json).parseDocument() as? Map<*, *> ?: throw SyncWireException("La respuesta no es un objeto")
        val status = root["status"] as? String ?: throw SyncWireException("Respuesta sin status")
        return if (status == "DEFERRED") AuthorizationSendResult.Deferred(root["note"] as? String ?: "diferida")
        else AuthorizationSendResult.Stored(status)
    }

    /** Lee la lista de `authorization_requests_view`. */
    fun decodeStatuses(json: String): Map<String, ServerAuthorization> {
        val root = MiniJson(json).parseDocument()
        if (root !is List<*>) throw SyncWireException("La respuesta no es una lista")
        return root.associate { item ->
            if (item !is Map<*, *>) throw SyncWireException("Elemento de respuesta no es un objeto")
            fun text(k: String) = when (val v = item[k]) {
                null -> null
                is String -> v
                else -> throw SyncWireException("$k no es texto")
            }
            fun instant(k: String) = text(k)?.let {
                try {
                    OffsetDateTime.parse(it).toInstant().toEpochMilli()
                } catch (e: DateTimeParseException) {
                    throw SyncWireException("$k no es una fecha")
                }
            }
            val id = text("id") ?: throw SyncWireException("Respuesta sin id")
            id to ServerAuthorization(id, text("status") ?: throw SyncWireException("Respuesta sin status"),
                text("decision_note"), text("applied_operation_id"), instant("expires_at"), instant("server_now"))
        }
    }
}

/** Las solicitudes del teléfono, vistas por [AuthorizationSync]. En la app las guarda Room. */
interface AuthorizationStore {
    /** Por enviar, de [requesterRef], en orden. */
    suspend fun toSend(requesterRef: String): List<AuthorizationRequestWire>

    /** Ids de las enviadas de [requesterRef] que aún esperan decisión o aplicación. */
    suspend fun awaitingDecision(requesterRef: String): List<String>

    suspend fun recordSend(id: String, result: AuthorizationSendResult)

    /** [permanent] = reintentar no sirve (el servidor la rechazó): queda FAILED con el motivo. */
    suspend fun recordSendFailure(id: String, error: String, permanent: Boolean)

    suspend fun recordServer(status: ServerAuthorization)

    /** Aplica las autorizadas que se puedan aplicar ahora. Devuelve cuántas aplicó. */
    suspend fun applyAuthorized(): Int
}

data class AuthorizationSyncReport(val sent: Int = 0, val updated: Int = 0, val applied: Int = 0, val error: String? = null)

/**
 * Una pasada de autorizaciones: con cada sesión, envía sus solicitudes pendientes y lee la
 * decisión de las enviadas; después aplica las autorizadas. Nunca aplica nada que el
 * servidor no haya informado como AUTHORIZED para esa misma solicitud.
 */
class AuthorizationSync(private val store: AuthorizationStore) {
    suspend fun run(transports: List<SyncTransport>): AuthorizationSyncReport {
        var sent = 0
        var updated = 0
        var error: String? = null
        val seen = mutableSetOf<String>()
        for (t in transports) {
            if (!t.hasSession()) continue
            val me = t.sessionUserId() ?: continue
            if (!seen.add(me)) continue
            for (req in store.toSend(me)) {
                try {
                    val result = t.requestAuthorization(req)
                    store.recordSend(req.id, result)
                    if (result is AuthorizationSendResult.Stored) sent++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SyncTransportFailure) {
                    store.recordSendFailure(req.id, e.message ?: "Envío fallido", e.permanent)
                    error = e.message
                    if (!e.permanent) break
                }
            }
            val waiting = store.awaitingDecision(me)
            if (waiting.isEmpty()) continue
            when (val lookup = t.authorizationStatuses(waiting)) {
                is AuthorizationLookup.Found -> lookup.byId.values.forEach { store.recordServer(it); updated++ }
                is AuthorizationLookup.Unavailable -> error = error ?: lookup.reason
            }
        }
        val applied = store.applyAuthorized()
        return AuthorizationSyncReport(sent, updated, applied, error)
    }
}
