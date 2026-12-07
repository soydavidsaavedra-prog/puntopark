package com.estacionamiento.domain

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.cash.CashMove
import com.estacionamiento.domain.cash.MoveState
import com.estacionamiento.domain.cash.MoveStates
import com.estacionamiento.domain.cash.MovementLine
import com.estacionamiento.domain.cash.ReportRow
import com.estacionamiento.domain.cash.ShiftCalculator
import com.estacionamiento.domain.cash.ShiftCloseReport
import com.estacionamiento.domain.cash.ShiftPayment
import com.estacionamiento.domain.cash.ShiftReportCodec
import com.estacionamiento.domain.cash.ShiftReportLayout
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.sync.ReviewWire
import com.estacionamiento.domain.sync.ServerNotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reglas del dueño del 28-10-2026: lo pendiente o rechazado va aparte y no altera el
 * efectivo confirmado; aprobar no es ejecutar; un rechazo conserva importe y motivo.
 * Mismos casos que supabase/propuestas/pruebas/p19_ejecucion_y_bloqueos.sql.
 */
class MovementStatesTest {
    private val w = CashMovementType.WITHDRAWAL
    private val x = CashMovementType.EXPENSE

    @Test
    fun theStateFollowsTheServerRule() {
        // Ingresos y ajustes no pasan por revisión.
        assertEquals(MoveState.CONFIRMED, MoveStates.resolve(CashMovementType.DEPOSIT, false, null, null, false))
        assertEquals(MoveState.CONFIRMED, MoveStates.resolve(CashMovementType.ADJUSTMENT, false, "CONFLICT", null, false))
        // Sin respuesta del servidor: el del empleado queda en revisión; el de supervisión,
        // autorizado pero sin ejecución (aprobar o registrarlo no demuestra la salida).
        assertEquals(MoveState.PENDING_REVIEW, MoveStates.resolve(w, false, null, null, false))
        assertEquals(MoveState.APPROVED_PENDING_EXECUTION, MoveStates.resolve(w, true, null, null, false))
        // Movimientos anteriores a esta versión (sin dato y sin respuesta): no cuentan como salida.
        assertEquals(MoveState.PENDING_REVIEW, MoveStates.resolve(x, null, null, null, false))
        // Respuesta del servidor.
        assertEquals(MoveState.APPROVED_PENDING_EXECUTION, MoveStates.resolve(w, true, "ACCEPTED", null, false))
        assertEquals(MoveState.CONFIRMED, MoveStates.resolve(w, true, "ACCEPTED", null, true))
        assertEquals(MoveState.PENDING_REVIEW, MoveStates.resolve(w, true, "CONFLICT", null, false))
        assertEquals(MoveState.REJECTED, MoveStates.resolve(w, true, "REJECTED", null, false))
        // Revisión: aprobar no ejecuta.
        assertEquals(MoveState.APPROVED_PENDING_EXECUTION, MoveStates.resolve(w, false, "CONFLICT", "APPROVED", false))
        assertEquals(MoveState.CONFIRMED, MoveStates.resolve(w, false, "CONFLICT", "APPROVED", true))
        assertEquals(MoveState.REJECTED, MoveStates.resolve(x, false, "CONFLICT", "REJECTED", false))
    }

    private val payments = listOf(ShiftPayment(Money(900), "Efectivo", PaymentMethodKind.CASH, voided = false))
    private val moves = listOf(
        CashMove(w, Money(500), MoveState.APPROVED_PENDING_EXECUTION),
        CashMove(x, Money(300), MoveState.REJECTED),
        CashMove(w, Money(700), MoveState.CONFIRMED),
        CashMove(x, Money(200), MoveState.PENDING_REVIEW),
        CashMove(CashMovementType.DEPOSIT, Money(100)),
        CashMove(CashMovementType.ADJUSTMENT, Money(-50)),
    )

    @Test
    fun onlyConfirmedMovesChangeTheExpectedCashAndTheRestIsShownApart() {
        val s = ShiftCalculator.summarize(Money(10_000), payments, moves)
        // Igual que shift_cash_summary en la prueba de P19.
        assertEquals(Money(10_250), s.expectedCash)
        assertEquals(Money(700), s.withdrawals)
        assertEquals(Money.ZERO, s.expenses)
        assertEquals(Money(200), s.pendingReview)
        assertEquals(Money(500), s.approvedPendingExecution)
        assertEquals(Money(300), s.rejected)
        assertEquals(Money(1_000), s.unconfirmedOut)
        // Cada salida está en una sola categoría.
        val out = moves.filter { it.type == w || it.type == x }.fold(Money.ZERO) { a, m -> a + m.amount }
        assertEquals(out, s.withdrawals + s.expenses + s.unconfirmedOut)
    }

    @Test
    fun theDifferenceIsAgainstConfirmedCashAndTheUnexplainedPartIsShownWithoutDiscountingAnyone() {
        val s = ShiftCalculator.summarize(Money(10_000), payments, moves)
        // Se contó lo que quedó en el cajón tras sacar todo lo registrado: 9.250.
        val counted = Money(9_250)
        assertEquals(Money(-1_000), ShiftCalculator.difference(s, counted))
        assertEquals(Money.ZERO, ShiftCalculator.unexplainedDifference(s, counted))
        // Hay diferencia contra lo confirmado: el cierre pide una nota (el servidor también la exige).
        assertEquals("Hay diferencia de caja: explica el motivo", ShiftCalculator.closeError(s, counted, null))
    }

    private fun report(): ShiftCloseReport {
        val s = ShiftCalculator.summarize(Money(10_000), payments, moves)
        return ShiftCloseReport.build(
            businessName = "PRUEBA", currency = CurrencySpec.CLP, shiftUuid = "5f190000-0000-4000-8000-0000000000e1",
            openedAt = 1, closedAt = 2, openedByName = "Empleado PRUEBA", closedByName = "Supervisora PRUEBA",
            summary = s, payments = payments,
            movements = listOf(
                MovementLine(1, w, 500, "Banco PRUEBA", MoveState.APPROVED_PENDING_EXECUTION, "Para depósito"),
                MovementLine(1, x, 300, "Aseo PRUEBA", MoveState.REJECTED, "Sin boleta"),
                MovementLine(1, x, 200, "Bolsas PRUEBA", MoveState.PENDING_REVIEW),
            ),
            voids = emptyList(), agreementExits = 0, ticketExits = 0, countedCash = Money(9_250), note = "PRUEBA",
        )
    }

    @Test
    fun theCloseReportKeepsUnconfirmedMovesApartWithTheirStateAndReason() {
        val r = report()
        assertEquals(10_250L, r.expectedCashMinor)
        assertEquals(-1_000L, r.differenceMinor)
        assertEquals(0L, r.unexplainedDifferenceMinor)
        val rows = ShiftReportLayout.rows(r, { "t" }, { "t" }, "ahora")
        val text = rows.joinToString("\n") {
            when (it) {
                is ReportRow.Value -> "${it.label}=${it.value}"
                is ReportRow.Note -> it.text
                is ReportRow.Heading -> it.text
                else -> ""
            }
        }
        assertTrue(text.contains("SALIDAS SIN CONFIRMAR"))
        assertTrue(text.contains("En revisión=CLP 200"))
        assertTrue(text.contains("Aprobadas sin ejecutar=CLP 500"))
        assertTrue(text.contains("No aprobadas=CLP 300"))
        assertTrue(text.contains("[no aprobado] Motivo: Sin boleta"))
        assertTrue(text.contains("[aprobado, sin ejecutar] Motivo: Para depósito"))
        assertTrue(text.contains("No se restan del efectivo esperado ni se descuentan a nadie."))
    }

    @Test
    fun theCloseReportRoundTripsWithStatesAndOldReportsStillRead() {
        val r = report()
        val back = ShiftReportCodec.decode(ShiftReportCodec.encode(r))
        assertEquals(r, back)
        // Un movimiento de un reporte de la versión 2 (5 campos) se lee como confirmado.
        val v2 = ShiftReportCodec.encode(r.copy(movements = listOf(MovementLine(1, w, 500, "Banco PRUEBA"))))
            .lines().joinToString("\n") { line ->
                when {
                    line == "v|4" -> "v|2"
                    line.startsWith("h|") -> line.split("|").dropLast(4).joinToString("|")
                    else -> line
                }
            }
        val old = ShiftReportCodec.decode(v2)
        assertEquals(MoveState.CONFIRMED, old.movements.single().state)
        assertEquals(0L, old.unconfirmedOutMinor)
    }

    @Test
    fun thePhoneReadsTheReasonTheExecutionAndThePaymentInvestigation() {
        val json = """[{"operation_id":"op-1","result":"CONFLICT","note":"gasto_sin_permiso","incident_type":null,""" +
            """"incident_status":"OPEN","incident_resolved_at":null,"review_decision":"REJECTED","reviewed_at":null,""" +
            """"review_note":"Sin boleta","executed_at":null,"reconciliation_result":null},""" +
            """{"operation_id":"op-2","result":"CONFLICT","note":"retiro_sin_permiso","incident_type":null,""" +
            """"incident_status":"RESOLVED","incident_resolved_at":null,"review_decision":"APPROVED","reviewed_at":null,""" +
            """"review_note":"Para banco","executed_at":"2026-10-28T03:00:00+00:00","reconciliation_result":null},""" +
            """{"operation_id":"op-3","result":"ACCEPTED","note":null,"incident_type":null,"incident_status":null,""" +
            """"incident_resolved_at":null,"review_decision":null,"reviewed_at":null,"review_note":null,"executed_at":null,""" +
            """"reconciliation_result":"NOT_RECEIVED"}]"""
        val reviews = ReviewWire.decode(json)
        assertEquals("No aprobado por supervisión: Sin boleta; incidencia abierta", reviews.getValue("op-1").describe())
        assertTrue(reviews.getValue("op-2").executed)
        assertEquals("Aprobado y ejecutado: Para banco; incidencia resuelta", reviews.getValue("op-2").describe())
        assertEquals("Pago no recibido: en investigación; no se cobra de nuevo al cliente", reviews.getValue("op-3").describe())
        assertFalse(reviews.getValue("op-1").executed)
        // El servidor anterior a P19 no envía las columnas nuevas: se leen como ausentes.
        val old = ReviewWire.decode("""[{"operation_id":"op-4","result":"CONFLICT","note":null,"review_decision":"APPROVED"}]""")
        assertEquals(null, old.getValue("op-4").reviewNote)
        assertFalse(old.getValue("op-4").executed)
    }

    @Test
    fun theBlockedChargeReadsInSpanish() {
        assertEquals("No se cobra de nuevo: un pago de este ticket está en investigación", ServerNotes.describe("cobro_con_pago_en_investigacion"))
        assertEquals("El cobro está en investigación (no recibido): no se anula", ServerNotes.describe("cobro_en_investigacion"))
        assertEquals("No se cobra de nuevo: el pago de este ticket se recibió", ServerNotes.describe("cobro_con_pago_recibido"))
        assertEquals("No se cobra de nuevo: el nuevo intento habilitado ya se usó", ServerNotes.describe("reintento_ya_usado"))
    }
}
