package com.estacionamiento.domain

import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.pricing.EntryMode
import com.estacionamiento.domain.pricing.EntryModeRules
import com.estacionamiento.domain.pricing.EntrySelection
import com.estacionamiento.domain.pricing.ExclusiveOption
import com.estacionamiento.domain.pricing.TariffCandidate
import com.estacionamiento.domain.pricing.Validity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Atajos de tarifa del ingreso: normal por defecto, camión y cliente exclusivo, sin adivinar. */
class EntryModesTest {
    private val now = 1_000_000L
    private val always = Validity(0, null)
    private val truckType = 4L
    private val normal = TariffCandidate(1, "Normal", null, always, true)
    private val truck = TariffCandidate(2, "Camión", truckType, always, true)
    private val daily = TariffCandidate(3, "Diaria convenio", null, always, true)

    private fun exclusive(id: Long, tariff: Long? = daily.id, kind: AgreementKind = AgreementKind.AGREED_TARIFF, active: Boolean = true, validity: Validity = always) =
        ExclusiveOption(id, "Convenio $id", kind, active, validity, null, tariff)

    @Test
    fun normalIsTheSingleGeneralTariff() {
        assertEquals(EntrySelection.Ready(EntryMode.NORMAL, null, 1), EntryModeRules.resolve(EntryMode.NORMAL, listOf(normal, truck), truckType, emptyList(), now))
        // La tarifa diaria de un convenio no compite con la normal.
        assertEquals(EntrySelection.Ready(EntryMode.NORMAL, null, 1), EntryModeRules.resolve(EntryMode.NORMAL, listOf(normal, truck, daily), truckType, listOf(exclusive(10)), now))
        // Dos tarifas generales sin convenio: hay que elegir a mano, no se adivina.
        assertEquals(EntrySelection.Ready(EntryMode.NORMAL, null, null), EntryModeRules.resolve(EntryMode.NORMAL, listOf(normal, truck, daily), truckType, emptyList(), now))
        assertTrue(EntryModeRules.resolve(EntryMode.NORMAL, listOf(truck), truckType, emptyList(), now) is EntrySelection.Unavailable)
    }

    @Test
    fun truckUsesTheTruckTariffOrRefuses() {
        assertEquals(EntrySelection.Ready(EntryMode.TRUCK, truckType, 2), EntryModeRules.resolve(EntryMode.TRUCK, listOf(normal, truck), truckType, emptyList(), now))
        // Sin tarifa de camión no se cae a la normal.
        assertTrue(EntryModeRules.resolve(EntryMode.TRUCK, listOf(normal), truckType, emptyList(), now) is EntrySelection.Unavailable)
        assertTrue(EntryModeRules.resolve(EntryMode.TRUCK, listOf(normal, truck), null, emptyList(), now) is EntrySelection.Unavailable)
        val expired = truck.copy(validity = Validity(0, now - 1))
        assertTrue(EntryModeRules.resolve(EntryMode.TRUCK, listOf(normal, expired), truckType, emptyList(), now) is EntrySelection.Unavailable)
    }

    @Test
    fun exclusiveUsesTheOnlyAgreementOrAsksWhenThereAreSeveral() {
        val tariffs = listOf(normal, daily)
        assertEquals(
            EntrySelection.Ready(EntryMode.EXCLUSIVE, null, 3, agreementId = 10),
            EntryModeRules.resolve(EntryMode.EXCLUSIVE, tariffs, truckType, listOf(exclusive(10)), now),
        )
        val two = listOf(exclusive(10), exclusive(11))
        val ask = EntryModeRules.resolve(EntryMode.EXCLUSIVE, tariffs, truckType, two, now)
        assertTrue(ask is EntrySelection.NeedsChoice)
        assertEquals(listOf(10L, 11L), (ask as EntrySelection.NeedsChoice).options.map { it.agreementId })
        assertEquals(
            EntrySelection.Ready(EntryMode.EXCLUSIVE, null, 3, agreementId = 11),
            EntryModeRules.resolve(EntryMode.EXCLUSIVE, tariffs, truckType, two, now, chosenAgreementId = 11),
        )
    }

    @Test
    fun exclusiveIgnoresUnusableAgreementsAndRefusesWhenNoneRemain() {
        val unusable = listOf(
            exclusive(20, kind = AgreementKind.PERCENT_DISCOUNT),
            exclusive(21, active = false),
            exclusive(22, validity = Validity(now + 1, null)),
            exclusive(23, tariff = 99),
            exclusive(24, tariff = null),
        )
        assertTrue(EntryModeRules.resolve(EntryMode.EXCLUSIVE, listOf(normal, daily), truckType, unusable, now) is EntrySelection.Unavailable)
        assertTrue(EntryModeRules.resolve(EntryMode.EXCLUSIVE, listOf(normal, daily), truckType, emptyList(), now) is EntrySelection.Unavailable)
    }

    @Test
    fun onlyTheLastSelectionCounts() {
        val tariffs = listOf(normal, truck, daily)
        val agreements = listOf(exclusive(10))
        // La resolución no arrastra nada de la modalidad anterior: camión → exclusivo → normal.
        val sequence = listOf(EntryMode.TRUCK, EntryMode.EXCLUSIVE, EntryMode.NORMAL).map {
            EntryModeRules.resolve(it, tariffs, truckType, agreements, now)
        }
        assertEquals(EntrySelection.Ready(EntryMode.NORMAL, null, 1), sequence.last())
        assertEquals(EntrySelection.Ready(EntryMode.EXCLUSIVE, null, 3, agreementId = 10), sequence[1])
    }
}
