package com.estacionamiento.domain.plate

/**
 * Normalización de matrículas para buscar y comparar. No impone un formato de
 * país (no está definido): solo letras A-Z y dígitos, en mayúsculas. La lectura
 * original se guarda aparte para auditoría.
 */
object Plate {
    const val MIN_LENGTH = 2
    const val MAX_LENGTH = 10

    fun normalize(input: String): String {
        val upper = input.uppercase()
            .replace('Á', 'A').replace('É', 'E').replace('Í', 'I')
            .replace('Ó', 'O').replace('Ú', 'U').replace('Ü', 'U').replace('Ñ', 'N')
        return upper.filter { it in 'A'..'Z' || it in '0'..'9' }
    }

    fun validate(normalized: String): String? = when {
        normalized.length < MIN_LENGTH -> "La matrícula debe tener al menos $MIN_LENGTH caracteres"
        normalized.length > MAX_LENGTH -> "La matrícula no puede superar $MAX_LENGTH caracteres"
        else -> null
    }
}
