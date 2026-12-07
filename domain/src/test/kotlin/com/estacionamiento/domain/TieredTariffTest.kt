package com.estacionamiento.domain

import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.tariff.TariffCalculator
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import com.estacionamiento.domain.tariff.TariffTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Tarifa por tramos: 0-20 min $500, 21-40 $800, 41-60 $1500 y luego $500 cada 20 min. */
class TieredTariffTest {
    private val tiers = listOf(TariffTier(20, Money(500)), TariffTier(40, Money(800)), TariffTier(60, Money(1500)))
    private val tariff = TariffParams(
        tariffId = 1, version = 1, name = "General", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(500), unitMinutes = 20, fractionMinutes = 20,
        graceMinutes = 0, graceMode = GraceMode.ALWAYS_DEDUCTED,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
        tiers = tiers,
    )

    private fun total(minutes: Long, seconds: Long = 0) =
        TariffCalculator.calculate(tariff, 0, minutes * 60_000 + seconds * 1000).total.minor

    @Test
    fun paulinaRates() {
        val expected = mapOf(
            0L to 500L, 1L to 500L, 10L to 500L, 20L to 500L,
            21L to 800L, 30L to 800L, 40L to 800L,
            41L to 1500L, 60L to 1500L,
            61L to 2000L, 80L to 2000L,
            81L to 2500L, 100L to 2500L,
            101L to 3000L, 120L to 3000L, 180L to 4500L,
        )
        for ((m, price) in expected) assertEquals("$m min", price, total(m))
    }

    @Test
    fun oneHourFortyIs2500() = assertEquals(2500L, total(100))

    @Test
    fun looseSecondsDoNotCount() = assertEquals(500L, total(20, 59))

    @Test
    fun snapshotKeepsTheTiers() {
        val back = TariffSnapshotCodec.decode(TariffSnapshotCodec.encode(tariff))
        assertEquals(tariff, back)
        // Sin tramos, la instantánea no cambia respecto de antes.
        val plain = tariff.copy(tiers = emptyList())
        assertEquals(false, TariffSnapshotCodec.encode(plain).contains("tr="))
    }

    @Test
    fun parseAndFormat() {
        assertEquals(tiers, TariffTier.parse("20=500, 40=800, 60=1.500"))
        assertEquals(tiers, TariffTier.parse(TariffTier.format(tiers)))
        assertEquals(emptyList<TariffTier>(), TariffTier.parse(" "))
        assertNull(TariffTier.parse("20-500"))
    }

    @Test
    fun validation() {
        assertNull(tariff.validationError())
        assertNotNull(tariff.copy(tiers = tiers.reversed()).validationError())
        assertNotNull(tariff.copy(tiers = listOf(TariffTier(20, Money(800)), TariffTier(40, Money(500)))).validationError())
        assertNotNull(tariff.copy(mode = TariffMode.PER_MINUTE, unitMinutes = 1, fractionMinutes = 1).validationError())
        assertNotNull(tariff.copy(maxAmount = Money(5000), maxWindowMinutes = 1440).validationError())
    }
}
