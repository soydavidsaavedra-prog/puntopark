package com.estacionamiento.app.account

import io.github.jan.supabase.auth.exception.AuthRestException
import io.github.jan.supabase.exceptions.HttpRequestException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountRepositoryTest {

    private val owner = AccountUser("d0000000-0000-4000-8000-000000000001", "dueno@ejemplo.cl")

    private class FakeGateway(var profileJson: String = "[]") : AccountGateway {
        var session: AccountUser? = null
        var failWith: Exception? = null
        val calls = mutableListOf<String>()

        private fun maybeFail() { failWith?.let { throw it } }

        override suspend fun restoreSession(): AccountUser? { maybeFail(); return session }
        override suspend fun signIn(email: String, password: String): AccountUser {
            calls += "signin:$email"; maybeFail()
            return AccountUser("d0000000-0000-4000-8000-000000000001", email).also { session = it }
        }
        override suspend fun signOut() { calls += "signout"; session = null }
        override suspend fun fetchOwnProfileJson(userId: String): String {
            calls += "profile:$userId"; maybeFail(); return profileJson
        }
    }

    @Test
    fun signInNormalizesEmailAndReadsOwnerRoleFromServer() = runTest {
        val gw = FakeGateway("""[{"display_name":"Dueño Prueba","role":"OWNER","active":true}]""")
        val repo = AccountRepository(gw)

        val signedIn = repo.signIn(" Dueno@Ejemplo.cl ", "una-clave-larga")
        assertEquals(AccountResult.Ok(owner), signedIn)
        assertEquals(RoleCheck.Owner("Dueño Prueba"), repo.checkRole(owner))
        assertEquals(listOf("signin:dueno@ejemplo.cl", "profile:${owner.id}"), gw.calls)
    }

    @Test
    fun signedInAccountWithoutOwnerProfileIsNotOwner() = runTest {
        val supervisor = """[{"display_name":"Ana","role":"SUPERVISOR","active":true}]"""
        val inactiveOwner = """[{"display_name":"Dueño","role":"OWNER","active":false}]"""
        assertEquals(RoleCheck.OtherRole("Ana", MemberRole.SUPERVISOR), AccountRepository(FakeGateway(supervisor)).checkRole(owner))
        assertEquals(RoleCheck.Inactive("Dueño"), AccountRepository(FakeGateway(inactiveOwner)).checkRole(owner))
        assertEquals(RoleCheck.NoProfile, AccountRepository(FakeGateway("[]")).checkRole(owner))
    }

    @Test
    fun failedSignInLeavesNoSessionAndErrorsNeverEscape() = runTest {
        val gw = FakeGateway()
        val repo = AccountRepository(gw)

        gw.failWith = AccountException(AccountError.INVALID_CREDENTIALS)
        assertEquals(AccountResult.Failed(AccountError.INVALID_CREDENTIALS), repo.signIn("a@b.cl", "mala"))
        assertEquals(null, gw.session)

        gw.failWith = IllegalStateException("inesperado")
        assertEquals(AccountResult.Failed(AccountError.UNKNOWN), repo.signIn("a@b.cl", "x"))

        gw.failWith = AccountException(AccountError.NETWORK)
        val role = repo.checkRole(owner)
        assertTrue(role is RoleCheck.Unavailable)
        assertEquals(AccountError.NETWORK.message, (role as RoleCheck.Unavailable).message)
    }

    @Test
    fun signOutClearsSession() = runTest {
        val gw = FakeGateway().apply { session = owner }
        val repo = AccountRepository(gw)
        assertEquals(AccountResult.Ok(owner), repo.restoreSession())
        assertEquals(AccountResult.Ok(Unit), repo.signOut())
        assertEquals(AccountResult.Ok(null), repo.restoreSession())
    }

    @Test
    fun mapsSupabaseKtErrors() {
        assertEquals(AccountError.INVALID_CREDENTIALS, toAccountError(AuthRestException("invalid_credentials", "Invalid login credentials", 400)))
        assertEquals(AccountError.RATE_LIMITED, toAccountError(AuthRestException("over_request_rate_limit", "Request rate limit reached", 429)))
        assertEquals(AccountError.RATE_LIMITED, toAccountError(AuthRestException("codigo_nuevo", "Too many", 429)))
        assertEquals(AccountError.NOT_SIGNED_IN, toAccountError(AuthRestException("session_not_found", "Session not found", 403)))
        assertEquals(AccountError.UNKNOWN, toAccountError(AuthRestException("codigo_nuevo", "?", 500)))
        assertEquals(AccountError.NETWORK, toAccountError(HttpRequestException("timeout", io.ktor.client.request.HttpRequestBuilder())))
        assertEquals(AccountError.NETWORK, toAccountError(java.net.UnknownHostException("sin red")))
        assertEquals(AccountError.UNKNOWN, toAccountError(IllegalArgumentException()))
    }
}
