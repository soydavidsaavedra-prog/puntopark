package com.estacionamiento.domain

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.cash.ReportRow
import com.estacionamiento.domain.cash.ShiftCalculator
import com.estacionamiento.domain.cash.ShiftCloseReport
import com.estacionamiento.domain.cash.ShiftPayment
import com.estacionamiento.domain.cash.ShiftReportCodec
import com.estacionamiento.domain.cash.ShiftReportLayout
import com.estacionamiento.domain.cash.VoidLine
import com.estacionamiento.domain.model.PaymentMethodKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Los dos problemas vistos en el teléfono: el efectivo esperado sin los cobros en efectivo
 * (método sin clasificar) y las anulaciones sin el vínculo con el pago original.
 */
class CashReconciliationTest {
    private val voided = VoidLine(
        at = 1_700_003_000_000, methodName = "EFECTIVO", amountMinor = 900, reason = "Cobro duplicado PRUEBA",
        stayCode = "K7M2Q9", paidAt = 1_700_002_000_000, paymentUuid = "9a8b7c6d-0000-4000-8000-000000000001",
    )

    private fun report(voids: List<VoidLine>, payments: List<ShiftPayment>) = ShiftCloseReport.build(
        businessName = "NEGOCIO PRUEBA", currency = CurrencySpec.CLP, shiftUuid = "0f1e2d3c-0000-4000-8000-000000000002",
        openedAt = 1_700_000_000_000, closedAt = 1_700_030_000_000, openedByName = "Empleado PRUEBA", closedByName = "Empleado PRUEBA",
        summary = ShiftCalculator.summarize(Money(10_000), payments, emptyList()), payments = payments,
        movements = emptyList(), voids = voids, agreementExits = 0, ticketExits = 0, countedCash = Money(10_900), note = null,
    )

    private val cashAndVoid = listOf(
        ShiftPayment(Money(900), "EFECTIVO", PaymentMethodKind.CASH, voided = false),
        ShiftPayment(Money(900), "EFECTIVO", PaymentMethodKind.CASH, voided = true),
    )

    @Test
    fun aCashChargeWithAClassifiedMethodIsExpectedInTheDrawer() {
        // En dev llegó: fondo 10.000 + cobro «EFECTIVO» 900 sin clasificar → esperado 10.000.
        val unclassified = ShiftCalculator.summarize(Money(10_000), listOf(ShiftPayment(Money(900), "EFECTIVO", PaymentMethodKind.UNSPECIFIED, false)), emptyList())
        assertEquals(Money(10_000), unclassified.expectedCash)
        assertEquals(Money(900), unclassified.unclassifiedSales)
        // Clasificado como efectivo, el mismo cobro sí está en el cajón.
        val classified = ShiftCalculator.summarize(Money(10_000), listOf(ShiftPayment(Money(900), "EFECTIVO", PaymentMethodKind.CASH, false)), emptyList())
        assertEquals(Money(10_900), classified.expectedCash)
    }

    @Test
    fun aVoidIsSubtractedOnceAndKeepsTheLinkToTheOriginalPayment() {
        val r = report(listOf(voided), cashAndVoid)
        assertEquals(10_900L, r.expectedCashMinor) // 10.000 + 900 vigente; el anulado no resta dos veces
        assertEquals(900L, r.totalCollectedMinor)
        assertEquals(1, r.voidedCount)
        assertEquals(900L, r.voidedAmountMinor)
        val decoded = ShiftReportCodec.decode(ShiftReportCodec.encode(r))
        assertEquals(r, decoded)
        assertEquals("K7M2Q9", decoded.voids.single().stayCode)
        assertEquals(1_700_002_000_000, decoded.voids.single().paidAt)
        assertEquals(voided.paymentUuid, decoded.voids.single().paymentUuid)

        val notes = ShiftReportLayout.rows(r, { "f" }, { "h$it" }, "ahora").filterIsInstance<ReportRow.Note>().map { it.text }
        val line = notes.single { "EFECTIVO" in it && "900" in it }
        assertTrue(line, "K7M-2Q9" in line || "K7M2Q9" in line)
        assertTrue(line, "cobrado" in line)
        assertTrue(line, "Cobro duplicado PRUEBA" in line)
    }

    @Test
    fun reportsSavedBeforeTheLinkStillOpen() {
        val r = report(listOf(voided), cashAndVoid)
        // Formato anterior: la línea de anulación tenía solo 5 campos.
        val old = ShiftReportCodec.encode(r).lines().joinToString("\n") { if (it.startsWith("a|")) it.split('|').take(5).joinToString("|") else it }
        val v = ShiftReportCodec.decode(old).voids.single()
        assertEquals(900L, v.amountMinor)
        assertNull(v.stayCode)
        assertNull(v.paidAt)
        assertNull(v.paymentUuid)
    }
}
