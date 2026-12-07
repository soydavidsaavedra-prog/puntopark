package com.estacionamiento.domain.sync

import com.estacionamiento.domain.model.ChargeStatus
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.PaymentVerification
import com.estacionamiento.domain.model.StayStatus

/** Estado de verificación inicial de un pago y cambios permitidos. */
object PaymentVerificationRules {
    /** Lo único que el teléfono puede afirmar al registrar un pago. Nunca [PaymentVerification.VERIFIED]. */
    fun initialFor(kind: PaymentMethodKind): PaymentVerification = when (kind) {
        PaymentMethodKind.CASH -> PaymentVerification.CASH_RECEIVED
        PaymentMethodKind.ELECTRONIC -> PaymentVerification.DECLARED_UNVERIFIED
        PaymentMethodKind.UNSPECIFIED -> PaymentVerification.UNCLASSIFIED
    }

    /**
     * Cambios válidos cuando exista una verificación real (fases futuras):
     * declarado → verificado o discrepante; discrepante → verificado tras aclararse.
     * El efectivo y los pagos sin clasificar no cambian por esta vía.
     */
    fun canChange(from: PaymentVerification, to: PaymentVerification): Boolean = when (from) {
        PaymentVerification.DECLARED_UNVERIFIED -> to == PaymentVerification.VERIFIED || to == PaymentVerification.DISCREPANT
        PaymentVerification.DISCREPANT -> to == PaymentVerification.VERIFIED
        else -> false
    }
}

/** Estado del cobro derivado de la estancia: no se guarda, así no puede contradecir los importes. */
object ChargeStatusRules {
    fun of(status: StayStatus, totalMinor: Long?, paidMinor: Long): ChargeStatus = when (status) {
        StayStatus.VOIDED -> ChargeStatus.VOIDED
        StayStatus.ACTIVE -> ChargeStatus.NOT_CALCULATED
        StayStatus.CLOSED -> when {
            totalMinor == null -> ChargeStatus.NOT_CALCULATED
            totalMinor == 0L -> ChargeStatus.NO_CHARGE
            paidMinor >= totalMinor -> ChargeStatus.PAID
            else -> ChargeStatus.PARTIALLY_PAID
        }
    }
}
