package com.estacionamiento.app.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountModelTest {

    @Test
    fun configAcceptsOnlyHttpsAndPublishableKey() {
        val ok = AccountConfig.from(" https://abc.supabase.co/ ", " sb_publishable_xyz ")
        assertEquals(AccountConfig("https://abc.supabase.co", "sb_publishable_xyz"), ok)

        assertNull("sin configurar", AccountConfig.from("", ""))
        assertNull("sin clave", AccountConfig.from("https://abc.supabase.co", null))
        assertNull("http sin cifrar", AccountConfig.from("http://abc.supabase.co", "sb_publishable_xyz"))
        assertNull("clave secreta", AccountConfig.from("https://abc.supabase.co", "sb_secret_xyz"))
        assertNull("JWT antigua (anon o service_role)", AccountConfig.from("https://abc.supabase.co", "eyJhbGciOiJIUzI1NiJ9.e30.x"))
        assertNull("prefijo sin contenido", AccountConfig.from("https://abc.supabase.co", "sb_publishable_"))
    }

    @Test
    fun activeOwnerProfileIsOwner() {
        val r = parseOwnProfile("""[{"display_name":"Dueño Prueba","role":"OWNER","active":true}]""")
        assertEquals(RoleCheck.Owner("Dueño Prueba"), r)
    }

    @Test
    fun otherRolesInactiveOrMissingAreNotOwner() {
        assertEquals(
            RoleCheck.OtherRole("Ana", MemberRole.SUPERVISOR),
            parseOwnProfile("""[{"display_name":"Ana","role":"SUPERVISOR","active":true}]"""),
        )
        assertEquals(
            RoleCheck.Inactive("Dueño"),
            parseOwnProfile("""[{"display_name":"Dueño","role":"OWNER","active":false}]"""),
        )
        assertEquals(RoleCheck.NoProfile, parseOwnProfile("[]"))
        assertTrue(parseOwnProfile("""[{"display_name":"X","role":"ADMIN","active":true}]""") is RoleCheck.Unavailable)
        assertTrue(parseOwnProfile("""[{"display_name":"X","role":"owner","active":true}]""") is RoleCheck.Unavailable)
        assertTrue(parseOwnProfile("""[{"display_name":"X","role":"OWNER"}]""") is RoleCheck.Inactive)
        assertTrue(parseOwnProfile("no es json") is RoleCheck.Unavailable)
        assertTrue(parseOwnProfile("""{"display_name":"X"}""") is RoleCheck.Unavailable)
    }

    @Test
    fun validatesEmail() {
        assertEquals("david@ejemplo.cl", AccountRules.normalizeEmail("  David@Ejemplo.CL "))
        assertNull(AccountRules.emailProblem("david@ejemplo.cl"))
        assertNotNull(AccountRules.emailProblem("david@"))
        assertNotNull(AccountRules.emailProblem(""))
    }
}
