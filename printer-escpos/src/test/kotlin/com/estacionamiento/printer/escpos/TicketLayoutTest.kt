package com.estacionamiento.printer.escpos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketLayoutTest {
    private val entry = EntryTicketData(
        parkingName = "Estacionamiento Plaza Ñuñoa Centro",
        codeDisplay = "ABCD-2345",
        qrPayload = "EST1:ABCD2345",
        plate = "AB1234",
        entryAt = "17/10/2026 14:05",
        tariffName = "Tarifa con nombre bastante largo",
        tariffDescription = "CLP 1.200 cada 1 h 00 min, fraccion 15 min",
        copyNumber = 1,
        printedAt = "17/10/2026 14:05",
    )

    private fun texts(lines: List<TicketLine>) = lines.filterIsInstance<TicketLine.Text>()

    @Test
    fun everyLineFitsPrintableWidth() {
        texts(TicketLayout.entryLines(entry)).forEach { t ->
            val max = if (t.big) TicketLayout.BIG_WIDTH else TicketLayout.WIDTH
            assertTrue("Línea de ${t.text.length} > $max: '${t.text}'", t.text.length <= max)
            assertTrue("No ASCII: ${t.text}", t.text.all { it.code in 0x20..0x7E })
        }
    }

    @Test
    fun entryTicketContainsCodePlateAndRasterQr() {
        val lines = TicketLayout.entryLines(entry)
        assertTrue(texts(lines).any { it.text == "ABCD-2345" && it.big })
        assertTrue(texts(lines).any { it.text.contains("AB1234") })
        assertEquals("EST1:ABCD2345", lines.filterIsInstance<TicketLine.Qr>().single().payload)
        assertFalse(texts(lines).any { it.text.contains("REIMPRESION") })
        val bytes = TicketLayout.encode(lines)
        // Contiene la cabecera GS v 0 del QR raster y empieza por ESC @.
        assertTrue(bytes.toList().windowed(4).any { it == listOf<Byte>(0x1D, 0x76, 0x30, 0x00) })
        assertEquals(0x1B.toByte(), bytes[0]); assertEquals(0x40.toByte(), bytes[1])
    }

    @Test
    fun plateIsPrintedBigOnBothDocuments() {
        assertTrue(texts(TicketLayout.entryLines(entry)).any { it.text == "AB1234" && it.big && it.center })
        val d = ExitReceiptData(
            parkingName = "P", codeDisplay = "ABCD-2345", plate = "AB1234", entryAt = "e", exitAt = "s",
            breakdown = emptyList(), paid = "CLP 0", method = null, balance = null, printedAt = "p",
        )
        assertTrue(texts(TicketLayout.exitLines(d)).any { it.text == "AB1234" && it.big })
        // Una patente larga se corta en líneas que caben en letra doble.
        TicketLayout.plateLines("ABCDEFGHIJKLMNOPQRS").filterIsInstance<TicketLine.Text>().forEach {
            assertTrue(it.text.length <= TicketLayout.BIG_WIDTH)
        }
    }

    @Test
    fun reprintIsMarkedAndKeepsSameCode() {
        val copy = TicketLayout.entryLines(entry.copy(copyNumber = 2))
        assertTrue(texts(copy).any { it.text.contains("REIMPRESION - COPIA 2") })
        assertEquals("EST1:ABCD2345", copy.filterIsInstance<TicketLine.Qr>().single().payload)
    }

    @Test
    fun exitReceiptFitsAndShowsBalanceOnlyWhenPresent() {
        val d = ExitReceiptData(
            parkingName = "P", codeDisplay = "ABCD-2345", plate = "AB1234",
            entryAt = "17/10/2026 14:05", exitAt = "17/10/2026 15:06",
            breakdown = listOf("Tiempo: 1 h 01 min", "Tarifa: X", "Cobrado: 1 h 15 min", "Importe: CLP 1.500", "TOTAL: CLP 1.500"),
            paid = "CLP 1.500", method = "Efectivo", balance = null, printedAt = "17/10/2026 15:06",
        )
        val lines = texts(TicketLayout.exitLines(d))
        lines.forEach { assertTrue(it.text, it.text.length <= (if (it.big) 16 else 32)) }
        assertFalse(lines.any { it.text.startsWith("Saldo") })
        assertTrue(texts(TicketLayout.exitLines(d.copy(balance = "CLP 500"))).any { it.text.startsWith("Saldo pendiente") })
    }

    @Test
    fun wrappingAndColumns() {
        assertEquals(listOf("Conserve este", "ticket"), TicketLayout.wrapped("Conserve este ticket", 13))
        assertEquals(listOf("ABCDEFGHIJ", "KL"), TicketLayout.wrapped("ABCDEFGHIJKL", 10))
        assertEquals(32, TicketLayout.twoColumns("Matricula:", "AB1234").length)
        assertEquals(32, TicketLayout.twoColumns("Etiqueta muy larga:", "valor tambien muy largo").length)
    }

    @Test
    fun statusParsing() {
        // 0x12: respuesta observada en la MPT-II en línea y con papel.
        assertEquals(PaperStatus.OK, EscPosStatus.paper(byteArrayOf(0x12)))
        assertEquals(true, EscPosStatus.online(byteArrayOf(0x12)))
        assertEquals(PaperStatus.NEAR_END, EscPosStatus.paper(byteArrayOf(0x1E)))
        assertEquals(PaperStatus.OUT, EscPosStatus.paper(byteArrayOf(0x72)))
        assertEquals(false, EscPosStatus.online(byteArrayOf(0x1A)))
        assertEquals(PaperStatus.UNKNOWN, EscPosStatus.paper(byteArrayOf()))
        assertEquals(PaperStatus.UNKNOWN, EscPosStatus.paper(byteArrayOf(0x41)))
        assertNull(EscPosStatus.online(byteArrayOf()))
    }

    @Test
    fun graceIsPrintedOnEntryAndExitWhenPresent() {
        assertFalse(texts(TicketLayout.entryLines(entry)).any { it.text.contains("Cortesia") })
        val withGrace = entry.copy(grace = "Cortesia: 10 min sin costo")
        assertTrue(texts(TicketLayout.entryLines(withGrace)).any { it.text == "Cortesia: 10 min sin costo" })
        val d = ExitReceiptData(
            parkingName = "P", codeDisplay = "ABCD-2345", plate = "AB1234", entryAt = "e", exitAt = "s",
            breakdown = emptyList(), paid = "CLP 0", method = null, balance = null, printedAt = "p",
            grace = "Cortesia: 10 min (se descuentan)",
        )
        assertTrue(texts(TicketLayout.exitLines(d)).any { it.text == "Cortesia: 10 min (se descuentan)" })
        assertFalse(texts(TicketLayout.exitLines(d.copy(grace = null))).any { it.text.contains("Cortesia") })
    }

    /** Impresora mínima: devuelve lo que saldría como texto; las imágenes consumen sus bytes. */
    private fun printedText(bytes: ByteArray): String {
        val out = StringBuilder()
        var i = 0
        fun next() = if (i < bytes.size) bytes[i++].toInt() and 0xFF else 0
        while (i < bytes.size) {
            when (val b = next()) {
                0x1B -> if (next() != 0x40) next()
                0x1D -> if (next() == 0x76) {
                    next(); next()
                    val perRow = next() + next() * 256
                    val rows = next() + next() * 256
                    i += perRow * rows
                } else next()
                else -> if (b >= 0x20 || b == 0x0A) out.append(b.toChar())
            }
        }
        return out.toString()
    }

    @Test
    fun ticketAfterACutOneIsCleanOnlyWhenThePendingImageIsFinished() {
        val ticket = TicketLayout.encode(TicketLayout.entryLines(entry))
        val good = printedText(ticket)
        assertFalse(good.any { it.code >= 0x80 })
        // Sin limpiar: el QR del segundo ticket sale como letras (la falla vista en papel).
        val cutInQr = ticket.copyOf(8192)
        assertTrue(printedText(cutInQr + ticket).any { it.code >= 0x80 })
        for (cut in 0..ticket.size) {
            val text = printedText(ticket.copyOf(cut) + EscPos.finishPendingImage() + ticket)
            assertTrue("corte en $cut", text.endsWith(good))
            assertFalse("corte en $cut", text.any { it.code >= 0x80 })
        }
    }
}
