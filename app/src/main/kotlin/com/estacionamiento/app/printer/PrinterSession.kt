package com.estacionamiento.app.printer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Enlace abierto con la impresora (Bluetooth SPP en producción, falso en pruebas). */
interface PrinterLink {
    val description: String

    /** Escribe todos los bytes. Terminar sin excepción NO confirma que se haya impreso. */
    suspend fun write(data: ByteArray)

    /** Lee lo que envía la impresora hasta que el enlace se cierra o se cae; entonces retorna. */
    suspend fun readUntilClosed(onBytes: (ByteArray) -> Unit)

    fun close()
}

fun interface PrinterLinkFactory {
    /** Abre un enlace o lanza [IOException] con la causa. */
    suspend fun open(log: (String) -> Unit): PrinterLink
}

sealed class LinkState {
    data object Disconnected : LinkState()
    data object Connecting : LinkState()
    data class Connected(val description: String) : LinkState()
    data class Reconnecting(val attempt: Int, val maxAttempts: Int) : LinkState()
    data class Failed(val message: String) : LinkState()
}

/**
 * Sesión con la impresora:
 * - un único enlace a la vez y escrituras serializadas ([Mutex]);
 * - detecta la caída del enlace (fin de lectura) y reconecta con espera
 *   progresiva hasta [backoffMillis].size intentos;
 * - una desconexión manual no dispara la reconexión automática.
 */
class PrinterSession(
    private val factory: PrinterLinkFactory,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
    private val backoffMillis: List<Long> = listOf(1_000, 2_000, 4_000, 8_000, 16_000),
) {
    private val _state = MutableStateFlow<LinkState>(LinkState.Disconnected)
    val state: StateFlow<LinkState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var link: PrinterLink? = null
    private var readerJob: Job? = null
    private var reconnectJob: Job? = null
    private var manualDisconnect = false
    private val incoming = Channel<ByteArray>(Channel.CONFLATED)

    val isConnected get() = _state.value is LinkState.Connected

    /** Conexión manual: cancela una reconexión en curso y lo intenta de inmediato. */
    suspend fun connect(): Boolean {
        reconnectJob?.cancel()
        manualDisconnect = false
        return mutex.withLock { openLocked(LinkState.Connecting) }
    }

    /** Desconexión manual (sin reconexión automática). */
    suspend fun disconnect() {
        manualDisconnect = true
        reconnectJob?.cancel()
        mutex.withLock {
            closeLocked()
            _state.value = LinkState.Disconnected
        }
        log("Desconectado por el operador")
    }

    /**
     * Envía [data]. Si no hay enlace, intenta conectar una vez. Devuelve null si
     * la pila Bluetooth aceptó todos los bytes, o el mensaje de error.
     */
    suspend fun send(data: ByteArray): String? = mutex.withLock {
        if (link == null) {
            reconnectJob?.cancel()
            manualDisconnect = false
            if (!openLocked(LinkState.Connecting)) return@withLock "Impresora no conectada"
        }
        val l = link ?: return@withLock "Impresora no conectada"
        try {
            val start = System.currentTimeMillis()
            l.write(data)
            log("Envío: ${data.size} bytes aceptados en ${System.currentTimeMillis() - start} ms (no confirma impresión)")
            null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log("Envío: FALLÓ — ${e.javaClass.simpleName}: ${e.message}")
            closeLocked()
            _state.value = LinkState.Failed("Error al enviar: ${e.message ?: e.javaClass.simpleName}")
            scheduleReconnect()
            "Error al enviar: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** Envía [request] (p. ej. DLE EOT) y espera una respuesta. null = sin respuesta. */
    suspend fun query(request: ByteArray, timeoutMillis: Long = 1_500): ByteArray? = mutex.withLock {
        val l = link ?: return@withLock null
        while (incoming.tryReceive().isSuccess) { /* descartar datos viejos */ }
        try {
            l.write(request)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log("Consulta de estado: error al enviar — ${e.message}")
            return@withLock null
        }
        withTimeoutOrNull(timeoutMillis) { incoming.receive() }
    }

    private suspend fun openLocked(connectingState: LinkState): Boolean {
        closeLocked()
        _state.value = connectingState
        return try {
            val l = factory.open(log)
            link = l
            _state.value = LinkState.Connected(l.description)
            watch(l)
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log("Conexión: FALLÓ — ${e.message ?: e.javaClass.simpleName}")
            _state.value = LinkState.Failed(e.message ?: "No se pudo conectar")
            false
        }
    }

    private fun watch(l: PrinterLink) {
        readerJob = scope.launch {
            try {
                l.readUntilClosed { bytes -> incoming.trySend(bytes) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                log("Lectura: ${e.javaClass.simpleName}: ${e.message}")
            }
            // El enlace terminó. Si sigue siendo el actual y no fue manual, es una caída.
            val dropped = mutex.withLock {
                if (link === l) {
                    closeLocked(cancelReader = false)
                    _state.value = LinkState.Disconnected
                    true
                } else false
            }
            if (dropped && !manualDisconnect) {
                log("Enlace perdido: se intentará reconectar")
                scheduleReconnect()
            }
        }
    }

    private fun scheduleReconnect() {
        if (manualDisconnect || reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            for ((index, wait) in backoffMillis.withIndex()) {
                _state.value = LinkState.Reconnecting(index + 1, backoffMillis.size)
                delay(wait)
                val ok = mutex.withLock {
                    if (link != null) return@withLock true // alguien ya conectó
                    log("Reconexión ${index + 1}/${backoffMillis.size}")
                    openLocked(LinkState.Reconnecting(index + 1, backoffMillis.size))
                }
                if (ok) return@launch
            }
            _state.value = LinkState.Failed("No se pudo reconectar tras ${backoffMillis.size} intentos. Use «Reconectar».")
        }
    }

    private fun closeLocked(cancelReader: Boolean = true) {
        val l = link ?: return
        link = null
        if (cancelReader) readerJob?.cancel()
        readerJob = null
        runCatching { l.close() }
    }
}
