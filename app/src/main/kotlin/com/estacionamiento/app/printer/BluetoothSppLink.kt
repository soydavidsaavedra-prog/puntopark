package com.estacionamiento.app.printer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Dispositivo ya emparejado en Ajustes de Android. La app nunca empareja ni escanea. */
data class PairedDevice(val name: String, val address: String, val looksLikeMptii: Boolean)

/**
 * Acceso a Bluetooth clásico. Solo usa dispositivos emparejados, por eso basta
 * BLUETOOTH_CONNECT (Android 12+) y no se pide ubicación ni BLUETOOTH_SCAN.
 */
class BluetoothAccess(private val context: Context) {
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    val isAvailable get() = adapter != null
    val isEnabled get() = adapter?.isEnabled == true

    fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun pairedDevices(): List<PairedDevice> {
        if (!hasConnectPermission()) return emptyList()
        return adapter?.bondedDevices.orEmpty()
            .map { d ->
                val name = runCatching { d.name }.getOrNull() ?: "(sin nombre)"
                PairedDevice(name, d.address, name.contains("MPT", ignoreCase = true))
            }
            .sortedWith(compareByDescending<PairedDevice> { it.looksLikeMptii }.thenBy { it.name })
    }

    @SuppressLint("MissingPermission")
    fun device(address: String): BluetoothDevice? =
        if (!hasConnectPermission()) null else runCatching { adapter?.getRemoteDevice(address) }.getOrNull()

    fun factory(addressProvider: suspend () -> String?): PrinterLinkFactory = PrinterLinkFactory { log ->
        if (!isAvailable) throw IOException("Este teléfono no tiene Bluetooth")
        if (!hasConnectPermission()) throw IOException("Falta el permiso «Dispositivos cercanos» (BLUETOOTH_CONNECT)")
        if (!isEnabled) throw IOException("El Bluetooth está desactivado")
        val address = addressProvider() ?: throw IOException("No hay impresora elegida: selecciónela en «Tickets e impresora»")
        val device = device(address) ?: throw IOException("Dispositivo $address no disponible")
        BluetoothSppLink.open(device, log)
    }
}

/**
 * Enlace RFCOMM/SPP. La lógica de conexión y envío procede de
 * `PrinterConnection.kt` de mpt-ii-printer-demo (commit d77f13a), verificada
 * con la MPT-II en el Samsung SM-A055M: primer intento correcto en ~300 ms.
 */
class BluetoothSppLink private constructor(
    private val socket: BluetoothSocket,
    override val description: String,
    private val log: (String) -> Unit,
) : PrinterLink {

    companion object {
        /** UUID estándar del perfil SPP. */
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val CHUNK_SIZE = 256
        private const val CHUNK_DELAY_MS = 20L

        @SuppressLint("MissingPermission")
        suspend fun open(device: BluetoothDevice, log: (String) -> Unit): BluetoothSppLink = withContext(Dispatchers.IO) {
            val name = runCatching { device.name }.getOrNull() ?: device.address
            val attempts: List<Pair<String, () -> BluetoothSocket>> = listOf(
                "RFCOMM seguro con UUID SPP" to { device.createRfcommSocketToServiceRecord(SPP_UUID) },
                "RFCOMM inseguro con UUID SPP" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
                "RFCOMM canal 1 (método oculto, reflexión)" to {
                    device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                        .invoke(device, 1) as BluetoothSocket
                },
            )
            val errors = mutableListOf<String>()
            attempts.forEachIndexed { index, (strategy, factory) ->
                var candidate: BluetoothSocket? = null
                val start = System.currentTimeMillis()
                try {
                    log("Conexión ${index + 1}/${attempts.size}: $strategy")
                    candidate = factory()
                    candidate.connect()
                    log("Conexión: CONECTADO a $name con \"$strategy\" en ${System.currentTimeMillis() - start} ms")
                    return@withContext BluetoothSppLink(candidate, "$name (${device.address})", log)
                } catch (e: Exception) {
                    val cause = describe(e)
                    errors += "$strategy: $cause"
                    log("Conexión ${index + 1}/${attempts.size}: FALLÓ tras ${System.currentTimeMillis() - start} ms — $cause")
                    runCatching { candidate?.close() }
                }
            }
            throw IOException("No se pudo conectar con $name. " + errors.lastOrNull().orEmpty())
        }

        private fun describe(e: Throwable): String {
            val root = if (e is java.lang.reflect.InvocationTargetException && e.cause != null) e.cause!! else e
            return "${root.javaClass.simpleName}: ${root.message ?: "(sin mensaje)"}"
        }
    }

    /** Escribe en bloques. Que write() termine solo significa que Android aceptó los bytes. */
    override suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
        val out = socket.outputStream
        var sent = 0
        while (sent < data.size) {
            val n = minOf(CHUNK_SIZE, data.size - sent)
            out.write(data, sent, n)
            out.flush()
            sent += n
            if (sent < data.size) delay(CHUNK_DELAY_MS)
        }
    }

    /** Lectura bloqueante: retorna cuando la impresora corta el enlace o se cierra el socket. */
    override suspend fun readUntilClosed(onBytes: (ByteArray) -> Unit) = withContext(Dispatchers.IO) {
        val input = socket.inputStream
        val buffer = ByteArray(64)
        try {
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) onBytes(buffer.copyOf(n))
            }
        } catch (e: IOException) {
            log("Enlace cerrado: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun close() {
        try {
            socket.close()
        } catch (e: IOException) {
            log("Error al cerrar el socket: ${e.message}")
        }
    }
}
