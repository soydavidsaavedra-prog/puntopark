package com.estacionamiento.domain

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.model.SpecialTicketIssueStatus
import com.estacionamiento.domain.model.SpecialTicketMode
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.pricing.AgreementCandidate
import com.estacionamiento.domain.pricing.AgreementRules
import com.estacionamiento.domain.pricing.PaymentVoidRules
import com.estacionamiento.domain.pricing.PricingResolver
import com.estacionamiento.domain.pricing.SpecialTicketRules
import com.estacionamiento.domain.pricing.SpecialTicketTerms
import com.estacionamiento.domain.pricing.TariffCandidate
import com.estacionamiento.domain.pricing.TariffRules
import com.estacionamiento.domain.pricing.TicketIssueState
import com.estacionamiento.domain.pricing.Validity
import com.estacionamiento.domain.tariff.AgreementTerms
import com.estacionamiento.domain.tariff.TariffCalculator
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Precios arbitrarios para verificar la aritmética; no son tarifas del establecimiento. */
class PricingTest {
    private val t0 = 1_700_000_000_000L
    private fun at(minutes: Long) = t0 + minutes * 60_000
    private val clp = CurrencySpec.CLP

    private val perMinute = TariffParams(
        tariffId = 1, version = 1, name = "Minuto", mode = TariffMode.PER_MINUTE,
        unitPrice = Money(10), unitMinutes = 1, fractionMinutes = 1,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )
    private val other = perMinute.copy(tariffId = 2, name = "Otra", unitPrice = Money(5))

    // --- Cargo inicial, mínimo y tipo de vehículo en la tarifa ---

    @Test
    fun initialAmountIsAddedOnceAndCountsInsideTheCap() {
        val p = perMinute.copy(initialAmount = Money(100), maxAmount = Money(500), maxWindowMinutes = 60)
        assertEquals(Money(400), TariffCalculator.calculate(p, t0, at(30)).total) // 100 + 30×10
        // Dos ventanas: la primera llega al máximo (100 + 600 → 500), la segunda 10 min.
        val r = TariffCalculator.calculate(p, t0, at(70))
        assertEquals(Money(600), r.total)
        assertEquals(Money(100), r.initialAmount)
        assertTrue(r.capApplied)
    }

    @Test
    fun minimumRaisesShortStaysButNotGraceOnes() {
        val p = perMinute.copy(minAmount = Money(300), graceMinutes = 5)
        assertEquals(Money.ZERO, TariffCalculator.calculate(p, t0, at(5)).total)
        val r = TariffCalculator.calculate(p, t0, at(6))
        assertEquals(Money(300), r.total)
        assertTrue(r.minimumApplied)
        assertEquals(Money(400), TariffCalculator.calculate(p, t0, at(40)).total)
    }

    @Test
    fun newTariffFieldsAreValidated() {
        assertNotNull(perMinute.copy(initialAmount = Money(-1)).validationError())
        assertNotNull(perMinute.copy(minAmount = Money(600), maxAmount = Money(500)).validationError())
        assertNotNull(perMinute.copy(mode = TariffMode.FLAT, initialAmount = Money(1)).validationError())
        assertNull(perMinute.copy(minAmount = Money(500), maxAmount = Money(500)).validationError())
    }

    @Test
    fun snapshotKeepsNewFieldsAndReadsOldSnapshots() {
        val p = perMinute.copy(initialAmount = Money(100), minAmount = Money(200), vehicleTypeId = 3, vehicleTypeName = "Moto")
        assertEquals(p, TariffSnapshotCodec.decode(TariffSnapshotCodec.encode(p)))
        // Una instantánea anterior (sin las claves nuevas) se lee con valores neutros.
        val old = TariffSnapshotCodec.encode(perMinute)
        assertEquals(perMinute, TariffSnapshotCodec.decode(old))
    }

    // --- Prioridad ---

    @Test
    fun tariffOnlyWhenNothingElseApplies() {
        val p = PricingResolver.price(perMinute, t0, at(30), clp)
        assertEquals(PricingSource.TARIFF, p.source)
        assertEquals(Money(300), p.total)
        assertEquals("TOTAL: CLP 300", p.lines.last())
    }

    @Test
    fun agreementDiscountAndAgreedTariff() {
        val pct = PricingResolver.price(perMinute, t0, at(30), clp, AgreementTerms("Vecinos", AgreementKind.PERCENT_DISCOUNT, 5_000))
        assertEquals(PricingSource.AGREEMENT, pct.source)
        assertEquals(Money(150), pct.total)
        assertEquals("Convenio: Vecinos", pct.lines.first())

        val agreed = PricingResolver.price(
            perMinute, t0, at(30), clp, AgreementTerms("Empresa", AgreementKind.AGREED_TARIFF, 0), agreedTariff = other,
        )
        assertEquals(Money(150), agreed.total)
        assertTrue(agreed.lines.contains("Tarifa: Otra"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun agreedTariffAgreementWithoutTariffFails() {
        PricingResolver.price(perMinute, t0, at(30), clp, AgreementTerms("Empresa", AgreementKind.AGREED_TARIFF, 0))
    }

    @Test
    fun specialTicketWinsOverAgreementWithoutStacking() {
        val ticket = SpecialTicketTerms("Evento", SpecialTicketMode.FLAT_PRICE, 1_000, null)
        val p = PricingResolver.price(
            perMinute, t0, at(300), clp, agreement = AgreementTerms("Vecinos", AgreementKind.PERCENT_DISCOUNT, 5_000), ticket = ticket,
        )
        assertEquals(PricingSource.SPECIAL_TICKET, p.source)
        assertEquals(Money(1_000), p.total)
        assertFalse(p.lines.any { it.contains("Vecinos") })
    }

    @Test
    fun flatTicketChargesOvertimeWithItsTariffFromTheEndOfCoveredTime() {
        val ticket = SpecialTicketTerms("Cine", SpecialTicketMode.FLAT_PRICE, 1_000, 120)
        assertEquals(Money(1_000), PricingResolver.price(perMinute, t0, at(120), clp, ticket = ticket).total)
        val p = PricingResolver.price(perMinute.copy(graceMinutes = 10), t0, at(150), clp, ticket = ticket, overtimeTariff = other)
        assertEquals(Money(30 * 5), p.overtime!!.total) // sin cortesía en el exceso
        assertEquals(Money(1_150), p.total)
        assertTrue(p.lines.contains("Tarifa exceso: Otra"))
    }

    @Test
    fun freeAndPercentTickets() {
        val free = PricingResolver.price(perMinute, t0, at(60), clp, ticket = SpecialTicketTerms("Cortesia", SpecialTicketMode.FREE, 0, 60))
        assertEquals(Money.ZERO, free.total)
        val pct = PricingResolver.price(perMinute, t0, at(60), clp, ticket = SpecialTicketTerms("Mitad", SpecialTicketMode.PERCENT_DISCOUNT, 5_000, null))
        assertEquals(Money(300), pct.total)
        assertTrue(pct.lines.any { it.startsWith("Ticket Mitad: -") })
    }

    @Test
    fun ticketDefinitionsAreValidated() {
        assertNotNull(SpecialTicketTerms("x", SpecialTicketMode.FREE, 5, null).validationError())
        assertNotNull(SpecialTicketTerms("x", SpecialTicketMode.PERCENT_DISCOUNT, 0, null).validationError())
        assertNotNull(SpecialTicketTerms("x", SpecialTicketMode.PERCENT_DISCOUNT, 100, 60).validationError())
        assertNotNull(SpecialTicketTerms("x", SpecialTicketMode.FLAT_PRICE, 100, 0).validationError())
        assertNotNull(SpecialTicketRules.definitionError(SpecialTicketTerms("x", SpecialTicketMode.FREE, 0, null), Validity(10, 5), null))
        assertNotNull(SpecialTicketRules.definitionError(SpecialTicketTerms("x", SpecialTicketMode.FREE, 0, null), Validity(0, null), 0))
    }

    // --- Uso de tickets ---

    @Test
    fun ticketUseRespectsValidityUsesAndStatus() {
        val t = TicketIssueState(SpecialTicketIssueStatus.ACTIVE, Validity(at(0), at(100)), maxUses = 2, usesCount = 0)
        assertNull(SpecialTicketRules.useError(t, at(50)))
        assertNotNull(SpecialTicketRules.useError(t, at(-1)))
        assertNotNull(SpecialTicketRules.useError(t, at(101)))
        assertNotNull(SpecialTicketRules.useError(t.copy(status = SpecialTicketIssueStatus.VOIDED), at(50)))

        val once = SpecialTicketRules.afterUse(t)
        assertEquals(SpecialTicketIssueStatus.ACTIVE, once.status)
        val twice = SpecialTicketRules.afterUse(once)
        assertEquals(SpecialTicketIssueStatus.EXHAUSTED, twice.status)
        assertNotNull(SpecialTicketRules.useError(twice, at(50)))
        // Sin límite de usos nunca se agota.
        val unlimited = t.copy(maxUses = null, usesCount = 1_000)
        assertNull(SpecialTicketRules.useError(unlimited, at(50)))
        assertEquals(SpecialTicketIssueStatus.ACTIVE, SpecialTicketRules.afterUse(unlimited).status)
    }

    // --- Convenios ---

    @Test
    fun agreementApplicability() {
        val a = AgreementCandidate("Vecinos", true, Validity(at(0), at(100)), vehicleTypeId = 1)
        assertNull(AgreementRules.applyError(a, 1, at(10)))
        assertNotNull(AgreementRules.applyError(a, 2, at(10)))
        assertNotNull(AgreementRules.applyError(a, null, at(10)))
        assertNotNull(AgreementRules.applyError(a, 1, at(200)))
        assertNotNull(AgreementRules.applyError(a.copy(active = false), 1, at(10)))
        assertNull(AgreementRules.applyError(a.copy(vehicleTypeId = null), 2, at(10)))
    }

    // --- Tarifas por tipo de vehículo ---

    private fun cand(id: Long, type: Long?, from: Long, to: Long?, active: Boolean = true) =
        TariffCandidate(id, "T$id", type, Validity(from, to), active)

    @Test
    fun overlappingTariffsForTheSameVehicleTypeAreRejected() {
        val existing = listOf(cand(1, 7, at(0), at(100)), cand(2, null, at(0), null), cand(3, 8, at(0), null))
        assertNotNull(TariffRules.overlapError(cand(9, 7, at(50), null), existing))
        assertNull(TariffRules.overlapError(cand(9, 7, at(101), null), existing))
        assertNull("Las tarifas sin tipo se eligen a mano", TariffRules.overlapError(cand(9, null, at(0), null), existing))
        assertNull("Una tarifa inactiva no choca", TariffRules.overlapError(cand(9, 7, at(50), null, active = false), existing))
        assertNull("Editar la misma tarifa no choca consigo", TariffRules.overlapError(cand(1, 7, at(0), at(200)), existing))
        assertNotNull(TariffRules.overlapError(cand(9, 7, at(10), at(5)), existing))
    }

    @Test
    fun tariffSuggestionForVehicleType() {
        val all = listOf(cand(1, 7, at(0), at(100)), cand(2, null, at(0), null), cand(4, 7, at(101), null))
        assertEquals(1L, TariffRules.suggested(all, 7, at(50))?.id)
        assertEquals(4L, TariffRules.suggested(all, 7, at(150))?.id)
        assertNull(TariffRules.suggested(all, 8, at(50)))
        assertNull(TariffRules.suggested(all, null, at(50)))
        assertEquals(listOf(1L, 2L), TariffRules.usable(all, 7, at(50)).map { it.id })
        assertEquals(listOf(2L), TariffRules.usable(all, 8, at(50)).map { it.id })
    }

    // --- Anulación de pagos ---

    @Test
    fun paymentVoidNeedsReasonAndRecomputesBalance() {
        assertNotNull(PaymentVoidRules.voidError(false, " "))
        assertNotNull(PaymentVoidRules.voidError(false, "x"))
        assertNotNull(PaymentVoidRules.voidError(true, "Cobro duplicado"))
        assertNull(PaymentVoidRules.voidError(false, "Cobro duplicado"))
        assertEquals(Money(200) to Money(300), PaymentVoidRules.recompute(Money(500), listOf(Money(200))))
        assertEquals(Money.ZERO to Money(500), PaymentVoidRules.recompute(Money(500), emptyList()))
    }
}
