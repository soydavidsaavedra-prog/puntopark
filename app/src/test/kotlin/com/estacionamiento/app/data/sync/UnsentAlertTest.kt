package com.estacionamiento.app.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnsentAlertTest {
    private val hour = 60 * 60_000L
    private fun a(reach: AuthorReach, oldestAt: Long = 0, name: String? = "Ana PRUEBA", id: String? = "a0000000-0000-4000-8000-0000000000a2") =
        AuthorUnsent(id, name, reach, 3, oldestAt)

    @Test
    fun eachLineSaysHowTheOperationsWillLeave() {
        val t: (Long) -> String = { "23/10 10:00" }
        assertEquals("Ana PRUEBA: 3 por enviar desde 23/10 10:00.", UnsentAlert.describe(a(AuthorReach.ENABLED), t))
        assertTrue(UnsentAlert.describe(a(AuthorReach.SEND_ONLY), t).endsWith("su sesión se conserva solo para enviarlas."))
        assertTrue(UnsentAlert.describe(a(AuthorReach.NO_SESSION), t).contains("saldrán cuando vuelva a entrar aquí"))
        assertTrue(UnsentAlert.describe(a(AuthorReach.NO_SESSION, name = null), t).startsWith("Cuenta …00a2:"))
        assertTrue(UnsentAlert.describe(a(AuthorReach.ANY_SESSION, id = null, name = null), t).startsWith("Sin autor"))
    }

    @Test
    fun warnsOnlyAfterTwelveHours() {
        val now = 100 * hour
        assertFalse(UnsentAlert.isStale(emptyList(), now))
        assertFalse(UnsentAlert.isStale(listOf(a(AuthorReach.ENABLED, now - 12 * hour)), now))
        assertTrue(UnsentAlert.isStale(listOf(a(AuthorReach.ENABLED, now - 1 * hour), a(AuthorReach.NO_SESSION, now - 13 * hour)), now))
    }
}
