package com.estacionamiento.app.data.sync

import com.estacionamiento.domain.sync.SyncReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Por qué se pide una pasada. */
enum class SyncTrigger {
    /** Se activó la sincronización, se abrió la app o se inició sesión. */
    START,

    /** Volvió la red. Corta la espera entre reintentos. */
    NETWORK_AVAILABLE,

    /** La persona pulsó «Sincronizar ahora». Corta la espera entre reintentos. */
    MANUAL,

    /** Se guardó una operación nueva. No corta la espera entre reintentos, para no insistir sin red. */
    NEW_OPERATION,
}

/** Espera exponencial entre reintentos: 30 s, 1 min, 2 min… hasta 15 min. */
data class SyncBackoff(val baseMillis: Long = 30_000, val maxMillis: Long = 15 * 60_000) {
    fun delayFor(failures: Int): Long {
        val shift = failures.coerceIn(0, 20)
        return (baseMillis shl shift).coerceAtMost(maxMillis)
    }
}

/**
 * Ejecuta pasadas del motor mientras la app está abierta, de una en una:
 * - tras un fallo pasajero espera según [SyncBackoff] y reintenta;
 * - tras terminar, un bloqueo o falta de sesión, espera un aviso o [idleMillis];
 * - un error inesperado de la pasada (p. ej. de la base local) cuenta como fallo pasajero.
 *
 * La cola vive en Room: detener el planificador o cerrar la app no pierde nada.
 */
class SyncScheduler(
    private val scope: CoroutineScope,
    private val runPass: suspend () -> SyncReport,
    private val onReport: suspend (SyncReport) -> Unit = {},
    private val backoff: SyncBackoff = SyncBackoff(),
    private val idleMillis: Long = 15 * 60_000,
) {
    private val wake = Channel<SyncTrigger>(Channel.UNLIMITED)
    private var job: Job? = null

    val isRunning: Boolean get() = job?.isActive == true

    fun start() {
        if (isRunning) return
        job = scope.launch { loop() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun request(trigger: SyncTrigger) {
        wake.trySend(trigger)
    }

    private suspend fun loop() {
        var failures = 0
        while (true) {
            val report = try {
                runPass()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncReport(SyncReport.Outcome.RETRY_LATER, error = "Error local al sincronizar: ${e.message ?: e::class.simpleName}")
            }
            onReport(report)
            if (report.outcome == SyncReport.Outcome.RETRY_LATER) {
                waitFor(backoff.delayFor(failures++), interruptible = setOf(SyncTrigger.NETWORK_AVAILABLE, SyncTrigger.MANUAL))
            } else {
                failures = 0
                waitFor(idleMillis, interruptible = SyncTrigger.entries.toSet())
            }
        }
    }

    /** Espera hasta [millis] o hasta un aviso de [interruptible]; los demás avisos se descartan. */
    private suspend fun waitFor(millis: Long, interruptible: Set<SyncTrigger>) {
        withTimeoutOrNull(millis) {
            while (wake.receive() !in interruptible) Unit
        }
        // Lo que llegó mientras tanto queda cubierto por la pasada que sigue.
        while (wake.tryReceive().isSuccess) Unit
    }
}
