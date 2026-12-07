package com.estacionamiento.domain

import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.SpecialTicketMode
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.pricing.EntryMode
import com.estacionamiento.domain.pricing.EntryModeRules
import com.estacionamiento.domain.pricing.EntrySelection
import com.estacionamiento.domain.pricing.PricingResolver
import com.estacionamiento.domain.pricing.SpecialTicketTerms
import com.estacionamiento.domain.pricing.TariffCandidate
import com.estacionamiento.domain.pricing.TariffRules
import com.estacionamiento.domain.pricing.Validity
import com.estacionamiento.domain.tariff.AgreementTerms
import com.estacionamiento.domain.tariff.DailyExcessPendingException
import com.estacionamiento.domain.tariff.DailyTicket
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ticket diario: $4.000 por las primeras 24 h desde el ingreso, sin cortesía ni
 * reinicio a medianoche. Pasadas las 24 h la regla está pendiente: la app no cobra.
 */
class DailyTicketTest {
    private val t0 = 1_700_000_000_000L
    private fun at(minutes: Long, seconds: Long = 0) = t0 + minutes * 60_000 + seconds * 1_000
    private val clp = CurrencySpec.CLP

    private val daily = TariffParams(
        tariffId = 3, version = 1, name = "Ticket diario", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(4000), unitMinutes = 1440, fractionMinutes = 1440,
        graceMinutes = 0, graceMode = GraceMode.ALWAYS_DEDUCTED,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
        quickMode = TariffQuickMode.DAILY,
    )
    private val general = daily.copy(
        tariffId = 1, name = "General", unitPrice = Money(900), unitMinutes = 30, fractionMinutes = 30,
        quickMode = TariffQuickMode.GENERAL,
    )

    private fun price(p: TariffParams, minutes: Long, seconds: Long = 0) = PricingResolver.price(p, t0, at(minutes, seconds), clp).total

    @Test
    fun firstTwentyFourHoursCostTheDailyPrice() {
        assertEquals(Money(4000), price(daily, 1))
        assertEquals(Money(4000), price(daily, 60))
        // De 23:00 a 01:00 son 2 h: no se reinicia a medianoche.
        assertEquals(Money(4000), price(daily, 120))
        assertEquals(Money(4000), price(daily, 1440))
        // 24 h y 59 s siguen siendo 1440 minutos completos.
        assertEquals(Money(4000), price(daily, 1440, 59))
    }

    @Test
    fun beyondTwentyFourHoursIsNotChargedWithAnInventedRule() {
        for (minutes in listOf(1441L, 25 * 60L, 49 * 60L, 72 * 60L)) {
            val e = assertThrows(DailyExcessPendingException::class.java) { price(daily, minutes) }
            assertEquals(DailyTicket.EXCESS_PENDING_MESSAGE, e.message)
        }
    }

    @Test
    fun liveEstimatesKnowWhenThereIsNoPrice() {
        assertFalse(DailyTicket.excessPending(daily, 1440))
        assertTrue(DailyTicket.excessPending(daily, 1441))
        assertFalse(DailyTicket.excessPending(general, 10_000))
    }

    @Test
    fun theGuardHoldsWithDiscountsToo() {
        val discount = AgreementTerms("Vecinos", AgreementKind.PERCENT_DISCOUNT, 1000)
        assertThrows(DailyExcessPendingException::class.java) {
            PricingResolver.price(daily, t0, at(1441), clp, agreement = discount)
        }
        val percentTicket = SpecialTicketTerms("Promo", SpecialTicketMode.PERCENT_DISCOUNT, 1000, null)
        assertThrows(DailyExcessPendingException::class.java) {
            PricingResolver.price(daily, t0, at(1441), clp, ticket = percentTicket)
        }
        // Un ticket de precio fijo cuyo exceso caería en el ticket diario tampoco se calcula.
        val flat = SpecialTicketTerms("Evento", SpecialTicketMode.FLAT_PRICE, 2000, 60)
        assertThrows(DailyExcessPendingException::class.java) {
            PricingResolver.price(daily, t0, at(60 + 1441), clp, ticket = flat)
        }
    }

    @Test
    fun generalIsNotAffectedByTheDailyGuard() {
        assertEquals(Money(45_000), price(general, 25 * 60))
    }

    @Test
    fun dailyConfigurationIsValidated() {
        assertNull(daily.validationError())
        assertNotNull(daily.copy(unitMinutes = 30, fractionMinutes = 30).validationError())
        assertNotNull(daily.copy(fractionMinutes = 720).validationError())
        assertNotNull(daily.copy(mode = TariffMode.FLAT).validationError())
        assertNotNull(daily.copy(graceMinutes = 10).validationError())
        assertNotNull(daily.copy(maxAmount = Money(4000)).validationError())
        assertNotNull(daily.copy(minAmount = Money(4000)).validationError())
        // El precio sí lo edita el administrador.
        assertNull(daily.copy(unitPrice = Money(4500)).validationError())
    }

    @Test
    fun generalAndTruckMarksAreValidated() {
        assertNull(general.validationError())
        assertNotNull(general.copy(vehicleTypeId = 4).validationError())
        val truck = general.copy(name = "Camión", unitPrice = Money(1500), quickMode = TariffQuickMode.TRUCK)
        assertNotNull(truck.validationError())
        assertNull(truck.copy(vehicleTypeId = 4).validationError())
    }

    @Test
    fun snapshotKeepsTheModeAndOldSnapshotsStayAsTheyWere() {
        val decoded = TariffSnapshotCodec.decode(TariffSnapshotCodec.encode(daily))
        assertEquals(TariffQuickMode.DAILY, decoded.quickMode)
        assertEquals(daily, decoded)
        val unmarked = daily.copy(quickMode = null)
        assertFalse(TariffSnapshotCodec.encode(unmarked).contains("qm="))
        assertNull(TariffSnapshotCodec.decode(TariffSnapshotCodec.encode(unmarked)).quickMode)
    }

    // --- Ingreso ---

    private val always = Validity(0, null)
    private val now = 1_000_000L
    private val normalC = TariffCandidate(1, "General", null, always, true, TariffQuickMode.GENERAL)
    private val dailyC = TariffCandidate(3, "Ticket diario", null, always, true, TariffQuickMode.DAILY)
    private val oldC = TariffCandidate(5, "Antigua", null, always, true)

    @Test
    fun dailyEntryUsesOnlyTheDailyTariff() {
        assertEquals(EntrySelection.Ready(EntryMode.DAILY, null, 3), EntryModeRules.resolve(EntryMode.DAILY, listOf(normalC, dailyC), null, emptyList(), now))
        // Sin tarifa de ticket diario no se cae a otra.
        assertTrue(EntryModeRules.resolve(EntryMode.DAILY, listOf(normalC, oldC), null, emptyList(), now) is EntrySelection.Unavailable)
        assertTrue(EntryModeRules.resolve(EntryMode.DAILY, listOf(dailyC.copy(active = false)), null, emptyList(), now) is EntrySelection.Unavailable)
    }

    @Test
    fun normalEntryPrefersTheGeneralTariffAndNeverOffersTheDailyOne() {
        assertEquals(EntrySelection.Ready(EntryMode.NORMAL, null, 1), EntryModeRules.resolve(EntryMode.NORMAL, listOf(normalC, dailyC, oldC), null, emptyList(), now))
        assertEquals(listOf(1L, 5L), EntryModeRules.normalTariffs(listOf(normalC, dailyC, oldC), emptyList(), now).map { it.id })
        // Solo con el ticket diario configurado, el ingreso normal no está disponible.
        assertTrue(EntryModeRules.resolve(EntryMode.NORMAL, listOf(dailyC), null, emptyList(), now) is EntrySelection.Unavailable)
    }

    @Test
    fun dailyTariffAndDailyModeOnlyGoTogether() {
        assertNull(EntryModeRules.tariffMismatch(EntryMode.DAILY, TariffQuickMode.DAILY))
        assertNotNull(EntryModeRules.tariffMismatch(EntryMode.DAILY, TariffQuickMode.GENERAL))
        assertNotNull(EntryModeRules.tariffMismatch(EntryMode.DAILY, null))
        assertNotNull(EntryModeRules.tariffMismatch(EntryMode.NORMAL, TariffQuickMode.DAILY))
        assertNull(EntryModeRules.tariffMismatch(EntryMode.NORMAL, null))
    }

    @Test
    fun twoActiveTariffsCannotShareAMode() {
        val other = dailyC.copy(id = 9, name = "Diario 2")
        assertNotNull(TariffRules.overlapError(other, listOf(normalC, dailyC)))
        assertNull(TariffRules.overlapError(other, listOf(normalC, dailyC.copy(active = false))))
        assertNull(TariffRules.overlapError(other.copy(validity = Validity(0, now)), listOf(dailyC.copy(validity = Validity(now + 1, null)))))
        // Las tarifas sin modalidad se siguen eligiendo a mano, como antes.
        assertNull(TariffRules.overlapError(oldC.copy(id = 6), listOf(oldC)))
    }
}
