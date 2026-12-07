package com.estacionamiento.core

import java.util.UUID

/**
 * Identificadores únicos generados en el dispositivo (UUID v4, aleatorio
 * criptográfico). Son la identidad de cada registro y operación en todas
 * partes: el teléfono, la cola de sincronización y el futuro servidor.
 */
object Uuids {
    private val FORMAT = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

    fun random(): String = UUID.randomUUID().toString()

    /** true si [value] es un UUID v4 en minúsculas, como los que genera [random]. */
    fun isValid(value: String): Boolean = FORMAT.matches(value)
}
