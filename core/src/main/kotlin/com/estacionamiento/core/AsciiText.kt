package com.estacionamiento.core

import java.text.Normalizer

/**
 * Transliteración controlada a ASCII imprimible (0x20..0x7E).
 *
 * La MPT-II solo se ha validado con texto sin acentos (ver mpt-ii-printer-demo),
 * así que todo texto que va al papel pasa por aquí. Basado en `TicketFactory.ascii`
 * de la demo, con sustituciones explícitas para signos frecuentes en español.
 */
object AsciiText {
    private val replacements = mapOf(
        'ñ' to "n", 'Ñ' to "N", '¿' to "", '¡' to "", 'º' to "o", 'ª' to "a",
        '€' to "EUR", '“' to "\"", '”' to "\"", '‘' to "'", '’' to "'",
        '–' to "-", '—' to "-", '…' to "...", '·' to ".", '\t' to " ",
    )

    fun transliterate(text: String): String {
        val replaced = buildString(text.length) {
            for (c in text) append(replacements[c] ?: c.toString())
        }
        val noMarks = Normalizer.normalize(replaced, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        return noMarks.map { c -> if (c == '\n' || c.code in 0x20..0x7E) c else '?' }.joinToString("")
    }

    fun bytes(text: String): ByteArray = transliterate(text).toByteArray(Charsets.US_ASCII)
}
