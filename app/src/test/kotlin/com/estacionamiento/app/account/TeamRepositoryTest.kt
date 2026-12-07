package com.estacionamiento.app.account

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Equipo: validaciones locales, mensajes del servidor y protección de la cuenta del dueño. */
class TeamRepositoryTest {
    private val owner = "b0000000-0000-4000-8000-000000000001"
    private val worker = "c0000000-0000-4000-8000-000000000002"

    private class FakeGateway : TeamGateway {
        val inserted = mutableListOf<TeamMember>()
        val updated = mutableListOf<TeamMember>()
        var failWith: Exception? = null
        override suspend fun listProfilesJson() =
            """[{"id":"b0000000-0000-4000-8000-000000000001","display_name":"Dueño prueba","role":"OWNER","active":true},""" +
                """{"id":"c0000000-0000-4000-8000-000000000002","display_name":"Ana prueba","role":"EMPLOYEE","active":false},""" +
                """{"id":"x","display_name":"Rol raro","role":"ADMIN","active":true}]"""
        override suspend fun insertProfile(member: TeamMember) { failWith?.let { throw it }; inserted += member }
        override suspend fun updateProfile(member: TeamMember) { failWith?.let { throw it }; updated += member }
    }

    @Test
    fun theTeamListIgnoresUnknownRolesAndShowsActiveFirst() = runTest {
        val list = (TeamRepository(FakeGateway()).list() as TeamRepository.Result.Ok).value
        assertEquals(listOf(owner, worker), list.map { it.userId })
        assertEquals(MemberRole.OWNER, list.first().role)
    }

    @Test
    fun addingValidatesTheCodeTheNameAndNeverTouchesTheOwnAccount() = runTest {
        val gw = FakeGateway()
        val repo = TeamRepository(gw)
        assertTrue(repo.add(owner, "no-es-un-uuid", "Ana", MemberRole.EMPLOYEE) is TeamRepository.Result.Failed)
        assertTrue(repo.add(owner, worker, "  ", MemberRole.EMPLOYEE) is TeamRepository.Result.Failed)
        assertTrue(repo.add(owner, owner.uppercase(), "Yo", MemberRole.EMPLOYEE) is TeamRepository.Result.Failed)
        assertTrue(repo.update(owner, TeamMember(owner, "Yo", MemberRole.EMPLOYEE, false)) is TeamRepository.Result.Failed)
        assertTrue(gw.inserted.isEmpty() && gw.updated.isEmpty())

        val ok = repo.add(owner, " ${worker.uppercase()} ", " Ana prueba ", MemberRole.SUPERVISOR)
        assertEquals(TeamMember(worker, "Ana prueba", MemberRole.SUPERVISOR, true), (ok as TeamRepository.Result.Ok).value)
        assertEquals(1, gw.inserted.size)
    }

    @Test
    fun serverRefusalsAreExplainedInPlainWords() = runTest {
        val gw = FakeGateway().apply { failWith = TeamException(TeamRules.explain(409, "insert or update on table \"profile\" violates foreign key constraint")) }
        val r = TeamRepository(gw).add(owner, worker, "Ana", MemberRole.EMPLOYEE)
        assertTrue((r as TeamRepository.Result.Failed).message.contains("Authentication"))
        assertTrue(TeamRules.explain(400, "Debe quedar al menos un dueño activo").contains("dueño activo"))
        assertTrue(TeamRules.explain(403, "new row violates row-level security policy").contains("Solo el dueño"))
        assertNull(TeamRules.userIdProblem(worker))
    }
}
