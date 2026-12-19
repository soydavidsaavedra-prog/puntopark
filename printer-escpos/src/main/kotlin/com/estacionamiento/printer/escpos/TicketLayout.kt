package com.estacionamiento.printer.escpos

import com.estacionamiento.core.AsciiText
import java.io.ByteArrayOutputStream

/** Datos del ticket de entrada, ya formateados como texto por la app. */
data class EntryTicketData(
    val parkingName: String,
    val codeDisplay: String,
    val qrPayload: String,
    val plate: String,
    val entryAt: String,
    val tariffName: String,
    val tariffDescription: String,
    /** 1 = original; >1 = reimpresión. */
    val copyNumber: Int,
    val printedAt: String,
    /** Minutos de cortesía de la tarifa ya formateados; null si no tiene. */
    val grace: String? = null,
)

data class ExitReceiptData(
    val parkingName: String,
    val codeDisplay: String,
    val plate: String,
    val entryAt: String,
    val exitAt: String,
    val breakdown: List<String>,
    val paid: String,
    val method: String?,
    val balance: String?,
    val printedAt: String,
    /** Minutos de cortesía de la tarifa ya formateados; null si no tiene. */
    val grace: String? = null,
)

/** Una línea del ticket antes de convertirse en bytes. */
sealed class TicketLine {
    data class Text(val text: String, val center: Boolean = false, val bold: Boolean = false, val big: Boolean = false) : TicketLine()
    data object Separator : TicketLine()
    data class Qr(val payload: String) : TicketLine()
    data class Feed(val lines: Int) : TicketLine()
}

/**
 * Tickets de 57 mm (384 puntos, 32 caracteres por línea con fuente normal; 16
 * con doble ancho). Todo el texto pasa por [AsciiText]: la MPT-II solo se ha
 * validado sin acentos. El QR se imprime como imagen raster (GS v 0).
 */
object TicketLayout {
    const val WIDTH = EscPos.CHARS_PER_LINE
    const val BIG_WIDTH = WIDTH / 2

    fun entryLines(d: EntryTicketData): List<TicketLine> = buildList {
        addAll(wrapped(d.parkingName, BIG_WIDTH).map { TicketLine.Text(it, center = true, bold = true, big = true) })
        add(TicketLine.Text("TICKET DE ESTACIONAMIENTO", center = true))
        if (d.copyNumber > 1) add(TicketLine.Text("REIMPRESION - COPIA ${d.copyNumber}", center = true, bold = true))
        add(TicketLine.Separator)
        add(TicketLine.Text(d.codeDisplay, center = true, bold = true, big = true))
        add(TicketLine.Feed(1))
        add(TicketLine.Qr(d.qrPayload))
        add(TicketLine.Feed(1))
        addAll(plateLines(d.plate))
        add(TicketLine.Text(twoColumns("Entrada:", d.entryAt)))
        addAll(wrapped("Tarifa: ${d.tariffName}", WIDTH).map { TicketLine.Text(it) })
        addAll(wrapped(d.tariffDescription, WIDTH).map { TicketLine.Text(it) })
        d.grace?.let { g -> addAll(wrapped(g, WIDTH).map { TicketLine.Text(it, bold = true) }) }
        add(TicketLine.Separator)
        addAll(wrapped("Conserve este ticket. Presentelo al salir.", WIDTH).map { TicketLine.Text(it, center = true) })
        if (d.copyNumber > 1) add(TicketLine.Text("Impreso: ${d.printedAt}", center = true))
        add(TicketLine.Feed(4))
    }

    fun exitLines(d: ExitReceiptData): List<TicketLine> = buildList {
        addAll(wrapped(d.parkingName, BIG_WIDTH).map { TicketLine.Text(it, center = true, bold = true, big = true) })
        add(TicketLine.Text("COMPROBANTE DE PAGO", center = true, bold = true))
        add(TicketLine.Separator)
        add(TicketLine.Text(twoColumns("Codigo:", d.codeDisplay)))
        addAll(plateLines(d.plate))
        add(TicketLine.Text(twoColumns("Entrada:", d.entryAt)))
        add(TicketLine.Text(twoColumns("Salida:", d.exitAt)))
        d.grace?.let { g -> addAll(wrapped(g, WIDTH).map { TicketLine.Text(it) }) }
        add(TicketLine.Separator)
        d.breakdown.forEach { line ->
            val bold = line.startsWith("TOTAL")
            wrapped(line, WIDTH).forEach { add(TicketLine.Text(it, bold = bold)) }
        }
        add(TicketLine.Separator)
        add(TicketLine.Text(twoColumns("Pagado:", d.paid), bold = true))
        d.method?.let { add(TicketLine.Text(twoColumns("Metodo:", it))) }
        d.balance?.let { add(TicketLine.Text(twoColumns("Saldo pendiente:", it), bold = true)) }
        add(TicketLine.Text("Impreso: ${d.printedAt}", center = true))
        add(TicketLine.Feed(4))
    }

    fun testLines(parkingName: String, printedAt: String, id: String): List<TicketLine> = buildList {
        add(TicketLine.Text("PRUEBA DE IMPRESORA", center = true, bold = true))
        addAll(wrapped(parkingName, WIDTH).map { TicketLine.Text(it, center = true) })
        add(TicketLine.Separator)
        add(TicketLine.Text("12345678901234567890123456789012"))
        add(TicketLine.Text(twoColumns("Fecha:", printedAt)))
        add(TicketLine.Text(twoColumns("ID:", id), bold = true))
        add(TicketLine.Qr("PRUEBA:$id"))
        add(TicketLine.Text("Si lee esto, la impresora funciona", center = true))
        add(TicketLine.Feed(4))
    }

    /** Patente en letra doble (ancho y alto) y centrada, para leerla de lejos. */
    fun plateLines(plate: String): List<TicketLine> = buildList {
        add(TicketLine.Text("PATENTE", center = true))
        addAll(wrapped(plate, BIG_WIDTH).map { TicketLine.Text(it, center = true, bold = true, big = true) })
    }

    /** Convierte las líneas en bytes ESC/POS (comandos verificados en la MPT-II). */
    fun encode(lines: List<TicketLine>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(EscPos.INIT)
        for (line in lines) {
            when (line) {
                is TicketLine.Text -> {
                    out.write(EscPos.align(if (line.center) EscPos.ALIGN_CENTER else EscPos.ALIGN_LEFT))
                    if (line.bold) out.write(EscPos.bold(true))
                    if (line.big) out.write(EscPos.textSize(2, 2))
                    out.write(AsciiText.bytes(line.text))
                    out.write(EscPos.LF)
                    if (line.big) out.write(EscPos.textSize(1, 1))
                    if (line.bold) out.write(EscPos.bold(false))
                }
                TicketLine.Separator -> {
                    out.write(EscPos.align(EscPos.ALIGN_LEFT))
                    out.write(AsciiText.bytes("-".repeat(WIDTH)))
                    out.write(EscPos.LF)
                }
                is TicketLine.Qr -> {
                    out.write(EscPos.align(EscPos.ALIGN_LEFT)) // QrRaster ya centra la imagen
                    out.write(QrRaster.encode(line.payload))
                }
                is TicketLine.Feed -> out.write(EscPos.feedLines(line.lines))
            }
        }
        out.write(EscPos.align(EscPos.ALIGN_LEFT))
        return out.toByteArray()
    }

    /** Ajusta un texto a [width] columnas sin cortar palabras salvo que no quepan. */
    fun wrapped(text: String, width: Int): List<String> {
        val clean = AsciiText.transliterate(text).replace('\n', ' ').trim()
        if (clean.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        for (word in clean.split(Regex(" +"))) {
            var w = word
            while (w.length > width) {
                if (current.isNotEmpty()) { lines += current.toString(); current = StringBuilder() }
                lines += w.substring(0, width)
                w = w.substring(width)
            }
            if (current.isEmpty()) current.append(w)
            else if (current.length + 1 + w.length <= width) current.append(' ').append(w)
            else { lines += current.toString(); current = StringBuilder(w) }
        }
        if (current.isNotEmpty()) lines += current.toString()
        return lines
    }

    /** "Etiqueta:        valor" en una línea; si no cabe, el valor se recorta. */
    fun twoColumns(left: String, right: String, width: Int = WIDTH): String {
        val l = AsciiText.transliterate(left)
        val r = AsciiText.transliterate(right)
        val space = width - l.length - r.length
        return if (space >= 1) l + " ".repeat(space) + r else (l + " " + r).take(width)
    }
}
