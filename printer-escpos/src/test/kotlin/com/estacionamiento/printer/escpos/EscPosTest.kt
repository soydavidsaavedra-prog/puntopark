package com.estacionamiento.printer.escpos

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pruebas portadas de `TicketFactoryTest` de mpt-ii-printer-demo. */
class EscPosTest {

    @Test
    fun nativeQrStoreLengthMatchesData() {
        val data = "HOLA".toByteArray()
        val cmd = EscPos.qrNative(data)
        val store = cmd.copyOfRange(16, 24)
        assertArrayEquals(byteArrayOf(0x1D, 0x28, 0x6B, 7, 0, 0x31, 0x50, 0x30), store)
        assertEquals(16 + 8 + data.size + 8, cmd.size)
        // No debe incluir la selección de modelo (fn 65), que deja un "2" impreso.
        assertFalse(cmd.toList().windowed(5).any { it == listOf<Byte>(0x1D, 0x28, 0x6B, 0x04, 0x00) })
    }

    @Test
    fun rasterHeaderAndSize() {
        val img = EscPos.rasterImage(10, 3) { x, _ -> x == 0 }
        assertArrayEquals(byteArrayOf(0x1D, 0x76, 0x30, 0x00, 2, 0, 3, 0), img.copyOfRange(0, 8))
        assertEquals(8 + 2 * 3, img.size)
        assertEquals(0x80.toByte(), img[8])
    }

    @Test
    fun qrRasterFitsPrintableWidthAndIsLarge() {
        val img = QrRaster.encode("EST1:ABCD2345")
        val bytesPerRow = (img[4].toInt() and 0xFF) or ((img[5].toInt() and 0xFF) shl 8)
        val height = (img[6].toInt() and 0xFF) or ((img[7].toInt() and 0xFF) shl 8)
        assertTrue(bytesPerRow * 8 <= EscPos.PRINT_WIDTH_DOTS)
        assertEquals(8 + bytesPerRow * height, img.size)
        // Un QR de ~29 módulos (versión 1 + margen 4) a escala 8 => 232 puntos (~29 mm).
        assertTrue("QR demasiado pequeño: $height", height >= 200)
    }

    @Test
    fun qrRasterKeepsWhiteMargin() {
        val img = QrRaster.encode("EST1:ABCD2345")
        val bytesPerRow = (img[4].toInt() and 0xFF) or ((img[5].toInt() and 0xFF) shl 8)
        // Las primeras filas son zona de silencio: todo blanco.
        val firstRow = img.copyOfRange(8, 8 + bytesPerRow)
        assertTrue(firstRow.all { it == 0.toByte() })
    }
}
