package com.estacionamiento.domain

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.checkout.PaymentRules
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.tariff.AgreementTerms
import com.estacionamiento.domain.tariff.ChargeBreakdown
import com.estacionamiento.domain.tariff.InvalidStayTimesException
import com.estacionamiento.domain.tariff.TariffCalculator
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Los precios de estas pruebas son valores arbitrarios para verificar la
 * aritmética; no son tarifas del establecimiento.
 */
class TariffCalculatorTest {

    private val t0 = 1_700_000_000_000L
    private fun at(minutes: Long, seconds: Long = 0) = t0 + minutes * 60_000 + seconds * 1_000

    private val perMinute = TariffParams(
        tariffId = 1, version = 1, name = "Minuto", mode = TariffMode.PER_MINUTE,
        unitPrice = Money(25), unitMinutes = 1, fractionMinutes = 1,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )
    private val blocks = perMinute.copy(
        name = "Hora", mode = TariffMode.PER_BLOCK, unitPrice = Money(1200), unitMinutes = 60, fractionMinutes = 15,
    )

    private fun calc(p: TariffParams, minutes: Long, seconds: Long = 0, agreement: AgreementTerms? = null) =
        TariffCalculator.calculate(p, t0, at(minutes, seconds), agreement)

    // --- Duración ---

    @Test
    fun onlyCompleteMinutesCount() {
        assertEquals(0, TariffCalculator.durationMinutes(t0, t0))
        assertEquals(0, TariffCalculator.durationMinutes(t0, t0 + 1))
        assertEquals(0, TariffCalculator.durationMinutes(t0, at(0, 59)))
        assertEquals(1, TariffCalculator.durationMinutes(t0, at(1)))
        assertEquals(1, TariffCalculator.durationMinutes(t0, at(1, 59)))
        assertEquals(2, TariffCalculator.durationMinutes(t0, at(2)))
    }

    @Test(expected = InvalidStayTimesException::class)
    fun exitBeforeEntryIsRejected() {
        TariffCalculator.calculate(perMinute, t0, t0 - 1)
    }

    // --- Por minuto ---

    @Test
    fun perMinute() {
        assertEquals(Money(0), calc(perMinute, 0).total)
        assertEquals(Money(0), calc(perMinute, 0, 30).total)
        assertEquals(Money(25 * 47), calc(perMinute, 47).total)
        assertEquals(Money(25 * 47), calc(perMinute, 47, 59).total)
    }

    // --- Fracciones ---

    @Test
    fun blocksChargedByStartedFraction() {
        // 1200 por 60 min, fracción 15 => 300 por cada 15 min iniciados.
        assertEquals(Money(300), calc(blocks, 1).total)
        assertEquals(Money(300), calc(blocks, 15).total)
        assertEquals(Money(600), calc(blocks, 16).total)
        assertEquals(Money(1200), calc(blocks, 60).total)
        assertEquals(Money(1500), calc(blocks, 61).total)
        assertEquals(75, calc(blocks, 61).billedMinutes)
    }

    @Test
    fun wholeBlockWhenFractionEqualsUnit() {
        val hourly = blocks.copy(fractionMinutes = 60)
        assertEquals(Money(1200), calc(hourly, 1).total)
        assertEquals(Money(2400), calc(hourly, 61).total)
    }

    @Test
    fun nonIntegerFractionPriceRoundsHalfUpOnce() {
        // 1000 por 60 min, fracción 20 => 333,33… por fracción.
        val p = blocks.copy(unitPrice = Money(1000), fractionMinutes = 20)
        assertEquals(Money(333), calc(p, 20).total)   // 333,33
        assertEquals(Money(667), calc(p, 40).total)   // 666,67
        assertEquals(Money(1000), calc(p, 60).total)  // exacto, sin acumular errores
    }

    // --- Cortesía ---

    @Test
    fun graceFreeWithinThenFull() {
        val p = blocks.copy(graceMinutes = 10, graceMode = GraceMode.FREE_WITHIN_THEN_FULL)
        assertTrue(calc(p, 10).withinGrace)
        assertEquals(Money.ZERO, calc(p, 10).total)
        // 10 min 59 s siguen siendo 10 minutos completos: dentro de la cortesía.
        assertEquals(Money.ZERO, calc(p, 10, 59).total)
        // 11 min: se cobra todo desde la entrada, 1 fracción.
        assertEquals(Money(300), calc(p, 11).total)
        assertEquals(Money(600), calc(p, 16).total)
    }

    @Test
    fun graceAlwaysDeducted() {
        val p = blocks.copy(graceMinutes = 10, graceMode = GraceMode.ALWAYS_DEDUCTED)
        assertEquals(Money.ZERO, calc(p, 10).total)
        assertEquals(Money(300), calc(p, 25).total)  // 15 min cobrables
        assertEquals(Money(600), calc(p, 26).total)  // 16 min cobrables
        assertEquals(16, calc(p, 26).chargeableMinutes)
    }

    // --- Máximos ---

    @Test
    fun maxPerStay() {
        val p = blocks.copy(maxAmount = Money(5000))
        assertEquals(Money(4800), calc(p, 240).total)
        val r = calc(p, 600)
        assertTrue(r.capApplied)
        assertEquals(Money(12_000), r.timeAmount)
        assertEquals(Money(5000), r.total)
    }

    @Test
    fun maxPerWindow() {
        // Máximo 5000 por cada 1440 minutos cobrables.
        val p = blocks.copy(maxAmount = Money(5000), maxWindowMinutes = 1440)
        assertEquals(Money(5000), calc(p, 1440).total)
        // 1 día + 61 min: 5000 + 1500
        assertEquals(Money(6500), calc(p, 1440 + 61).total)
        // 2 días + 10 h: 5000 + 5000 + min(12000, 5000)
        assertEquals(Money(15_000), calc(p, 2 * 1440 + 600).total)
    }

    @Test
    fun flatTariff() {
        val p = perMinute.copy(name = "Fija", mode = TariffMode.FLAT, unitPrice = Money(3000), unitMinutes = 0, fractionMinutes = 0)
        assertEquals(Money(3000), calc(p, 0).total)
        assertEquals(Money(3000), calc(p, 5000).total)
        val withGrace = p.copy(graceMinutes = 5)
        assertEquals(Money.ZERO, calc(withGrace, 5).total)
        assertEquals(Money(3000), calc(withGrace, 6).total)
    }

    // --- Redondeo monetario ---

    @Test
    fun finalRoundingToStep() {
        val p = perMinute.copy(unitPrice = Money(23), roundingStep = 10)
        assertEquals(Money(230), calc(p.copy(rounding = AmountRounding.UP), 10).total)       // 230 exacto
        assertEquals(Money(260), calc(p.copy(rounding = AmountRounding.UP), 11).total)       // 253 -> 260
        assertEquals(Money(250), calc(p.copy(rounding = AmountRounding.HALF_UP), 11).total)  // 253 -> 250
        assertEquals(Money(350), calc(p.copy(rounding = AmountRounding.HALF_UP), 15).total)  // 345 -> 350
        assertEquals(Money(340), calc(p.copy(rounding = AmountRounding.DOWN), 15).total)     // 345 -> 340
        val r = calc(p.copy(rounding = AmountRounding.UP), 11)
        assertEquals(Money(7), r.roundingAdjustment)
    }

    // --- Convenios ---

    @Test
    fun agreementPercentDiscount() {
        val a = AgreementTerms("Empresa", AgreementKind.PERCENT_DISCOUNT, 2_500) // 25 %
        val r = calc(blocks, 61, agreement = a)
        assertEquals(Money(1500), r.cappedAmount)
        assertEquals(Money(375), r.discount)
        assertEquals(Money(1125), r.total)
    }

    @Test
    fun agreementFixedDiscountNeverNegative() {
        val a = AgreementTerms("Vale", AgreementKind.FIXED_DISCOUNT, 1000)
        assertEquals(Money(500), calc(blocks, 61, agreement = a).total)
        assertEquals(Money.ZERO, calc(blocks, 10, agreement = a).total)
    }

    @Test
    fun agreementFreeMinutes() {
        val a = AgreementTerms("Cliente", AgreementKind.FREE_MINUTES, 30)
        assertEquals(Money.ZERO, calc(blocks, 30, agreement = a).total)
        assertEquals(Money(300), calc(blocks, 31, agreement = a).total)
        assertEquals(Money(1200), calc(blocks, 90, agreement = a).total)
    }

    @Test
    fun invalidAgreementRejected() {
        assertNotNull(AgreementTerms("X", AgreementKind.PERCENT_DISCOUNT, 10_001).validationError())
        assertNotNull(AgreementTerms("X", AgreementKind.FIXED_DISCOUNT, -1).validationError())
    }

    // --- Determinismo e historia ---

    @Test
    fun sameInputsSameResult() {
        val p = blocks.copy(graceMinutes = 5, maxAmount = Money(5000), maxWindowMinutes = 1440, roundingStep = 50)
        val a = calc(p, 3000, 17)
        repeat(20) { assertEquals(a, calc(p, 3000, 17)) }
    }

    @Test
    fun snapshotKeepsHistoricalPriceAfterTariffChange() {
        val atEntry = TariffSnapshotCodec.encode(blocks)
        val changedLater = blocks.copy(version = 2, unitPrice = Money(2000))
        val fromSnapshot = TariffCalculator.calculate(TariffSnapshotCodec.decode(atEntry), t0, at(61))
        assertEquals(Money(1500), fromSnapshot.total)
        assertEquals(Money(2500), TariffCalculator.calculate(changedLater, t0, at(61)).total)
    }

    @Test
    fun breakdownLinesFitTicketWidth() {
        val p = blocks.copy(graceMinutes = 10, graceMode = GraceMode.ALWAYS_DEDUCTED, maxAmount = Money(5000), roundingStep = 100)
        val lines = ChargeBreakdown.lines(calc(p, 700), p, CurrencySpec("CLP", 0))
        assertTrue(lines.last().startsWith("TOTAL: "))
        assertTrue(lines.any { it.startsWith("Maximo aplicado") })
        lines.forEach { assertTrue("Línea larga: $it", it.length <= 32) }
    }

    // --- Pagos ---

    @Test
    fun paymentRules() {
        assertNull(PaymentRules.validate(Money(1500), Money.ZERO, Money(1500), false))
        assertNotNull(PaymentRules.validate(Money(1500), Money.ZERO, Money(1000), false))
        assertNull(PaymentRules.validate(Money(1500), Money.ZERO, Money(1000), true))
        assertNotNull(PaymentRules.validate(Money(1500), Money.ZERO, Money(1600), true))
        assertNotNull(PaymentRules.validate(Money(1500), Money.ZERO, Money(-1), true))
        assertNull(PaymentRules.validate(Money.ZERO, Money.ZERO, Money.ZERO, false))
        assertFalse(PaymentRules.validate(Money(1500), Money(1500), Money(1), true) == null)
    }

    @Test
    fun graceTextForPrintedTickets() {
        assertNull(ChargeBreakdown.graceText(blocks))
        assertEquals("Cortesia: 10 min sin costo",
            ChargeBreakdown.graceText(blocks.copy(graceMinutes = 10, graceMode = GraceMode.FREE_WITHIN_THEN_FULL)))
        assertEquals("Cortesia: 10 min (se descuentan)",
            ChargeBreakdown.graceText(blocks.copy(graceMinutes = 10, graceMode = GraceMode.ALWAYS_DEDUCTED)))
    }
}
