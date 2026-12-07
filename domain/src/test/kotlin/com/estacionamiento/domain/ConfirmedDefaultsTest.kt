package com.estacionamiento.domain

import com.estacionamiento.core.Money
import com.estacionamiento.domain.cliente.Cliente
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.tariff.ConfirmedDefaults
import com.estacionamiento.domain.tariff.ExistingTariff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Carga inicial: crea solo lo que falta y nunca toca lo que ya existe. */
class ConfirmedDefaultsTest {
    private val truckType = 4L

    @Test
    fun confirmedValuesAreValidTariffs() {
        assertNull(ConfirmedDefaults.GENERAL.validationError())
        assertNull(ConfirmedDefaults.TRUCK.copy(vehicleTypeId = truckType).validationError())
        assertNull(ConfirmedDefaults.DAILY.validationError())
        assertEquals(Money(Cliente.PRECIO_GENERAL), ConfirmedDefaults.GENERAL.unitPrice)
        assertEquals(Cliente.BLOQUE_MINUTOS, ConfirmedDefaults.GENERAL.unitMinutes)
        assertEquals(0, ConfirmedDefaults.GENERAL.graceMinutes)
        assertNull(ConfirmedDefaults.GENERAL.maxAmount)
        assertEquals(Money(Cliente.PRECIO_CAMION), ConfirmedDefaults.TRUCK.unitPrice)
        assertEquals(Money(Cliente.PRECIO_DIARIO), ConfirmedDefaults.DAILY.unitPrice)
        assertEquals(1440, ConfirmedDefaults.DAILY.unitMinutes)
    }

    @Test
    fun emptyPhoneGetsEverything() {
        val plan = ConfirmedDefaults.plan(emptyList(), emptyList(), truckType, ConfirmedDefaults.ALL)
        assertEquals(listOf("General", "Camión", "Ticket diario"), plan.tariffs.map { it.name })
        assertEquals(truckType, plan.tariffs[1].vehicleTypeId)
        assertEquals(Cliente.MEDIOS_PAGO, plan.methods)
        assertTrue(plan.methods.any { it.second == PaymentMethodKind.CASH })
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun existingModesNamesAndMethodsAreLeftAlone() {
        val existing = listOf(
            // Editada por el administrador: otro precio y otro nombre, misma modalidad.
            ExistingTariff("Tarifa normal", TariffQuickMode.GENERAL, null, true),
            // Desactivada pero con la modalidad: tampoco se duplica.
            ExistingTariff("Diario viejo", TariffQuickMode.DAILY, null, false),
            // Tarifa a mano para camiones, sin modalidad.
            ExistingTariff("Camiones", null, truckType, true),
        )
        // Los mismos medios, escritos en mayúsculas y con espacios: no se duplican.
        val plan = ConfirmedDefaults.plan(existing, Cliente.MEDIOS_PAGO.map { " ${it.first.uppercase()} " }, truckType, ConfirmedDefaults.ALL)
        assertTrue(plan.tariffs.isEmpty())
        assertTrue(plan.methods.isEmpty())
        assertEquals(3 + Cliente.MEDIOS_PAGO.size, plan.skipped.size)
    }

    @Test
    fun sameNameWithoutModeIsNotDuplicated() {
        val plan = ConfirmedDefaults.plan(listOf(ExistingTariff(" general ", null, null, true)), emptyList(), truckType, ConfirmedDefaults.ALL)
        assertEquals(listOf("Camión", "Ticket diario"), plan.tariffs.map { it.name })
    }

    @Test
    fun truckIsSkippedWithoutTheVehicleType() {
        val plan = ConfirmedDefaults.plan(emptyList(), emptyList(), null, ConfirmedDefaults.ALL)
        assertEquals(listOf("General", "Ticket diario"), plan.tariffs.map { it.name })
        assertTrue(plan.skipped.single().contains("Camión"))
    }

    @Test
    fun onlyTheModesThisClientUsesAreCreated() {
        val plan = ConfirmedDefaults.plan(emptyList(), emptyList(), truckType)
        val expected = listOfNotNull("General", "Camión".takeIf { Cliente.USA_CAMION }, "Ticket diario".takeIf { Cliente.USA_DIARIO })
        assertEquals(expected, plan.tariffs.map { it.name })
        assertEquals(Cliente.TRAMOS.size, ConfirmedDefaults.GENERAL.tiers.size)
        assertTrue(ConfirmedDefaults.TRUCK.tiers.isEmpty())
        assertTrue(ConfirmedDefaults.DAILY.tiers.isEmpty())
    }
}
