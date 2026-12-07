package com.estacionamiento.domain.sync

import com.estacionamiento.domain.model.SyncState

/**
 * Resumen de la cola para la pantalla.
 *
 * [baselineSeq]: al activar la sincronización se guarda el último `seq` de la cola; lo
 * anterior nunca se envía (puede tener datos reales de pruebas previas) y se cuenta
 * aparte como [excluded]. null = aún no se activó.
 */
data class SyncCounts(
    val pending: Int,
    val synced: Int,
    val conflicts: Int,
    val rejected: Int,
    val excluded: Int,
) {
    companion object {
        fun of(rows: List<Pair<Long, SyncState>>, baselineSeq: Long?): SyncCounts {
            var pending = 0
            var synced = 0
            var conflicts = 0
            var rejected = 0
            var excluded = 0
            for ((seq, state) in rows) {
                val unsent = state == SyncState.PENDING || state == SyncState.SENDING
                when {
                    unsent && baselineSeq != null && seq <= baselineSeq -> excluded++
                    unsent -> pending++
                    state == SyncState.SYNCED -> synced++
                    state == SyncState.CONFLICT -> conflicts++
                    state == SyncState.REJECTED -> rejected++
                }
            }
            return SyncCounts(pending, synced, conflicts, rejected, excluded)
        }
    }
}
