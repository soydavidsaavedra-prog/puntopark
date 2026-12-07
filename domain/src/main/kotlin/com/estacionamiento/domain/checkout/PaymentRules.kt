package com.estacionamiento.domain.checkout

import com.estacionamiento.core.Money

/**
 * Reglas del pago al cerrar una estancia. No hay manejo de vuelto: se registra
 * el importe cobrado, no el efectivo recibido.
 */
object PaymentRules {
    /** Devuelve un mensaje de error o null si el pago es aceptable. */
    fun validate(total: Money, alreadyPaid: Money, amount: Money, allowPendingBalance: Boolean): String? {
        val due = total - alreadyPaid
        return when {
            amount.isNegative -> "El importe no puede ser negativo"
            due.isNegative -> "La estancia ya tiene pagado más que el total: revise los pagos"
            amount > due -> "El importe supera lo adeudado"
            amount < due && !allowPendingBalance -> "Debe cobrarse el total: la configuración no permite saldo pendiente"
            else -> null
        }
    }
}
