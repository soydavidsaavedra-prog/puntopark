// Generado por tools/cliente/aplicar.py desde cliente/cliente.json. No editar a mano.
package com.estacionamiento.domain.cliente

import com.estacionamiento.domain.model.PaymentMethodKind

/** Datos de este cliente: nombre, colores, tarifas iniciales y medios de pago. */
object Cliente {
    /** Nombre en tickets, reportes y pantallas. */
    const val NOMBRE = "PUNTO PARK"

    /** Colores de marca como 0xAARRGGBB. */
    const val COLOR_PRIMARIO = 0xFF00873AL
    const val COLOR_OSCURO = 0xFF0B3D22L

    /** Tarifas que crea «Cargar tarifas iniciales» (pesos chilenos, sin decimales). */
    const val BLOQUE_MINUTOS = 20
    const val PRECIO_GENERAL = 500L
    const val PRECIO_CAMION = 0L
    const val PRECIO_DIARIO = 0L

    /** Modalidades que usa este cliente (las que no, no se crean ni aparecen al registrar un ingreso). */
    const val USA_CAMION = false
    const val USA_DIARIO = false

    /** Tramos de la tarifa General: (hasta minutos, precio total). Vacío = solo bloques. */
    val TRAMOS: List<Pair<Int, Long>> = listOf(20 to 500L, 40 to 800L, 60 to 1500L)

    /** true = el envío al servidor está siempre activo y no se puede apagar en la app. */
    const val ENVIO_OBLIGATORIO = true

    /**
     * true = tarifas y medios de pago se cambian solo en el panel web (el dueño) y el teléfono
     * los descarga solo; en la app quedan de solo lectura.
     */
    const val CONFIG_DESDE_PANEL = true

    /** Medios de pago iniciales, en orden. */
    val MEDIOS_PAGO: List<Pair<String, PaymentMethodKind>> = listOf(
        "Efectivo" to PaymentMethodKind.CASH,
        "Débito" to PaymentMethodKind.ELECTRONIC,
    )
}
