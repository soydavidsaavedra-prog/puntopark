package com.estacionamiento.app.feature.setup

import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.StaffRole
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cuándo se abre sola la configuración inicial. */
class SetupGateTest {
    private val pending = ParkingSettings.from(emptyMap())
    private val done = ParkingSettings.from(mapOf(ParkingSettings.KEY_SETUP_VERSION to "1"))
    private fun member(role: StaffRole) = Operator.Member("a0000000-0000-4000-8000-0000000000a1", "PRUEBA", role)

    @Test
    fun opensOnFirstUseForEveryRoleThatConfiguresThePrinter() {
        assertTrue(pending.setupPending)
        for (role in StaffRole.entries) assertTrue(role.name, SetupGate.shouldOpen(member(role), pending))
    }

    @Test
    fun doesNotOpenOnceFinished() {
        assertFalse(done.setupPending)
        for (role in StaffRole.entries) assertFalse(role.name, SetupGate.shouldOpen(member(role), done))
    }

    @Test
    fun legacyFlagDoesNotCountAsFinished() {
        // «setup_completed» es una clave antigua que nunca marcó esta guía.
        val legacy = ParkingSettings.from(mapOf(ParkingSettings.KEY_SETUP_COMPLETED to "true"))
        assertTrue(legacy.setupPending)
    }

    @Test
    fun unreadableVersionCountsAsPending() {
        assertTrue(ParkingSettings.from(mapOf(ParkingSettings.KEY_SETUP_VERSION to "x")).setupPending)
    }

    @Test
    fun withoutAccountOrSessionItDoesNotOpen() {
        assertFalse(SetupGate.shouldOpen(null, pending))
        assertFalse(SetupGate.shouldOpen(Operator.Unlinked, pending))
        assertFalse(SetupGate.shouldOpen(Operator.Anonymous, pending))
    }

    @Test
    fun currencyConflictScreenTakesPrecedence() {
        assertFalse(SetupGate.shouldOpen(member(StaffRole.OWNER), pending.copy(legacyCurrencyConflict = true)))
    }
}
