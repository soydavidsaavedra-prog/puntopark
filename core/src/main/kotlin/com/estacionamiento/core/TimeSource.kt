package com.estacionamiento.core

/**
 * Fuente de tiempo inyectable. Todos los instantes se guardan como milisegundos
 * desde la época Unix (UTC); la zona horaria local solo se usa para mostrar.
 */
fun interface TimeSource {
    fun nowMillis(): Long

    companion object {
        val SYSTEM = TimeSource { System.currentTimeMillis() }
    }
}
