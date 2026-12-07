package com.estacionamiento.domain.sync

import com.estacionamiento.domain.model.SyncState

/** Estado de envío de una operación de la cola, sin dependencias de Room. */
data class OutboxProgress(
    val state: SyncState,
    val attempts: Int,
    val lastAttemptAt: Long?,
    val lastError: String?,
    /** Instante en que llegó el acuse del servidor (solo en estados finales). */
    val acknowledgedAt: Long?,
    /** Referencia o motivo devuelto por el servidor. */
    val serverNote: String?,
) {
    companion object {
        val NEW = OutboxProgress(SyncState.PENDING, 0, null, null, null, null)
    }
}

/** Respuesta del servidor a una operación concreta, identificada por su [operationId]. */
sealed class ServerResponse {
    abstract val operationId: String

    /** La guardó ahora. */
    data class Accepted(override val operationId: String, val serverRef: String?) : ServerResponse()

    /** Ya la tenía de un envío anterior: también cuenta como sincronizada. */
    data class Duplicate(override val operationId: String, val serverRef: String?) : ServerResponse()

    data class Rejected(override val operationId: String, val reason: String) : ServerResponse()

    data class Conflict(override val operationId: String, val reason: String) : ServerResponse()

    /** No la guardó: falta algo que llegará después (p. ej. la estancia desde otro teléfono). Se reintenta. */
    data class Deferred(override val operationId: String, val reason: String) : ServerResponse()
}

class InvalidSyncTransitionException(message: String) : IllegalStateException(message)

/**
 * Transiciones permitidas de una operación de la cola:
 *
 * ```
 * PENDING ──start──► SENDING ──fail──► PENDING (mismo operationId, intentos + 1)
 *                       │
 *                       ├─ Accepted / Duplicate ──► SYNCED
 *                       ├─ Rejected ─────────────► REJECTED
 *                       ├─ Conflict ─────────────► CONFLICT
 *                       └─ Deferred ─────────────► PENDING (se reintenta)
 * SENDING ──recover (app reiniciada)──► PENDING
 * ```
 *
 * No existe ningún camino a SYNCED sin una respuesta del servidor para esa
 * misma operación. Los estados SYNCED, REJECTED y CONFLICT son finales.
 */
object SyncTransitions {
    const val DEFERRED_PREFIX = "Diferida por el servidor: "
    const val INTERRUPTED_MESSAGE = "Envío interrumpido (la app se cerró); se reintentará"

    fun start(p: OutboxProgress, now: Long): OutboxProgress {
        require(p.state, SyncState.PENDING, "iniciar envío")
        return p.copy(state = SyncState.SENDING, attempts = p.attempts + 1, lastAttemptAt = now)
    }

    fun fail(p: OutboxProgress, error: String): OutboxProgress {
        require(p.state, SyncState.SENDING, "registrar fallo")
        return p.copy(state = SyncState.PENDING, lastError = error.take(MAX_ERROR_LENGTH))
    }

    fun applyResponse(p: OutboxProgress, operationId: String, response: ServerResponse, now: Long): OutboxProgress {
        require(p.state, SyncState.SENDING, "aplicar respuesta")
        if (response.operationId != operationId) {
            throw InvalidSyncTransitionException("La respuesta es de otra operación (${response.operationId}), no de $operationId")
        }
        return when (response) {
            is ServerResponse.Accepted -> p.copy(state = SyncState.SYNCED, acknowledgedAt = now, serverNote = response.serverRef, lastError = null)
            is ServerResponse.Duplicate -> p.copy(state = SyncState.SYNCED, acknowledgedAt = now, serverNote = response.serverRef, lastError = null)
            is ServerResponse.Rejected -> p.copy(state = SyncState.REJECTED, acknowledgedAt = now, serverNote = response.reason)
            is ServerResponse.Conflict -> p.copy(state = SyncState.CONFLICT, acknowledgedAt = now, serverNote = response.reason)
            is ServerResponse.Deferred -> p.copy(state = SyncState.PENDING, lastError = (DEFERRED_PREFIX + response.reason).take(MAX_ERROR_LENGTH))
        }
    }

    /** Tras un cierre forzado: lo que quedó «enviando» vuelve a la cola, nunca se pierde ni se da por enviado. */
    fun recoverInterrupted(p: OutboxProgress): OutboxProgress =
        if (p.state == SyncState.SENDING) p.copy(state = SyncState.PENDING, lastError = INTERRUPTED_MESSAGE) else p

    private fun require(actual: SyncState, expected: SyncState, action: String) {
        if (actual != expected) throw InvalidSyncTransitionException("No se puede $action desde $actual (se esperaba $expected)")
    }

    const val MAX_ERROR_LENGTH = 500
}

/** Resumen de sincronización de un registro (p. ej. una estancia) a partir de sus operaciones. */
enum class RecordSyncStatus {
    /** Guardado en el teléfono sin operaciones en cola (registros anteriores a la cola). */
    LOCAL_ONLY,

    /** Al menos una operación aún no confirmada por el servidor. */
    PENDING,

    /** Todas sus operaciones confirmadas por el servidor. */
    SYNCED,

    /** Alguna operación rechazada o en conflicto: requiere revisión. */
    NEEDS_ATTENTION,
    ;

    companion object {
        fun of(states: Collection<SyncState>): RecordSyncStatus = when {
            states.isEmpty() -> LOCAL_ONLY
            states.any { it == SyncState.REJECTED || it == SyncState.CONFLICT } -> NEEDS_ATTENTION
            states.all { it == SyncState.SYNCED } -> SYNCED
            else -> PENDING
        }
    }
}
