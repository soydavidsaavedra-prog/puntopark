package com.estacionamiento.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Iconos propios, dibujados con formas simples (24×24, relleno sólido) para no
 * añadir la librería extendida de iconos solo por estética. Se tiñen con `tint`.
 */
object AppIcons {
    private fun icon(name: String, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd, pathBuilder = block)
        }.build()

    private fun PathBuilder.rect(l: Float, t: Float, r: Float, b: Float) {
        moveTo(l, t); lineTo(r, t); lineTo(r, b); lineTo(l, b); close()
    }

    /** Auto de frente, como el del logo. */
    val Car: ImageVector by lazy {
        icon("Car") {
            moveTo(4f, 11f); lineTo(6.2f, 5.8f); quadTo(6.7f, 4.8f, 7.8f, 4.8f); lineTo(16.2f, 4.8f)
            quadTo(17.3f, 4.8f, 17.8f, 5.8f); lineTo(20f, 11f); lineTo(20f, 17.5f); lineTo(17.8f, 17.5f)
            lineTo(17.8f, 19.5f); lineTo(15.2f, 19.5f); lineTo(15.2f, 17.5f); lineTo(8.8f, 17.5f)
            lineTo(8.8f, 19.5f); lineTo(6.2f, 19.5f); lineTo(6.2f, 17.5f); lineTo(4f, 17.5f); close()
            moveTo(7f, 10.2f); lineTo(8.3f, 6.8f); lineTo(15.7f, 6.8f); lineTo(17f, 10.2f); close()
            rect(5.8f, 12.4f, 8.6f, 14.6f)
            rect(15.4f, 12.4f, 18.2f, 14.6f)
        }
    }

    /** Billete: tarifas, cobros y recaudación. */
    val Cash: ImageVector by lazy {
        icon("Cash") {
            rect(2f, 6f, 22f, 18f)
            rect(4f, 8f, 20f, 16f)
            rect(10f, 10f, 14f, 14f)
        }
    }

    val Qr: ImageVector by lazy {
        icon("Qr") {
            rect(3f, 3f, 10f, 10f); rect(5f, 5f, 8f, 8f)
            rect(14f, 3f, 21f, 10f); rect(16f, 5f, 19f, 8f)
            rect(3f, 14f, 10f, 21f); rect(5f, 16f, 8f, 19f)
            rect(14f, 14f, 16.5f, 16.5f); rect(18.5f, 14f, 21f, 16.5f)
            rect(16.5f, 16.5f, 18.5f, 18.5f); rect(14f, 18.5f, 16.5f, 21f); rect(18.5f, 18.5f, 21f, 21f)
        }
    }

    val Camera: ImageVector by lazy {
        icon("Camera") {
            moveTo(2f, 7f); lineTo(7f, 7f); lineTo(8.5f, 4.5f); lineTo(15.5f, 4.5f); lineTo(17f, 7f)
            lineTo(22f, 7f); lineTo(22f, 20f); lineTo(2f, 20f); close()
            rect(8f, 9.5f, 16f, 17.5f)
            rect(10f, 11.5f, 14f, 15.5f)
        }
    }

    val Printer: ImageVector by lazy {
        icon("Printer") {
            rect(6f, 3f, 18f, 8f)
            moveTo(2f, 9f); lineTo(22f, 9f); lineTo(22f, 17f); lineTo(18f, 17f); lineTo(18f, 21f)
            lineTo(6f, 21f); lineTo(6f, 17f); lineTo(2f, 17f); close()
            rect(8f, 14f, 16f, 19f)
        }
    }

    /** Barras: reportes. */
    val Chart: ImageVector by lazy {
        icon("Chart") {
            rect(4f, 12f, 8f, 20f)
            rect(10f, 6f, 14f, 20f)
            rect(16f, 9f, 20f, 20f)
        }
    }

    /** Ticket con muesca: convenios y tickets especiales. */
    val Ticket: ImageVector by lazy {
        icon("Ticket") {
            moveTo(2f, 6f); lineTo(22f, 6f); lineTo(22f, 10f); lineTo(20f, 12f); lineTo(22f, 14f)
            lineTo(22f, 18f); lineTo(2f, 18f); lineTo(2f, 14f); lineTo(4f, 12f); lineTo(2f, 10f); close()
            rect(9f, 9f, 15f, 10.5f)
            rect(9f, 13.5f, 15f, 15f)
        }
    }

    /** Caja con flecha hacia abajo: copia de seguridad. */
    val Backup: ImageVector by lazy {
        icon("Backup") {
            moveTo(10.5f, 3f); lineTo(13.5f, 3f); lineTo(13.5f, 10f); lineTo(17f, 10f); lineTo(12f, 15f)
            lineTo(7f, 10f); lineTo(10.5f, 10f); close()
            moveTo(3f, 14f); lineTo(5f, 14f); lineTo(5f, 19f); lineTo(19f, 19f); lineTo(19f, 14f)
            lineTo(21f, 14f); lineTo(21f, 21f); lineTo(3f, 21f); close()
        }
    }

    /** Antena con ondas: conexión y sincronización. */
    val Signal: ImageVector by lazy {
        icon("Signal") {
            rect(3f, 15f, 6f, 20f)
            rect(8f, 11f, 11f, 20f)
            rect(13f, 7f, 16f, 20f)
            rect(18f, 3f, 21f, 20f)
        }
    }

    /** Flecha entrando: registrar ingreso. */
    val EntryArrow: ImageVector by lazy {
        icon("EntryArrow") {
            moveTo(13f, 3f); lineTo(21f, 3f); lineTo(21f, 21f); lineTo(13f, 21f); lineTo(13f, 19f)
            lineTo(19f, 19f); lineTo(19f, 5f); lineTo(13f, 5f); close()
            moveTo(3f, 11f); lineTo(11f, 11f); lineTo(11f, 7.5f); lineTo(16f, 12f); lineTo(11f, 16.5f)
            lineTo(11f, 13f); lineTo(3f, 13f); close()
        }
    }

    /** Flecha saliendo: procesar salida. */
    val ExitArrow: ImageVector by lazy {
        icon("ExitArrow") {
            moveTo(3f, 3f); lineTo(11f, 3f); lineTo(11f, 5f); lineTo(5f, 5f); lineTo(5f, 19f)
            lineTo(11f, 19f); lineTo(11f, 21f); lineTo(3f, 21f); close()
            moveTo(8f, 11f); lineTo(16f, 11f); lineTo(16f, 7.5f); lineTo(21f, 12f); lineTo(16f, 16.5f)
            lineTo(16f, 13f); lineTo(8f, 13f); close()
        }
    }

    /** Camión de perfil: modalidad Camión. */
    val Truck: ImageVector by lazy {
        icon("Truck") {
            // Caja y cabina en una figura; la ventana es un hueco (par/impar); ruedas debajo, sin solaparse.
            moveTo(2f, 6f); lineTo(14f, 6f); lineTo(14f, 9f); lineTo(18.5f, 9f); lineTo(22f, 13f)
            lineTo(22f, 17f); lineTo(2f, 17f); close()
            rect(15.2f, 10.4f, 18.2f, 12.8f)
            rect(5f, 17f, 8.5f, 20.5f)
            rect(15.5f, 17f, 19f, 20.5f)
        }
    }

    /** Calendario: modalidad Ticket diario. */
    val Calendar: ImageVector by lazy {
        icon("Calendar") {
            moveTo(3f, 5f); lineTo(21f, 5f); lineTo(21f, 21f); lineTo(3f, 21f); close()
            rect(5f, 10f, 19f, 19f)
            rect(7f, 12f, 11f, 16f)
            rect(7f, 2.5f, 9f, 5f)
            rect(15f, 2.5f, 17f, 5f)
        }
    }
}
