// Generado por tools/cliente/aplicar.py desde cliente/cliente.json. No editar a mano.
package com.estacionamiento.domain.cliente

import com.estacionamiento.domain.model.PaymentMethodKind

/** Datos de este cliente: nombre, colores, tarifas iniciales y medios de pago. */
object Cliente {
    /** Nombre en tickets, reportes y pantallas. */
    const val NOMBRE = "MI ESTACIONAMIENTO"

    /** Colores de marca como 0xAARRGGBB. */
    const val COLOR_PRIMARIO = 0xFF1E3A72L
    const val COLOR_OSCURO = 0xFF19233EL

    /** Tarifas que crea «Cargar tarifas iniciales» (pesos chilenos, sin decimales). */
    const val BLOQUE_MINUTOS = 30
    const val PRECIO_GENERAL = 900L
    const val PRECIO_CAMION = 1500L
    const val PRECIO_DIARIO = 4000L

    /** Medios de pago iniciales, en orden. */
    val MEDIOS_PAGO: List<Pair<String, PaymentMethodKind>> = listOf(
        "Efectivo" to PaymentMethodKind.CASH,
        "Tarjeta" to PaymentMethodKind.ELECTRONIC,
    )
}
