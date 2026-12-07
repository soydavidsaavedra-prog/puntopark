package com.estacionamiento.domain.plate

/**
 * Extrae posibles matrículas del texto reconocido por OCR. No conoce el
 * formato del país, así que solo filtra lo plausible (4–8 caracteres con letras
 * y dígitos) y el operador elige o corrige siempre el resultado.
 */
object PlateCandidates {
    const val MIN = 4
    const val MAX = 8

    /** [lines]: líneas de texto de un fotograma, en orden de lectura. */
    fun fromLines(lines: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (line in lines) {
            val tokens = line.split(Regex("[\\s]+")).map(Plate::normalize).filter { it.isNotEmpty() }
            // Línea completa (p. ej. "AB-CD 12" -> "ABCD12") y cada palabra suelta.
            consider(tokens.joinToString(""), out)
            tokens.forEach { consider(it, out) }
            // Pares de palabras consecutivas ("AB12" + "34").
            tokens.zipWithNext { a, b -> consider(a + b, out) }
        }
        return out.toList()
    }

    private fun consider(candidate: String, out: MutableSet<String>) {
        if (candidate.length in MIN..MAX && candidate.any { it.isLetter() } && candidate.any { it.isDigit() }) {
            out += candidate
        }
    }
}

/** Acumula lecturas de varios fotogramas: un candidato estable aparece repetido. */
class PlateVotes(private val maxCandidates: Int = 4) {
    private val counts = LinkedHashMap<String, Int>()

    fun add(candidates: List<String>) {
        candidates.forEach { counts[it] = (counts[it] ?: 0) + 1 }
    }

    /** Candidatos ordenados por número de fotogramas en que aparecieron. */
    fun ranking(): List<String> = counts.entries.sortedByDescending { it.value }.take(maxCandidates).map { it.key }

    /** Fotogramas en que apareció el candidato más repetido (0 si no hay). */
    fun leaderVotes(): Int = counts.values.maxOrNull() ?: 0

    fun clear() = counts.clear()
}
