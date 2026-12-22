package com.estacionamiento.printer.escpos

import java.io.ByteArrayOutputStream

/**
 * Comandos ESC/POS para la MPT-II.
 *
 * Copiado de `EscPos.kt` de mpt-ii-printer-demo (commit d77f13a). Verificados en
 * papel con la MPT-II: ESC @, ESC a, ESC E, GS !, ESC d, GS v 0 y GS ( k sin
 * selección de modelo. DLE EOT responde 0x12, pero su interpretación sigue
 * siendo una hipótesis y no confirma la impresión física.
 */
object EscPos {
    /** Ancho imprimible: 48 mm a 8 puntos/mm (203 dpi). */
    const val PRINT_WIDTH_DOTS = 384

    /** Caracteres por línea con la fuente A (12x24) en 48 mm (verificado: 32). */
    const val CHARS_PER_LINE = 32

    const val ALIGN_LEFT = 0
    const val ALIGN_CENTER = 1

    /** ESC @ : inicializa la impresora. */
    val INIT = byteArrayOf(0x1B, 0x40)

    val LF = byteArrayOf(0x0A)

    /**
     * Ceros que completan una imagen que quedó a medias. Tras un envío cortado la impresora
     * sigue esperando los puntos que faltan y toma como imagen el comienzo del ticket
     * siguiente, cuyo QR sale entonces como letras «ÿ» y «ð» (visto en papel el 20-12-2026).
     * Los ceros salen en blanco dentro de la imagen y fuera de ella no imprimen nada.
     * Alcanza para el QR más grande de [QrRaster]: 240 filas de ancho completo.
     */
    fun finishPendingImage() = ByteArray(PRINT_WIDTH_DOTS / 8 * QrRaster.TARGET_DOTS)

    /** ESC a n : alineación. */
    fun align(mode: Int) = byteArrayOf(0x1B, 0x61, mode.toByte())

    /** ESC E n : negrita. */
    fun bold(on: Boolean) = byteArrayOf(0x1B, 0x45, (if (on) 1 else 0).toByte())

    /** GS ! n : multiplicador de ancho/alto (1..8). */
    fun textSize(widthMul: Int, heightMul: Int): ByteArray {
        val w = (widthMul.coerceIn(1, 8) - 1) shl 4
        val h = heightMul.coerceIn(1, 8) - 1
        return byteArrayOf(0x1D, 0x21, (w or h).toByte())
    }

    /** ESC d n : avanza n líneas. */
    fun feedLines(n: Int) = byteArrayOf(0x1B, 0x64, n.coerceIn(0, 255).toByte())

    /** DLE EOT n : consulta de estado en tiempo real (n = 1 impresora, 4 papel). */
    fun statusRequest(n: Int) = byteArrayOf(0x10, 0x04, n.toByte())

    /**
     * QR nativo (GS ( k, modelo 2 por defecto). Verificado en la MPT-II, pero la
     * opción de producción es el QR raster ([QrRaster]), que no depende del firmware.
     */
    fun qrNative(data: ByteArray, moduleSize: Int = 6): ByteArray {
        val out = ByteArrayOutputStream()
        // Sin función 165 (selección de modelo): la MPT-II imprime un "2" suelto
        // con ella (verificado en papel). El modelo 2 es el valor por defecto.
        // Función 167: tamaño del módulo
        out.write(byteArrayOf(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x43, moduleSize.coerceIn(1, 16).toByte()))
        // Función 169: corrección de errores M
        out.write(byteArrayOf(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x45, 0x31))
        // Función 180: almacenar datos
        val len = data.size + 3
        out.write(byteArrayOf(0x1D, 0x28, 0x6B, (len and 0xFF).toByte(), ((len shr 8) and 0xFF).toByte(), 0x31, 0x50, 0x30))
        out.write(data)
        // Función 181: imprimir
        out.write(byteArrayOf(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x51, 0x30))
        return out.toByteArray()
    }

    /**
     * Imagen raster monocroma (GS v 0, modo normal). [isBlack] indica si el
     * punto (x, y) debe imprimirse.
     */
    fun rasterImage(width: Int, height: Int, isBlack: (x: Int, y: Int) -> Boolean): ByteArray {
        require(width in 1..PRINT_WIDTH_DOTS) { "Ancho fuera de rango: $width" }
        require(height in 1..0xFFFF) { "Alto fuera de rango: $height" }
        val bytesPerRow = (width + 7) / 8
        val out = ByteArrayOutputStream(8 + bytesPerRow * height)
        out.write(
            byteArrayOf(
                0x1D, 0x76, 0x30, 0x00,
                (bytesPerRow and 0xFF).toByte(), ((bytesPerRow shr 8) and 0xFF).toByte(),
                (height and 0xFF).toByte(), ((height shr 8) and 0xFF).toByte(),
            )
        )
        for (y in 0 until height) {
            for (bx in 0 until bytesPerRow) {
                var b = 0
                for (bit in 0 until 8) {
                    val x = bx * 8 + bit
                    if (x < width && isBlack(x, y)) b = b or (0x80 ushr bit)
                }
                out.write(b)
            }
        }
        return out.toByteArray()
    }
}
