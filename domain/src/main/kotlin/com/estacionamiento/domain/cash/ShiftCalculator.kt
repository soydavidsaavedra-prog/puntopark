package com.estacionamiento.domain.cash

import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.PaymentMethodKind

/** Un pago registrado durante el turno. */
data class ShiftPayment(val amount: Money, val methodName: String, val kind: PaymentMethodKind, val voided: Boolean)

/**
 * Estado de un movimiento de caja frente a la supervisión. Misma regla que el servidor
 * (`app.cash_movement_state_rows`, propuesta P19): aprobar no es ejecutar, y solo lo
 * [CONFIRMED] cuenta como efectivo que entró o salió.
 */
enum class MoveState {
    /** Ingreso o ajuste; retiro o gasto de supervisora o dueño; o aprobado y ejecutado. */
    CONFIRMED,

    /** Retiro o gasto de un empleado que nadie revisó todavía. */
    PENDING_REVIEW,

    /** Aprobado, pero nadie confirmó que el dinero salió. */
    APPROVED_PENDING_EXECUTION,

    /** No aprobado (o rechazado por el servidor): se conserva con importe y motivo, sin descontar a nadie. */
    REJECTED,
}

/** Movimiento manual de caja. [amount] es positivo salvo en ajustes, que llevan signo. */
data class CashMove(val type: CashMovementType, val amount: Money, val state: MoveState = MoveState.CONFIRMED)

object MoveStates {
    /**
     * Estado de un movimiento con lo que el teléfono sabe. Un retiro o gasto solo es efectivo
     * que salió con su ejecución confirmada en el panel, también si lo registró la
     * supervisora o el dueño (reglas del dueño del 28-10-2026).
     * - [registeredByStaff]: si lo registró supervisora o dueño; null en movimientos anteriores
     *   a esta versión.
     * - [serverResult]: ACCEPTED, CONFLICT o REJECTED; null si el servidor aún no respondió.
     * - [reviewDecision] y [executed]: lo último que informó `my_operation_reviews`.
     */
    fun resolve(
        type: CashMovementType,
        registeredByStaff: Boolean?,
        serverResult: String?,
        reviewDecision: String?,
        executed: Boolean,
    ): MoveState = when {
        type != CashMovementType.WITHDRAWAL && type != CashMovementType.EXPENSE -> MoveState.CONFIRMED
        serverResult == "REJECTED" -> MoveState.REJECTED
        reviewDecision == "REJECTED" -> MoveState.REJECTED
        executed -> MoveState.CONFIRMED
        // Autorizado (aprobado, o registrado por el personal) pero sin ejecución confirmada.
        reviewDecision == "APPROVED" || serverResult == "ACCEPTED" -> MoveState.APPROVED_PENDING_EXECUTION
        serverResult == "CONFLICT" -> MoveState.PENDING_REVIEW
        // Sin respuesta del servidor: lo mismo que decidirá al recibirlo.
        registeredByStaff == true -> MoveState.APPROVED_PENDING_EXECUTION
        else -> MoveState.PENDING_REVIEW
    }
}

data class ShiftSummary(
    val openingFloat: Money,
    val paymentCount: Int,
    val cashSales: Money,
    val electronicSales: Money,
    /** Pagos con métodos sin clasificar: no se suman al efectivo esperado. */
    val unclassifiedSales: Money,
    val voidedCount: Int,
    val voidedAmount: Money,
    val deposits: Money,
    /** Retiros confirmados (ver [MoveState]). */
    val withdrawals: Money,
    val adjustments: Money,
    /** Gastos confirmados, pagados con el efectivo del cajón; separados de los retiros. */
    val expenses: Money,
    /** Fondo inicial + ventas en efectivo + ingresos − retiros y gastos confirmados ± ajustes. */
    val expectedCash: Money,
    /** Total vigente por método, en el orden en que aparecieron. */
    val byMethod: Map<String, Money>,
    /** Retiros y gastos sin revisar: no alteran [expectedCash]. */
    val pendingReview: Money = Money.ZERO,
    /** Aprobados sin ejecución confirmada: no alteran [expectedCash]. */
    val approvedPendingExecution: Money = Money.ZERO,
    /** No aprobados: se muestran con su importe y no alteran [expectedCash]. */
    val rejected: Money = Money.ZERO,
) {
    /** Salidas registradas que aún no cuentan como efectivo que salió. */
    val unconfirmedOut: Money get() = pendingReview + approvedPendingExecution + rejected
}

/**
 * Cuadratura de caja de un turno. Solo cuenta como efectivo lo cobrado con
 * métodos clasificados como efectivo; lo sin clasificar se muestra aparte para
 * que el dueño lo revise, nunca se adivina.
 */
object ShiftCalculator {
    fun summarize(openingFloat: Money, payments: List<ShiftPayment>, moves: List<CashMove>): ShiftSummary {
        val valid = payments.filterNot { it.voided }
        val voided = payments.filter { it.voided }
        fun sumOf(kind: PaymentMethodKind) = valid.filter { it.kind == kind }.fold(Money.ZERO) { a, p -> a + p.amount }
        fun movesOf(type: CashMovementType) =
            moves.filter { it.type == type && it.state == MoveState.CONFIRMED }.fold(Money.ZERO) { a, m -> a + m.amount }
        fun inState(state: MoveState) = moves.filter { it.state == state }.fold(Money.ZERO) { a, m -> a + m.amount }
        val cash = sumOf(PaymentMethodKind.CASH)
        val deposits = movesOf(CashMovementType.DEPOSIT)
        val withdrawals = movesOf(CashMovementType.WITHDRAWAL)
        val adjustments = movesOf(CashMovementType.ADJUSTMENT)
        val expenses = movesOf(CashMovementType.EXPENSE)
        val byMethod = LinkedHashMap<String, Money>()
        valid.forEach { byMethod[it.methodName] = (byMethod[it.methodName] ?: Money.ZERO) + it.amount }
        return ShiftSummary(
            openingFloat = openingFloat,
            paymentCount = valid.size,
            cashSales = cash,
            electronicSales = sumOf(PaymentMethodKind.ELECTRONIC),
            unclassifiedSales = sumOf(PaymentMethodKind.UNSPECIFIED),
            voidedCount = voided.size,
            voidedAmount = voided.fold(Money.ZERO) { a, p -> a + p.amount },
            deposits = deposits,
            withdrawals = withdrawals,
            adjustments = adjustments,
            expenses = expenses,
            expectedCash = openingFloat + cash + deposits - withdrawals - expenses + adjustments,
            byMethod = byMethod,
            pendingReview = inState(MoveState.PENDING_REVIEW),
            approvedPendingExecution = inState(MoveState.APPROVED_PENDING_EXECUTION),
            rejected = inState(MoveState.REJECTED),
        )
    }

    fun openError(openingFloat: Money?, alreadyOpen: Boolean): String? = when {
        alreadyOpen -> "Ya hay un turno abierto en este teléfono"
        openingFloat == null -> "Indica el fondo inicial (puede ser 0)"
        openingFloat.isNegative -> "El fondo inicial no puede ser negativo"
        else -> null
    }

    fun movementError(type: CashMovementType, amount: Money?, reason: String?): String? = when {
        amount == null || amount.isZero -> "Indica un importe"
        type != CashMovementType.ADJUSTMENT && amount.isNegative -> "El importe debe ser positivo"
        reason.isNullOrBlank() -> "Indica el motivo"
        else -> null
    }

    /** Diferencia declarada − esperada (negativa = falta dinero). Contra el efectivo confirmado. */
    fun difference(summary: ShiftSummary, declaredCash: Money): Money = declaredCash - summary.expectedCash

    /**
     * Parte de la diferencia que no explican las salidas sin confirmar: contado − (esperado −
     * sin confirmar). Solo informa; no descuenta nada a nadie.
     */
    fun unexplainedDifference(summary: ShiftSummary, declaredCash: Money): Money =
        declaredCash - (summary.expectedCash - summary.unconfirmedOut)

    fun closeError(summary: ShiftSummary, declaredCash: Money?, note: String?): String? = when {
        declaredCash == null -> "Indica el efectivo contado"
        declaredCash.isNegative -> "El efectivo contado no puede ser negativo"
        !difference(summary, declaredCash).isZero && note.isNullOrBlank() -> "Hay diferencia de caja: explica el motivo"
        else -> null
    }

    /**
     * Arqueo de tarjeta: total del cierre de la máquina (débito más crédito) − lo que el sistema
     * registró con medios electrónicos (negativa = falta). En este negocio no se aceptan
     * transferencias, así que lo electrónico es tarjeta.
     */
    fun cardDifference(summary: ShiftSummary, cardMachine: Money): Money = cardMachine - summary.electronicSales

    /** Diferencia total (efectivo más tarjeta): si es cero con diferencias parciales, es un medio de pago mal elegido. */
    fun totalDifference(summary: ShiftSummary, declaredCash: Money, cardMachine: Money): Money =
        difference(summary, declaredCash) + cardDifference(summary, cardMachine)

    /** Cierre con arqueo de efectivo y de tarjeta. Cualquier diferencia exige explicación. */
    fun closeError(summary: ShiftSummary, declaredCash: Money?, cardMachine: Money?, note: String?): String? = when {
        declaredCash == null -> "Indica el efectivo contado"
        declaredCash.isNegative -> "El efectivo contado no puede ser negativo"
        cardMachine == null -> "Indica el total del cierre de la máquina de tarjeta (0 si no hubo pagos con tarjeta)"
        cardMachine.isNegative -> "El total de la máquina de tarjeta no puede ser negativo"
        !difference(summary, declaredCash).isZero && note.isNullOrBlank() -> "Hay diferencia de caja: explica el motivo"
        !cardDifference(summary, cardMachine).isZero && note.isNullOrBlank() -> "Hay diferencia en tarjeta: explica el motivo"
        else -> null
    }
}
