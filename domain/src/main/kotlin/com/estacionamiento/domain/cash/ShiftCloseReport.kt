package com.estacionamiento.domain.cash

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.PaymentMethodKind
import java.net.URLDecoder
import java.net.URLEncoder

/** Total vigente de un medio de pago configurado. */
data class MethodTotal(val name: String, val kind: PaymentMethodKind, val count: Int, val amountMinor: Long)

/**
 * Movimiento manual de caja tal como quedó en el turno, con su estado al cerrar y el motivo
 * de la revisión si lo hubo. Los reportes anteriores a los estados los tienen confirmados.
 */
data class MovementLine(
    val at: Long,
    val type: CashMovementType,
    val amountMinor: Long,
    val reason: String,
    val state: MoveState = MoveState.CONFIRMED,
    val reviewNote: String? = null,
)

/**
 * Pago anulado del turno: no suma a lo recaudado ni al efectivo. Conserva el vínculo con
 * el pago original ([paymentUuid], ticket [stayCode] y hora del cobro [paidAt]); los
 * reportes guardados antes de existir esos campos los tienen en null.
 */
data class VoidLine(
    val at: Long?,
    val methodName: String,
    val amountMinor: Long,
    val reason: String?,
    val stayCode: String? = null,
    val paidAt: Long? = null,
    val paymentUuid: String? = null,
)

/**
 * Reporte de cierre de caja. Se arma una sola vez al cerrar y se guarda congelado
 * en el turno: imprimir, compartir o regenerar después siempre usa estos valores,
 * aunque luego cambien los métodos de pago o las tarifas.
 */
data class ShiftCloseReport(
    val businessName: String,
    val currencyCode: String,
    val currencyDecimals: Int,
    val shiftUuid: String,
    val openedAt: Long,
    val closedAt: Long,
    val openedByName: String,
    val closedByName: String,
    val openingFloatMinor: Long,
    val methods: List<MethodTotal>,
    val paymentCount: Int,
    /** Suma de los cobros vigentes. El fondo inicial NO es recaudación. */
    val totalCollectedMinor: Long,
    val cashSalesMinor: Long,
    val electronicSalesMinor: Long,
    val unclassifiedSalesMinor: Long,
    val depositsMinor: Long,
    val withdrawalsMinor: Long,
    val adjustmentsMinor: Long,
    val movements: List<MovementLine>,
    val voids: List<VoidLine>,
    val agreementExits: Int,
    val ticketExits: Int,
    val expectedCashMinor: Long,
    val countedCashMinor: Long,
    val differenceMinor: Long,
    val note: String?,
    /** Gastos pagados con el efectivo del cajón. Los reportes de la versión 1 no los tienen: 0. */
    val expensesMinor: Long = 0,
    /** Retiros y gastos sin confirmar al cerrar (versión 3; antes, 0): no alteran el efectivo esperado. */
    val pendingReviewMinor: Long = 0,
    val approvedPendingExecutionMinor: Long = 0,
    val rejectedMinor: Long = 0,
    /** Total del cierre de la máquina de tarjeta (versión 4); null si el cierre no tuvo arqueo de tarjeta. */
    val countedCardMinor: Long? = null,
) {
    /** Máquina − sistema (negativa = falta); null sin arqueo de tarjeta. */
    val cardDifferenceMinor: Long? get() = countedCardMinor?.let { it - electronicSalesMinor }

    /** Efectivo esperado más tarjeta según el sistema. */
    val expectedTotalMinor: Long get() = expectedCashMinor + electronicSalesMinor

    /** Efectivo contado más total de la máquina; null sin arqueo de tarjeta. */
    val countedTotalMinor: Long? get() = countedCardMinor?.let { countedCashMinor + it }

    /** Diferencia total; null sin arqueo de tarjeta. */
    val totalDifferenceMinor: Long? get() = countedTotalMinor?.let { it - expectedTotalMinor }

    val unconfirmedOutMinor: Long get() = pendingReviewMinor + approvedPendingExecutionMinor + rejectedMinor

    /** Contado − (esperado − sin confirmar): lo que no explican las salidas sin confirmar. */
    val unexplainedDifferenceMinor: Long get() = differenceMinor + unconfirmedOutMinor

    val currency: CurrencySpec get() = CurrencySpec(currencyCode, currencyDecimals)
    val voidedCount: Int get() = voids.size
    val voidedAmountMinor: Long get() = voids.sumOf { it.amountMinor }

    /** Identificador corto para leer en papel: primeros 8 caracteres del UUID. */
    val shortId: String get() = shiftUuid.replace("-", "").take(8).uppercase()

    companion object {
        /**
         * Arma el reporte con la misma cuadratura que valida el cierre ([ShiftCalculator]).
         * [methodOrder] es el orden de los métodos configurados; los demás van al final.
         */
        fun build(
            businessName: String,
            currency: CurrencySpec,
            shiftUuid: String,
            openedAt: Long,
            closedAt: Long,
            openedByName: String,
            closedByName: String,
            summary: ShiftSummary,
            payments: List<ShiftPayment>,
            movements: List<MovementLine>,
            voids: List<VoidLine>,
            agreementExits: Int,
            ticketExits: Int,
            countedCash: Money,
            note: String?,
            methodOrder: List<String> = emptyList(),
            countedCard: Money? = null,
        ): ShiftCloseReport {
            val valid = payments.filterNot { it.voided }
            val byName = valid.groupBy { it.methodName }
            val names = methodOrder.filter { it in byName } + byName.keys.filterNot { it in methodOrder }
            val methods = names.map { name ->
                val list = byName.getValue(name)
                MethodTotal(name, list.first().kind, list.size, list.sumOf { it.amount.minor })
            }
            return ShiftCloseReport(
                businessName = businessName,
                currencyCode = currency.code,
                currencyDecimals = currency.decimals,
                shiftUuid = shiftUuid,
                openedAt = openedAt,
                closedAt = closedAt,
                openedByName = openedByName,
                closedByName = closedByName,
                openingFloatMinor = summary.openingFloat.minor,
                methods = methods,
                paymentCount = summary.paymentCount,
                totalCollectedMinor = methods.sumOf { it.amountMinor },
                cashSalesMinor = summary.cashSales.minor,
                electronicSalesMinor = summary.electronicSales.minor,
                unclassifiedSalesMinor = summary.unclassifiedSales.minor,
                depositsMinor = summary.deposits.minor,
                withdrawalsMinor = summary.withdrawals.minor,
                adjustmentsMinor = summary.adjustments.minor,
                movements = movements,
                voids = voids,
                agreementExits = agreementExits,
                ticketExits = ticketExits,
                expectedCashMinor = summary.expectedCash.minor,
                countedCashMinor = countedCash.minor,
                differenceMinor = ShiftCalculator.difference(summary, countedCash).minor,
                note = note?.trim()?.ifEmpty { null },
                expensesMinor = summary.expenses.minor,
                pendingReviewMinor = summary.pendingReview.minor,
                approvedPendingExecutionMinor = summary.approvedPendingExecution.minor,
                rejectedMinor = summary.rejected.minor,
                countedCardMinor = countedCard?.minor,
            )
        }
    }
}

/**
 * Serialización del reporte para guardarlo en el turno. Formato de líneas
 * `tipo|campo|campo...` con valores codificados en URL; versionado y sin dependencias.
 */
object ShiftReportCodec {
    /**
     * 2 agrega los gastos al final del encabezado; 3, lo sin confirmar al encabezado y el
     * estado y el motivo a cada movimiento; 4, el total de la máquina de tarjeta (vacío = sin
     * arqueo de tarjeta). Las anteriores se siguen leyendo.
     */
    private const val VERSION = "4"
    private const val V3 = "3"
    private const val V2 = "2"
    private const val V1 = "1"

    private fun e(v: Any?): String = URLEncoder.encode(v?.toString() ?: "", "UTF-8")
    private fun d(v: String): String = URLDecoder.decode(v, "UTF-8")

    fun encode(r: ShiftCloseReport): String = buildList {
        add(listOf("v", VERSION))
        add(
            listOf(
                "h", r.businessName, r.currencyCode, r.currencyDecimals, r.shiftUuid, r.openedAt, r.closedAt,
                r.openedByName, r.closedByName, r.openingFloatMinor, r.paymentCount, r.totalCollectedMinor,
                r.cashSalesMinor, r.electronicSalesMinor, r.unclassifiedSalesMinor, r.depositsMinor, r.withdrawalsMinor,
                r.adjustmentsMinor, r.agreementExits, r.ticketExits, r.expectedCashMinor, r.countedCashMinor,
                r.differenceMinor, r.note, r.expensesMinor, r.pendingReviewMinor, r.approvedPendingExecutionMinor,
                r.rejectedMinor, r.countedCardMinor,
            )
        )
        r.methods.forEach { add(listOf("m", it.name, it.kind.name, it.count, it.amountMinor)) }
        r.movements.forEach { add(listOf("c", it.at, it.type.name, it.amountMinor, it.reason, it.state.name, it.reviewNote)) }
        r.voids.forEach { add(listOf("a", it.at, it.methodName, it.amountMinor, it.reason, it.stayCode, it.paidAt, it.paymentUuid)) }
    }.joinToString("\n") { fields -> fields.joinToString("|") { e(it) } }

    fun decode(text: String): ShiftCloseReport {
        val rows = text.lines().filter { it.isNotBlank() }.map { line -> line.split('|').map(::d) }
        val version = rows.firstOrNull()?.takeIf { it.size == 2 && it[0] == "v" }?.get(1)
        require(version == VERSION || version == V3 || version == V2 || version == V1) { "Versión de reporte no soportada" }
        val h = rows.firstOrNull { it.first() == "h" } ?: throw IllegalArgumentException("Reporte sin encabezado")
        require(h.size == when (version) { V1 -> 24; V2 -> 25; V3 -> 28; else -> 29 }) { "Encabezado de reporte mal formado" }
        val hasPending = version == VERSION || version == V3
        fun l(i: Int) = h[i].toLong()
        fun n(i: Int) = h[i].toInt()
        return ShiftCloseReport(
            businessName = h[1], currencyCode = h[2], currencyDecimals = n(3), shiftUuid = h[4],
            openedAt = l(5), closedAt = l(6), openedByName = h[7], closedByName = h[8], openingFloatMinor = l(9),
            methods = rows.filter { it.first() == "m" }.map { MethodTotal(it[1], PaymentMethodKind.valueOf(it[2]), it[3].toInt(), it[4].toLong()) },
            paymentCount = n(10), totalCollectedMinor = l(11), cashSalesMinor = l(12), electronicSalesMinor = l(13),
            unclassifiedSalesMinor = l(14), depositsMinor = l(15), withdrawalsMinor = l(16), adjustmentsMinor = l(17),
            movements = rows.filter { it.first() == "c" }.map {
                // Las líneas anteriores a la versión 3 tienen 5 campos: confirmadas.
                MovementLine(
                    it[1].toLong(), CashMovementType.valueOf(it[2]), it[3].toLong(), it[4],
                    it.getOrNull(5)?.ifEmpty { null }?.let(MoveState::valueOf) ?: MoveState.CONFIRMED,
                    it.getOrNull(6)?.ifEmpty { null },
                )
            },
            voids = rows.filter { it.first() == "a" }.map {
                // Las líneas anteriores al vínculo con el pago original tienen 5 campos.
                fun opt(i: Int) = it.getOrNull(i)?.ifEmpty { null }
                VoidLine(opt(1)?.toLong(), it[2], it[3].toLong(), opt(4), opt(5), opt(6)?.toLong(), opt(7))
            },
            agreementExits = n(18), ticketExits = n(19), expectedCashMinor = l(20), countedCashMinor = l(21),
            differenceMinor = l(22), note = h[23].ifEmpty { null },
            expensesMinor = if (version == V1) 0 else l(24),
            pendingReviewMinor = if (hasPending) l(25) else 0,
            approvedPendingExecutionMinor = if (hasPending) l(26) else 0,
            rejectedMinor = if (hasPending) l(27) else 0,
            countedCardMinor = if (version == VERSION) h[28].ifEmpty { null }?.toLong() else null,
        )
    }
}

/** Una fila del reporte, igual para el papel y para la imagen. */
sealed interface ReportRow {
    data class Title(val text: String) : ReportRow
    data class Subtitle(val text: String) : ReportRow
    data class Heading(val text: String) : ReportRow
    data class Value(val label: String, val value: String, val strong: Boolean = false) : ReportRow
    data class Note(val text: String) : ReportRow
    data object Separator : ReportRow
}

/**
 * Contenido del reporte de cierre. Lo usan la impresión de 57 mm y la imagen para
 * compartir, así ambos muestran exactamente los mismos datos y totales.
 */
object ShiftReportLayout {
    fun rows(r: ShiftCloseReport, dateTime: (Long) -> String, time: (Long) -> String, generatedAt: String): List<ReportRow> = buildList {
        val c = r.currency
        fun m(minor: Long) = c.format(Money(minor))
        fun signed(minor: Long) = if (minor > 0) "+${m(minor)}" else m(minor)

        add(ReportRow.Title(r.businessName))
        add(ReportRow.Subtitle("REPORTE DE CIERRE DE CAJA"))
        add(ReportRow.Separator)
        add(ReportRow.Value("Turno", r.shortId))
        add(ReportRow.Value("Empleado", r.openedByName))
        if (r.closedByName != r.openedByName) add(ReportRow.Value("Cerrado por", r.closedByName))
        add(ReportRow.Value("Apertura", dateTime(r.openedAt)))
        add(ReportRow.Value("Cierre", dateTime(r.closedAt)))
        add(ReportRow.Value("Fondo inicial", m(r.openingFloatMinor)))

        add(ReportRow.Separator)
        add(ReportRow.Heading("COBROS POR MEDIO DE PAGO"))
        if (r.methods.isEmpty()) add(ReportRow.Note("Sin cobros en este turno."))
        r.methods.forEach { add(ReportRow.Value("${it.name} (${it.count})", m(it.amountMinor))) }
        add(ReportRow.Value("TOTAL RECAUDADO", m(r.totalCollectedMinor), strong = true))
        add(ReportRow.Note("El fondo inicial no es parte de lo recaudado."))
        if (r.unclassifiedSalesMinor != 0L) {
            add(ReportRow.Note("Cobrado con medios sin clasificar: ${m(r.unclassifiedSalesMinor)}. No se suma al efectivo."))
        }

        add(ReportRow.Separator)
        add(ReportRow.Heading("MOVIMIENTOS DE CAJA"))
        add(ReportRow.Value("Ingresos de caja", m(r.depositsMinor)))
        add(ReportRow.Value("Retiros confirmados", m(r.withdrawalsMinor)))
        if (r.expensesMinor != 0L) add(ReportRow.Value("Gastos confirmados", m(r.expensesMinor)))
        if (r.adjustmentsMinor != 0L) add(ReportRow.Value("Ajustes", signed(r.adjustmentsMinor)))
        r.movements.forEach {
            val state = it.state.label()?.let { s -> " [$s]" } ?: ""
            val review = it.reviewNote?.let { n -> " Motivo: $n" } ?: ""
            add(ReportRow.Note("${time(it.at)} ${it.type.label()} ${m(it.amountMinor)}: ${it.reason}$state$review"))
        }
        if (r.unconfirmedOutMinor != 0L) {
            add(ReportRow.Heading("SALIDAS SIN CONFIRMAR"))
            if (r.pendingReviewMinor != 0L) add(ReportRow.Value("En revisión", m(r.pendingReviewMinor)))
            if (r.approvedPendingExecutionMinor != 0L) add(ReportRow.Value("Aprobadas sin ejecutar", m(r.approvedPendingExecutionMinor)))
            if (r.rejectedMinor != 0L) add(ReportRow.Value("No aprobadas", m(r.rejectedMinor)))
            add(ReportRow.Note("No se restan del efectivo esperado ni se descuentan a nadie."))
        }

        add(ReportRow.Separator)
        add(ReportRow.Heading("ANULACIONES Y DESCUENTOS"))
        add(ReportRow.Value("Pagos anulados (${r.voidedCount})", m(r.voidedAmountMinor)))
        r.voids.forEach { v ->
            val origin = listOfNotNull(v.stayCode?.let { "ticket $it" }, v.paidAt?.let { "cobrado ${time(it)}" }).joinToString(", ")
            add(
                ReportRow.Note(
                    (v.at?.let { "${time(it)} " } ?: "") + "${v.methodName} ${m(v.amountMinor)}" +
                        (if (origin.isNotEmpty()) " ($origin)" else "") + (v.reason?.let { ": $it" } ?: ""),
                )
            )
        }
        add(ReportRow.Value("Salidas con convenio", r.agreementExits.toString()))
        add(ReportRow.Value("Salidas con ticket especial", r.ticketExits.toString()))

        add(ReportRow.Separator)
        add(ReportRow.Heading("CUADRATURA DE EFECTIVO"))
        add(ReportRow.Value("Fondo inicial", m(r.openingFloatMinor)))
        add(ReportRow.Value("+ Cobros en efectivo", m(r.cashSalesMinor)))
        add(ReportRow.Value("+ Ingresos de caja", m(r.depositsMinor)))
        add(ReportRow.Value("- Retiros confirmados", m(r.withdrawalsMinor)))
        if (r.expensesMinor != 0L) add(ReportRow.Value("- Gastos confirmados", m(r.expensesMinor)))
        if (r.adjustmentsMinor != 0L) add(ReportRow.Value("Ajustes", signed(r.adjustmentsMinor)))
        add(ReportRow.Value("EFECTIVO ESPERADO", m(r.expectedCashMinor), strong = true))
        add(ReportRow.Value("EFECTIVO CONTADO", m(r.countedCashMinor), strong = true))
        add(ReportRow.Value("DIFERENCIA", signed(r.differenceMinor), strong = true))
        add(
            ReportRow.Note(
                when {
                    r.differenceMinor > 0 -> "Sobrante de caja."
                    r.differenceMinor < 0 -> "Faltante de caja."
                    else -> "La caja cuadra."
                }
            )
        )
        if (r.unconfirmedOutMinor != 0L) {
            add(ReportRow.Value("Sin confirmar", m(r.unconfirmedOutMinor)))
            add(ReportRow.Value("Diferencia sin explicar", signed(r.unexplainedDifferenceMinor)))
        }
        if (r.electronicSalesMinor != 0L) add(ReportRow.Note("Débito, crédito y transferencias no están en la caja física."))

        r.countedCardMinor?.let { card ->
            val cardDiff = r.cardDifferenceMinor ?: 0
            val totalDiff = r.totalDifferenceMinor ?: 0
            add(ReportRow.Separator)
            add(ReportRow.Heading("CUADRATURA DE TARJETA"))
            add(ReportRow.Value("Tarjeta según sistema", m(r.electronicSalesMinor)))
            add(ReportRow.Value("TOTAL MÁQUINA", m(card), strong = true))
            add(ReportRow.Value("DIFERENCIA", signed(cardDiff), strong = true))
            add(ReportRow.Note("Máquina: débito más crédito de su cierre."))

            add(ReportRow.Separator)
            add(ReportRow.Heading("TOTAL EFECTIVO + TARJETA"))
            add(ReportRow.Value("Esperado", m(r.expectedTotalMinor)))
            add(ReportRow.Value("Contado + máquina", m(r.countedTotalMinor ?: 0)))
            add(ReportRow.Value("DIFERENCIA TOTAL", signed(totalDiff), strong = true))
            add(ReportRow.Note(CardCheck.verdict(r.differenceMinor, cardDiff)))
        }

        r.note?.let {
            add(ReportRow.Separator)
            add(ReportRow.Heading("NOTAS"))
            add(ReportRow.Note(it))
        }
        add(ReportRow.Separator)
        add(ReportRow.Note("Generado: $generatedAt"))
    }

    private fun MoveState.label(): String? = when (this) {
        MoveState.CONFIRMED -> null
        MoveState.PENDING_REVIEW -> "en revisión"
        MoveState.APPROVED_PENDING_EXECUTION -> "aprobado, sin ejecutar"
        MoveState.REJECTED -> "no aprobado"
    }

    private fun CashMovementType.label() = when (this) {
        CashMovementType.DEPOSIT -> "Ingreso"
        CashMovementType.WITHDRAWAL -> "Retiro"
        CashMovementType.ADJUSTMENT -> "Ajuste"
        CashMovementType.EXPENSE -> "Gasto"
    }
}

/** Lectura del arqueo de efectivo y tarjeta juntos. */
object CardCheck {
    fun verdict(cashDifference: Long, cardDifference: Long): String {
        val total = cashDifference + cardDifference
        return when {
            cashDifference == 0L && cardDifference == 0L -> "Efectivo y tarjeta cuadran."
            total == 0L -> "Las diferencias se compensan: probable cobro registrado con el medio de pago equivocado. No falta dinero."
            total < 0L -> "Faltante real en el total de efectivo y tarjeta."
            else -> "Sobrante real en el total de efectivo y tarjeta."
        }
    }
}
