package com.estacionamiento.app.printer

import com.estacionamiento.core.AsciiText
import com.estacionamiento.domain.cash.ReportRow
import com.estacionamiento.printer.escpos.TicketLayout
import com.estacionamiento.printer.escpos.TicketLine

/**
 * Reporte de cierre en papel de 57 mm (32 columnas; 16 en doble ancho). Usa las
 * mismas filas que la imagen para compartir ([com.estacionamiento.domain.cash.ShiftReportLayout]).
 * Nada se recorta: si etiqueta y valor no caben en una línea, el valor va debajo, a la derecha.
 */
object ShiftReportPrint {
    private const val W = TicketLayout.WIDTH

    fun lines(rows: List<ReportRow>): List<TicketLine> = buildList {
        rows.forEach { row ->
            when (row) {
                is ReportRow.Title -> TicketLayout.wrapped(row.text, TicketLayout.BIG_WIDTH)
                    .forEach { add(TicketLine.Text(it, center = true, bold = true, big = true)) }
                is ReportRow.Subtitle -> TicketLayout.wrapped(row.text, W).forEach { add(TicketLine.Text(it, center = true, bold = true)) }
                is ReportRow.Heading -> TicketLayout.wrapped(row.text, W).forEach { add(TicketLine.Text(it, bold = true)) }
                is ReportRow.Note -> TicketLayout.wrapped(row.text, W).forEach { add(TicketLine.Text(it)) }
                is ReportRow.Value -> {
                    val label = AsciiText.transliterate(row.label)
                    val value = AsciiText.transliterate(row.value)
                    if (label.length + 1 + value.length <= W) {
                        add(TicketLine.Text(TicketLayout.twoColumns(label, value), bold = row.strong))
                    } else {
                        TicketLayout.wrapped(label, W).forEach { add(TicketLine.Text(it, bold = row.strong)) }
                        TicketLayout.wrapped(value, W).forEach { add(TicketLine.Text(it.padStart(W), bold = row.strong)) }
                    }
                }
                ReportRow.Separator -> add(TicketLine.Separator)
            }
        }
        add(TicketLine.Feed(4))
    }
}
