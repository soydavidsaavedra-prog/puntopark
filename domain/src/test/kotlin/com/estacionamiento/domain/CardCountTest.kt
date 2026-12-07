package com.estacionamiento.domain

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.cash.CardCheck
import com.estacionamiento.domain.cash.ReportRow
import com.estacionamiento.domain.cash.ShiftCalculator
import com.estacionamiento.domain.cash.ShiftCloseReport
import com.estacionamiento.domain.cash.ShiftPayment
import com.estacionamiento.domain.cash.ShiftReportCodec
import com.estacionamiento.domain.cash.ShiftReportLayout
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.sync.CardCount
import com.estacionamiento.domain.sync.OperationPayloads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Arqueo de tarjeta (pedido del dueño, 07-11-2026): el total de la máquina (débito más
 * crédito) se compara con lo registrado como tarjeta, y el total efectivo + tarjeta dice si
 * una diferencia es un medio de pago mal elegido o un faltante real.
 */
class CardCountTest {
    private val payments = listOf(
        ShiftPayment(Money(5_000), "Efectivo", PaymentMethodKind.CASH, voided = false),
        ShiftPayment(Money(3_000), "Tarjeta", PaymentMethodKind.ELECTRONIC, voided = false),
        ShiftPayment(Money(2_000), "Tarjeta", PaymentMethodKind.ELECTRONIC, voided = false),
        ShiftPayment(Money(9_999), "Tarjeta", PaymentMethodKind.ELECTRONIC, voided = true),
    )
    private val summary = ShiftCalculator.summarize(Money(10_000), payments, emptyList())

    private fun report(cash: Long, card: Long?, note: String? = null) = ShiftCloseReport.build(
        businessName = "P", currency = CurrencySpec("CLP", 0), shiftUuid = "00000000-0000-0000-0000-000000000001",
        openedAt = 1, closedAt = 2, openedByName = "A", closedByName = "B", summary = summary, payments = payments,
        movements = emptyList(), voids = emptyList(), agreementExits = 0, ticketExits = 0,
        countedCash = Money(cash), note = note, countedCard = card?.let(::Money),
    )

    @Test
    fun theCardDifferenceIsMachineMinusSystemWithoutVoidedPayments() {
        assertEquals(Money(5_000), summary.electronicSales)
        assertEquals(Money(-1_000), ShiftCalculator.cardDifference(summary, Money(4_000)))
        assertEquals(Money.ZERO, ShiftCalculator.totalDifference(summary, Money(16_000), Money(4_000)))
    }

    @Test
    fun theCloseAsksForTheMachineTotalAndAReasonForAnyDifference() {
        assertTrue(ShiftCalculator.closeError(summary, Money(15_000), null, null)!!.contains("máquina"))
        assertTrue(ShiftCalculator.closeError(summary, Money(15_000), Money(-1), null)!!.contains("negativo"))
        assertEquals(null, ShiftCalculator.closeError(summary, Money(15_000), Money(5_000), null))
        assertTrue(ShiftCalculator.closeError(summary, Money(15_000), Money(4_000), null)!!.contains("tarjeta"))
        assertEquals(null, ShiftCalculator.closeError(summary, Money(15_000), Money(4_000), "Voucher anulado"))
        assertTrue(ShiftCalculator.closeError(summary, Money(16_000), Money(4_000), " ")!!.contains("caja"))
    }

    @Test
    fun compensatedDifferencesPointToAWrongPaymentMethod() {
        assertEquals("Efectivo y tarjeta cuadran.", CardCheck.verdict(0, 0))
        assertTrue(CardCheck.verdict(1_000, -1_000).contains("medio de pago equivocado"))
        assertTrue(CardCheck.verdict(-2_000, 1_000).startsWith("Faltante"))
        assertTrue(CardCheck.verdict(0, 500).startsWith("Sobrante"))
    }

    @Test
    fun theReportKeepsTheCardCountThroughTheCodecAndShowsTheTotal() {
        val r = report(cash = 16_000, card = 4_000, note = "Cobro con tarjeta anotado en efectivo")
        assertEquals(-1_000L, r.cardDifferenceMinor)
        assertEquals(20_000L, r.expectedTotalMinor)
        assertEquals(0L, r.totalDifferenceMinor)
        assertEquals(r, ShiftReportCodec.decode(ShiftReportCodec.encode(r)))
        val rows = ShiftReportLayout.rows(r, { "f" }, { "h" }, "ahora")
        assertTrue(rows.any { it is ReportRow.Heading && it.text == "CUADRATURA DE TARJETA" })
        assertTrue(rows.any { it is ReportRow.Value && it.label == "DIFERENCIA TOTAL" })
        assertTrue(rows.any { it is ReportRow.Note && it.text.contains("medio de pago equivocado") })
    }

    @Test
    fun aCloseWithoutCardCountHasNoCardSectionAndVersionThreeStillReads() {
        val r = report(cash = 15_000, card = null)
        assertNull(r.totalDifferenceMinor)
        assertFalse(ShiftReportLayout.rows(r, { "f" }, { "h" }, "ahora").any { it is ReportRow.Heading && it.text.contains("TARJETA") })
        val v4 = ShiftReportCodec.encode(report(cash = 15_000, card = 5_000))
        val v3 = v4.lines().joinToString("\n") { line ->
            when {
                line == "v|4" -> "v|3"
                line.startsWith("h|") -> line.split("|").dropLast(1).joinToString("|")
                else -> line
            }
        }
        assertNull(ShiftReportCodec.decode(v3).countedCardMinor)
        assertEquals(r, ShiftReportCodec.decode(ShiftReportCodec.encode(r)))
    }

    @Test
    fun thePayloadCarriesTheCardKeysOnlyWithACardCount() {
        val with = OperationPayloads.shiftClosed("s", 1, 15_000, 15_000, 0, null, CardCount(5_000, 4_000))
        assertTrue(with.contains("\"cardExpectedClp\":5000"))
        assertTrue(with.contains("\"cardDeclaredClp\":4000"))
        assertTrue(with.contains("\"cardDifferenceClp\":-1000"))
        assertFalse(OperationPayloads.shiftClosed("s", 1, 15_000, 15_000, 0, null).contains("card"))
    }
}
