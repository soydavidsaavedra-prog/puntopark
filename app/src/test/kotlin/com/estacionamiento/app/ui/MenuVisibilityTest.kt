package com.estacionamiento.app.ui

import com.estacionamiento.app.feature.menu.MENU_SECTIONS
import com.estacionamiento.app.feature.menu.visibleMenu
import com.estacionamiento.app.ui.navigation.Destination
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.StaffRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** El menú muestra solo lo que el rol permite y sigue llevando a todas las pantallas. */
@RunWith(RobolectricTestRunner::class)
class MenuVisibilityTest {
    private fun member(role: StaffRole) = Operator.Member("a0000000-0000-4000-8000-0000000000a1", "PRUEBA", role)
    private fun shown(op: Operator?) = visibleMenu(op).flatMap { it.second }.map { it.destination }.toSet()

    @Test
    fun noScreenWasRemoved() {
        val inMenu = MENU_SECTIONS.flatMap { it.second }.map { it.destination }.toSet()
        val reachable = Destination.entries.toSet() - setOf(Destination.DASHBOARD, Destination.MENU)
        assertEquals(reachable, inMenu)
    }

    @Test
    fun ownerSeesEverything() {
        assertEquals(MENU_SECTIONS.flatMap { it.second }.map { it.destination }.toSet(), shown(member(StaffRole.OWNER)))
    }

    @Test
    fun employeeSeesOnlyOperation() {
        val e = shown(member(StaffRole.EMPLOYEE))
        assertTrue(e.containsAll(setOf(Destination.ENTRY, Destination.CHECKOUT, Destination.ACTIVE, Destination.SHIFT, Destination.PRINTER, Destination.ACCOUNT)))
        for (d in listOf(Destination.TARIFFS, Destination.PAYMENT_METHODS, Destination.TEAM, Destination.HISTORY, Destination.AUDIT, Destination.BACKUP, Destination.SETTINGS)) {
            assertFalse("$d no debe verse", d in e)
        }
        assertFalse(visibleMenu(member(StaffRole.EMPLOYEE)).any { it.first == "Consulta" && it.second.isEmpty() })
    }

    @Test
    fun withoutAnAccountOnlyOpenScreensShow() {
        assertEquals(setOf(Destination.ACTIVE, Destination.ACCOUNT), shown(Operator.Anonymous))
        assertEquals(setOf(Destination.ACTIVE, Destination.ACCOUNT), shown(null))
    }
}
