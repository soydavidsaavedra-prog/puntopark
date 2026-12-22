package com.estacionamiento.printer.escpos

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * QR como imagen raster GS v 0: opción de producción.
 *
 * Basado en `TicketFactory.qrRaster` de mpt-ii-printer-demo (verificado en papel
 * con 240 puntos objetivo y margen de 2 módulos). Aquí el margen blanco por
 * defecto es de 4 módulos (la zona de silencio que pide la norma QR) para
 * facilitar la lectura con la cámara.
 */
object QrRaster {
    const val TARGET_DOTS = 240

    fun encode(payload: String, targetDots: Int = TARGET_DOTS, marginModules: Int = 4): ByteArray {
        val matrix = QrMatrix.encode(payload, marginModules)
        val modules = matrix.size
        val scale = (targetDots / modules).coerceIn(1, 10)
        val size = modules * scale
        require(size <= EscPos.PRINT_WIDTH_DOTS) { "QR demasiado grande: $size puntos" }
        val left = ((EscPos.PRINT_WIDTH_DOTS - size) / 2).coerceAtLeast(0)
        return EscPos.rasterImage(left + size, size) { x, y ->
            x >= left && matrix.isBlack((x - left) / scale, y / scale)
        }
    }
}

/** Matriz cuadrada de módulos QR (incluida la zona de silencio), sin dependencias de Android. */
class QrMatrix private constructor(val size: Int, private val bits: BooleanArray) {
    fun isBlack(x: Int, y: Int): Boolean = bits[y * size + x]

    companion object {
        fun encode(payload: String, marginModules: Int = 4): QrMatrix {
            val hints = mapOf(
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.MARGIN to marginModules,
            )
            // Tamaño 0 => matriz mínima, un píxel por módulo.
            val m = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0, hints)
            require(m.width == m.height)
            val bits = BooleanArray(m.width * m.height) { i -> m.get(i % m.width, i / m.width) }
            return QrMatrix(m.width, bits)
        }
    }
}
