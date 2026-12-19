package com.estacionamiento.app.data.repository

import com.estacionamiento.app.data.db.AuthorizationRequestEntity
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.domain.sync.AuthorizationKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Anulaciones en pausa: una estancia con una solicitud de anulación en curso (por enviar,
 * esperando decisión o autorizada sin aplicar) sale de «vehículos dentro» y su tiempo queda
 * congelado en la hora en que se pidió. Si la rechazan o vence, vuelve a la lista con su
 * hora de ingreso de siempre; si la autorizan, se anula.
 *
 * Las de este teléfono salen de sus solicitudes; las de otros teléfonos las informa el
 * servidor ([remote], que llena la lectura de otros teléfonos cada pocos segundos).
 */
class PausedStays {
    private val _remote = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** uuid de estancia → hora (reloj del teléfono) en que se pidió anularla en otro teléfono. */
    val remote: StateFlow<Map<String, Long>> = _remote.asStateFlow()

    fun setRemote(paused: Map<String, Long>) {
        _remote.value = paused
    }

    companion object {
        /** uuid de estancia → desde cuándo está en pausa (la solicitud más antigua manda). */
        fun merge(localOpenVoids: List<AuthorizationRequestEntity>, remote: Map<String, Long>): Map<String, Long> {
            val out = HashMap(remote)
            localOpenVoids.filter { it.kind == AuthorizationKind.STAY_VOID && it.state.isOpen }.forEach { r ->
                out[r.stayUuid] = minOf(out[r.stayUuid] ?: Long.MAX_VALUE, r.requestedAt)
            }
            return out
        }
    }
}

/** Una estancia dentro con su anulación en curso: el tiempo se muestra hasta [since]. */
data class PausedStay(val stay: StayEntity, val since: Long)
