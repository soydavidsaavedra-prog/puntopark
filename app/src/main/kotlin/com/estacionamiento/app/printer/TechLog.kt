package com.estacionamiento.app.printer

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** Registro técnico en memoria (últimas [capacity] líneas) para diagnosticar la impresora. */
class TechLog(private val capacity: Int = 300) {
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines

    fun add(message: String) {
        val line = "${LocalTime.now().format(FORMAT)} $message"
        runCatching { Log.i("Impresora", message) }
        _lines.update { (it + line).takeLast(capacity) }
    }

    private companion object {
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    }
}
