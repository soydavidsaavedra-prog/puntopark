package com.estacionamiento.domain.code

/**
 * Contenido compacto del QR. Solo contiene un prefijo de tipo y el código
 * público: ni matrícula ni datos personales. La app recupera el resto de su
 * base de datos local.
 *
 * - Ticket de estancia: `EST1:ABCD2345`
 * - Ticket especial:    `ESP1:ABCD2345`
 */
sealed class ScannedCode {
    data class Stay(val code: String) : ScannedCode()
    data class Special(val code: String) : ScannedCode()

    /** Lectura que no corresponde a ningún formato de esta app. */
    data class Unknown(val raw: String) : ScannedCode()

    /** Formato reconocido pero carácter de control incorrecto (lectura o tecleo erróneo). */
    data class Invalid(val raw: String) : ScannedCode()
}

object QrPayload {
    private const val STAY_PREFIX = "EST1:"
    private const val SPECIAL_PREFIX = "ESP1:"

    fun forStay(code: String): String = STAY_PREFIX + code
    fun forSpecial(code: String): String = SPECIAL_PREFIX + code

    /**
     * Interpreta una lectura de QR o un código tecleado. Un código sin prefijo
     * se considera de estancia (es lo que el operador teclea del ticket).
     */
    fun parse(raw: String): ScannedCode {
        val text = raw.trim()
        val (prefixKind, body) = when {
            text.startsWith(STAY_PREFIX, ignoreCase = true) -> "stay" to text.substring(STAY_PREFIX.length)
            text.startsWith(SPECIAL_PREFIX, ignoreCase = true) -> "special" to text.substring(SPECIAL_PREFIX.length)
            text.contains(':') -> return ScannedCode.Unknown(raw)
            else -> "stay" to text
        }
        val code = PublicCode.normalize(body)
        if (code.length != PublicCode.LENGTH || !code.all { it in 'A'..'Z' || it in '0'..'9' }) {
            return ScannedCode.Unknown(raw)
        }
        if (!PublicCode.isValid(code)) return ScannedCode.Invalid(raw)
        return if (prefixKind == "special") ScannedCode.Special(code) else ScannedCode.Stay(code)
    }
}
