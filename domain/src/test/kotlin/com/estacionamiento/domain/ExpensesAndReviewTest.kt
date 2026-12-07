package com.estacionamiento.domain

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.cash.CashMove
import com.estacionamiento.domain.cash.MovementLine
import com.estacionamiento.domain.cash.ReportRow
import com.estacionamiento.domain.cash.ShiftCalculator
import com.estacionamiento.domain.cash.ShiftCloseReport
import com.estacionamiento.domain.cash.ShiftPayment
import com.estacionamiento.domain.cash.ShiftReportCodec
import com.estacionamiento.domain.cash.ShiftReportLayout
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.sync.ReviewWire
import com.estacionamiento.domain.sync.ServerNotes
import com.estacionamiento.domain.sync.SyncCompatibility
import com.estacionamiento.domain.sync.SyncWireException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder

/** Gastos separados de retiros y cobros, y el motivo y la revisión de un envío en conflicto. */
class ExpensesAndReviewTest {
    private val payments = listOf(ShiftPayment(Money(3_000), "Efectivo", PaymentMethodKind.CASH, voided = false))

    @Test
    fun anExpenseLeavesTheDrawerButIsSummedApartFromWithdrawals() {
        val moves = listOf(
            CashMove(CashMovementType.WITHDRAWAL, Money(1_000)),
            CashMove(CashMovementType.EXPENSE, Money(400)),
            CashMove(CashMovementType.EXPENSE, Money(100)),
        )
        val s = ShiftCalculator.summarize(Money(10_000), payments, moves)
        assertEquals(Money(1_000), s.withdrawals)
        assertEquals(Money(500), s.expenses)
        // 10.000 + 3.000 − 1.000 − 500
        assertEquals(Money(11_500), s.expectedCash)
        // Los cobros no cambian por un gasto.
        assertEquals(Money(3_000), s.cashSales)
    }

    @Test
    fun withoutExpensesTheExpectedCashIsUnchanged() {
        val s = ShiftCalculator.summarize(Money(10_000), payments, listOf(CashMove(CashMovementType.WITHDRAWAL, Money(1_000))))
        assertEquals(Money.ZERO, s.expenses)
        assertEquals(Money(12_000), s.expectedCash)
    }

    @Test
    fun anExpenseMustBePositiveAndHaveAReason() {
        assertEquals("El importe debe ser positivo", ShiftCalculator.movementError(CashMovementType.EXPENSE, Money(-5), "Aseo PRUEBA"))
        assertEquals("Indica el motivo", ShiftCalculator.movementError(CashMovementType.EXPENSE, Money(500), " "))
        assertNull(ShiftCalculator.movementError(CashMovementType.EXPENSE, Money(500), "Aseo PRUEBA"))
    }

    private fun report(moves: List<CashMove>, lines: List<MovementLine>) = ShiftCloseReport.build(
        businessName = "NEGOCIO PRUEBA", currency = CurrencySpec.CLP, shiftUuid = "0f1e2d3c-0000-4000-8000-000000000003",
        openedAt = 1_700_000_000_000, closedAt = 1_700_030_000_000, openedByName = "Empleado PRUEBA", closedByName = "Supervisora PRUEBA",
        summary = ShiftCalculator.summarize(Money(10_000), payments, moves), payments = payments,
        movements = lines, voids = emptyList(), agreementExits = 0, ticketExits = 0, countedCash = Money(12_500), note = null,
    )

    @Test
    fun theCloseReportKeepsExpensesAndSurvivesTheCodec() {
        val r = report(
            listOf(CashMove(CashMovementType.EXPENSE, Money(500))),
            listOf(MovementLine(1_700_001_000_000, CashMovementType.EXPENSE, 500, "Aseo PRUEBA")),
        )
        assertEquals(500L, r.expensesMinor)
        assertEquals(0L, r.withdrawalsMinor)
        assertEquals(12_500L, r.expectedCashMinor)
        assertEquals(r, ShiftReportCodec.decode(ShiftReportCodec.encode(r)))
        val rows = ShiftReportLayout.rows(r, { "fecha" }, { "hora" }, "ahora")
        assertTrue(rows.contains(ReportRow.Value("Gastos confirmados", CurrencySpec.CLP.format(Money(500)))))
        assertTrue(rows.contains(ReportRow.Value("- Gastos confirmados", CurrencySpec.CLP.format(Money(500)))))
        assertTrue(rows.any { it is ReportRow.Note && it.text.contains("Gasto") && it.text.contains("Aseo PRUEBA") })
    }

    @Test
    fun aReportWithoutExpensesDoesNotShowTheExpenseLines() {
        val rows = ShiftReportLayout.rows(report(emptyList(), emptyList()), { "fecha" }, { "hora" }, "ahora")
        assertFalse(rows.any { it is ReportRow.Value && it.label.contains("Gastos") })
    }

    @Test
    fun aVersionOneReportStillDecodesWithZeroExpenses() {
        // Un cierre guardado antes de existir el gasto: versión 1, encabezado de 24 campos
        // (la versión 4 actual agrega 5 al final: gastos, lo no confirmado y la tarjeta).
        val v4 = ShiftReportCodec.encode(report(emptyList(), emptyList()))
        val lines = v4.lines()
        val header = lines[1].split('|').dropLast(5).joinToString("|")
        val v1 = (listOf("v|" + URLEncoder.encode("1", "UTF-8"), header) + lines.drop(2)).joinToString("\n")
        val decoded = ShiftReportCodec.decode(v1)
        assertEquals(0L, decoded.expensesMinor)
        assertEquals(13_000L, decoded.expectedCashMinor)
        // Una versión desconocida no se lee a medias.
        assertThrows(IllegalArgumentException::class.java) { ShiftReportCodec.decode(v4.replaceFirst("v|4", "v|9")) }
        // Un encabezado de la versión 1 marcado como 3 (sin gastos ni lo no confirmado) está mal formado.
        assertThrows(IllegalArgumentException::class.java) { ShiftReportCodec.decode(v1.replaceFirst("v|1", "v|3")) }
        // Un encabezado de la versión 2 sin el campo del gasto está mal formado.
        assertThrows(IllegalArgumentException::class.java) { ShiftReportCodec.decode(v1.replaceFirst("v|1", "v|2")) }
    }

    @Test
    fun expensesAreRegisteredNowThatTheServerAcceptsThem() {
        // P17 está aplicada en dev (28-10-2026): el servidor recibe EXPENSE.
        assertTrue(SyncCompatibility.acceptsCashExpenses)
    }

    @Test
    fun conflictReasonsReadInSpanishAndUnknownOnesAreShownAsIs() {
        assertEquals("Retiro registrado sin permiso de supervisión: queda en revisión", ServerNotes.describe("retiro_sin_permiso"))
        assertEquals("Gasto registrado sin permiso de supervisión: queda en revisión", ServerNotes.describe("gasto_sin_permiso"))
        assertEquals("Cierre de caja hecho sin permiso de supervisión", ServerNotes.describe("cierre_de_caja_sin_permiso"))
        assertEquals("motivo_nuevo", ServerNotes.describe("motivo_nuevo"))
        assertEquals("Sin motivo informado", ServerNotes.describe(null))
        // Cada tipo de operación tiene nombre.
        SyncOperationType.entries.forEach { assertTrue(ServerNotes.operationLabel(it).isNotBlank()) }
    }

    private fun row(result: String, note: String?, incident: String?, decision: String?) =
        """{"operation_id":"op-1","result":"$result","note":${note?.let { "\"$it\"" } ?: "null"},""" +
            """"incident_type":"UNAUTHORIZED_CASH_WITHDRAWAL","incident_status":${incident?.let { "\"$it\"" } ?: "null"},""" +
            """"incident_resolved_at":null,"review_decision":${decision?.let { "\"$it\"" } ?: "null"},"reviewed_at":null}"""

    private fun status(result: String, note: String?, incident: String?, decision: String?) =
        ReviewWire.decode("[${row(result, note, incident, decision)}]").getValue("op-1").describe()

    @Test
    fun reviewStatusKeepsApprovalAndIncidentApart() {
        assertEquals("Pendiente de revisión", status("CONFLICT", "retiro_sin_permiso", "OPEN", null))
        // Aprobar no ejecuta (P19): sin ejecución confirmada, el dinero aún no cuenta como salido.
        assertEquals("Aprobado; falta confirmar que el dinero salió; incidencia abierta", status("CONFLICT", "retiro_sin_permiso", "OPEN", "APPROVED"))
        assertEquals("No aprobado por supervisión; incidencia resuelta", status("CONFLICT", "gasto_sin_permiso", "RESOLVED", "REJECTED"))
        // Resolver la incidencia no aprueba el retiro.
        assertEquals("Incidencia resuelta; el movimiento sigue sin aprobar", status("CONFLICT", "retiro_sin_permiso", "RESOLVED", null))
        assertEquals("Incidencia resuelta", status("CONFLICT", "posible_cobro_doble", "RESOLVED", null))
        assertEquals("Rechazada por el servidor: no queda en revisión", status("REJECTED", "turno_cerrado", null, null))
    }

    @Test
    fun anUnexpectedReviewResponseIsRefused() {
        assertTrue(ReviewWire.decode("[]").isEmpty())
        assertThrows(SyncWireException::class.java) { ReviewWire.decode("{}") }
        assertThrows(SyncWireException::class.java) { ReviewWire.decode("""[{"result":"CONFLICT"}]""") }
        assertThrows(SyncWireException::class.java) { ReviewWire.decode("""[{"operation_id":"x","result":1}]""") }
    }
}
