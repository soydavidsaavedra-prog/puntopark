package com.estacionamiento.domain

import com.estacionamiento.core.Money
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.tariff.TariffCalculator
import com.estacionamiento.domain.tariff.TariffParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Reglas confirmadas por el establecimiento: General $900 y Camión $1.500 por
 * bloque de 30 minutos, cortesía inicial 0 (editable) descontada antes de contar
 * bloques, solo minutos completos y sin máximo diario. El motor ya las cumple con
 * PER_BLOCK 30/30 y ALWAYS_DEDUCTED; estas pruebas fijan los casos acordados.
 */
class ConfirmedTariffsTest {

    private val t0 = 1_700_000_000_000L
    private fun at(minutes: Long, seconds: Long = 0) = t0 + minutes * 60_000 + seconds * 1_000

    private val general = TariffParams(
        tariffId = 1, version = 1, name = "General", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(900), unitMinutes = 30, fractionMinutes = 30,
        graceMinutes = 0, graceMode = GraceMode.ALWAYS_DEDUCTED,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )
    private val truck = general.copy(tariffId = 2, name = "Camión", unitPrice = Money(1500))

    private fun total(p: TariffParams, minutes: Long, seconds: Long = 0) =
        TariffCalculator.calculate(p, t0, at(minutes, seconds)).total

    @Test
    fun generalByStartedBlockOfCompleteMinutes() {
        assertEquals(Money(0), total(general, 0))
        assertEquals(Money(0), total(general, 0, 59))
        assertEquals(Money(900), total(general, 1))
        assertEquals(Money(900), total(general, 30))
        assertEquals(Money(900), total(general, 30, 1))
        assertEquals(Money(900), total(general, 30, 59))
        assertEquals(Money(1800), total(general, 31))
        assertEquals(Money(1800), total(general, 60))
        assertEquals(Money(2700), total(general, 61))
    }

    @Test
    fun graceIsDeductedBeforeCountingBlocks() {
        val p = general.copy(graceMinutes = 10)
        assertEquals(Money(0), total(p, 9))
        assertEquals(Money(0), total(p, 10))
        assertEquals(Money(0), total(p, 10, 59))
        assertEquals(Money(900), total(p, 11))
        assertEquals(Money(900), total(p, 40))
        assertEquals(Money(1800), total(p, 41))
    }

    @Test
    fun truckUsesItsOwnBlockPrice() {
        assertEquals(Money(1500), total(truck, 1))
        assertEquals(Money(3000), total(truck, 60))
        assertEquals(Money(4500), total(truck, 61))
    }

    @Test
    fun noDailyCap() {
        val r = TariffCalculator.calculate(general, t0, at(25 * 60))
        assertFalse(r.capApplied)
        assertEquals(Money(45_000), r.total)
        assertEquals(Money(45_900), total(general, 25 * 60 + 1))
    }
}
