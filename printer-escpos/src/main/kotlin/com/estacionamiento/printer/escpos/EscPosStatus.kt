package com.estacionamiento.printer.escpos

/**
 * Interpretación de las respuestas DLE EOT según la norma ESC/POS.
 *
 * HIPÓTESIS: la MPT-II respondió 0x12 a DLE EOT 1 y 4 con la impresora en línea
 * y con papel (demo, commit d77f13a), lo que coincide con la norma (bits fijos
 * 1 y 4 a 1, el resto a 0). No se ha probado sin papel ni con la tapa abierta.
 * Una respuesta correcta NUNCA confirma que un ticket se haya impreso.
 */
enum class PaperStatus { OK, NEAR_END, OUT, UNKNOWN }

object EscPosStatus {
    /** Formato fijo de las respuestas de estado: bit 1 = 1, bit 4 = 1, bit 0 = 0, bit 7 = 0. */
    private fun isStatusByte(b: Int) = (b and 0x93) == 0x12

    /** DLE EOT 4 (sensor de papel): bits 2-3 = casi sin papel, bits 5-6 = sin papel. */
    fun paper(response: ByteArray): PaperStatus {
        val b = response.lastOrNull()?.toInt()?.and(0xFF) ?: return PaperStatus.UNKNOWN
        if (!isStatusByte(b)) return PaperStatus.UNKNOWN
        return when {
            b and 0x60 != 0 -> PaperStatus.OUT
            b and 0x0C != 0 -> PaperStatus.NEAR_END
            else -> PaperStatus.OK
        }
    }

    /** DLE EOT 1 (impresora): bit 3 = fuera de línea. null si la respuesta no es válida. */
    fun online(response: ByteArray): Boolean? {
        val b = response.lastOrNull()?.toInt()?.and(0xFF) ?: return null
        if (!isStatusByte(b)) return null
        return b and 0x08 == 0
    }
}
