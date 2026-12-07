package com.estacionamiento.app.feature.shift

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.content.FileProvider
import com.estacionamiento.app.R
import com.estacionamiento.domain.cash.ReportRow
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Imagen compacta del reporte de cierre, con la marca. Dibuja las mismas filas que la
 * impresión ([com.estacionamiento.domain.cash.ShiftReportLayout]); si el reporte es
 * largo, la imagen crece hacia abajo (una sola imagen larga).
 */
object ShiftReportImage {
    const val WIDTH = 720
    private const val PAD = 40
    private const val CONTENT = WIDTH - 2 * PAD

    private val NAVY = Color.rgb(0x19, 0x23, 0x3E)
    private val BLUE = Color.rgb(0x1E, 0x3A, 0x72)
    private val BAND = Color.rgb(0xE8, 0xEE, 0xF8)
    private val GRAY = Color.rgb(0x4A, 0x55, 0x68)
    private val LINE = Color.rgb(0xC7, 0xD0, 0xE0)

    private fun paint(size: Float, color: Int, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private val title = paint(40f, NAVY, bold = true)
    private val subtitle = paint(28f, BLUE, bold = true)
    private val heading = paint(26f, BLUE, bold = true)
    private val label = paint(26f, NAVY)
    private val labelStrong = paint(27f, NAVY, bold = true)
    private val note = paint(22f, GRAY)

    /** Una instrucción de dibujo, ya ubicada. */
    private sealed interface Op {
        data class Text(val text: String, val paint: Paint, val x: Float, val baseline: Float, val align: Paint.Align) : Op
        data class Band(val top: Float, val bottom: Float) : Op
        data class Line(val y: Float) : Op
    }

    private fun wrap(text: String, p: Paint, width: Int): List<String> {
        val out = mutableListOf<String>()
        text.split('\n').forEach { paragraph ->
            var current = ""
            paragraph.split(' ').filter { it.isNotEmpty() }.forEach { word ->
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (p.measureText(candidate) <= width || current.isEmpty()) current = candidate
                else { out += current; current = word }
                // Una palabra más ancha que la línea se corta.
                while (p.measureText(current) > width && current.length > 1) {
                    val n = p.breakText(current, true, width.toFloat(), null).coerceAtLeast(1)
                    out += current.substring(0, n); current = current.substring(n)
                }
            }
            if (current.isNotEmpty()) out += current
        }
        return out
    }

    private fun layout(rows: List<ReportRow>, top: Float): Pair<List<Op>, Float> {
        val ops = mutableListOf<Op>()
        var y = top
        fun lines(text: String, p: Paint, align: Paint.Align, gap: Float = 8f) {
            val x = if (align == Paint.Align.CENTER) WIDTH / 2f else PAD.toFloat()
            wrap(text, p, CONTENT).forEach { y += p.textSize + gap; ops += Op.Text(it, p, x, y, align) }
        }
        rows.forEach { row ->
            when (row) {
                is ReportRow.Title -> lines(row.text, title, Paint.Align.CENTER)
                is ReportRow.Subtitle -> lines(row.text, subtitle, Paint.Align.CENTER)
                is ReportRow.Heading -> { y += 6f; lines(row.text, heading, Paint.Align.LEFT) }
                is ReportRow.Note -> lines(row.text, note, Paint.Align.LEFT, gap = 6f)
                ReportRow.Separator -> { y += 14f; ops += Op.Line(y); y += 4f }
                is ReportRow.Value -> {
                    val p = if (row.strong) labelStrong else label
                    val start = y
                    val bandIndex = ops.size
                    val valueWidth = p.measureText(row.value)
                    if (p.measureText(row.label) + 24f + valueWidth <= CONTENT) {
                        y += p.textSize + 10f
                        ops += Op.Text(row.label, p, PAD.toFloat(), y, Paint.Align.LEFT)
                        ops += Op.Text(row.value, p, (WIDTH - PAD).toFloat(), y, Paint.Align.RIGHT)
                    } else {
                        lines(row.label, p, Paint.Align.LEFT, gap = 10f)
                        y += p.textSize + 10f
                        ops += Op.Text(row.value, p, (WIDTH - PAD).toFloat(), y, Paint.Align.RIGHT)
                    }
                    if (row.strong) ops.add(bandIndex, Op.Band(start + 4f, y + 12f))
                }
            }
        }
        return ops to y
    }

    /** Dibuja el reporte. [logo] = true agrega el logo oficial arriba, sobre blanco. */
    fun render(context: Context, rows: List<ReportRow>, logo: Boolean = true): Bitmap {
        val logoBitmap = if (logo) BitmapFactory.decodeResource(context.resources, R.drawable.logo_marca) else null
        val logoHeight = logoBitmap?.takeIf { it.width > 0 }?.let { (360f * it.height / it.width) } ?: 0f
        val top = PAD + logoHeight + if (logoHeight > 0) 12f else 0f
        val (ops, bottom) = layout(rows, top)
        val height = (bottom + PAD).toInt().coerceAtLeast(PAD * 2)
        val bitmap = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        logoBitmap?.takeIf { logoHeight > 0 }?.let {
            val left = (WIDTH - 360) / 2f
            canvas.drawBitmap(it, Rect(0, 0, it.width, it.height), RectF(left, PAD.toFloat(), left + 360f, PAD + logoHeight), null)
        }
        val band = Paint().apply { color = BAND }
        val line = Paint().apply { color = LINE; strokeWidth = 2f }
        ops.forEach { op ->
            when (op) {
                is Op.Band -> canvas.drawRect(PAD - 12f, op.top, WIDTH - PAD + 12f, op.bottom, band)
                is Op.Line -> canvas.drawLine(PAD.toFloat(), op.y, (WIDTH - PAD).toFloat(), op.y, line)
                is Op.Text -> {
                    op.paint.textAlign = op.align
                    canvas.drawText(op.text, op.x, op.baseline, op.paint)
                }
            }
        }
        return bitmap
    }

    fun png(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use { out ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    }
}

/**
 * Archivo temporal para compartir el reporte. Vive en la caché de la app
 * (`cache/reportes`), se expone solo por FileProvider y se borra solo.
 */
object ShiftReportShare {
    private const val DIR = "reportes"
    /** Tiempo que se conserva un archivo compartido, para que la app elegida alcance a leerlo. */
    const val KEEP_MS = 30 * 60 * 1000L

    fun authority(context: Context) = "${context.packageName}.fileprovider"

    fun fileName(shortId: String) = "reporte_cierre_$shortId.png"

    fun writeTemp(context: Context, name: String, png: ByteArray): File {
        val dir = File(context.cacheDir, DIR).apply { mkdirs() }
        return File(dir, name).apply { writeBytes(png) }
    }

    /** Borra los archivos temporales más viejos que [maxAgeMs]. Devuelve cuántos borró. */
    fun cleanup(context: Context, now: Long = System.currentTimeMillis(), maxAgeMs: Long = KEEP_MS): Int =
        File(context.cacheDir, DIR).listFiles().orEmpty().count { it.isFile && now - it.lastModified() > maxAgeMs && it.delete() }

    /** Hoja de compartir de Android (WhatsApp u otra app la elige el usuario). */
    fun shareIntent(context: Context, file: File, subject: String): Intent {
        val uri = FileProvider.getUriForFile(context, authority(context), file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Compartir reporte").apply { addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }
}
