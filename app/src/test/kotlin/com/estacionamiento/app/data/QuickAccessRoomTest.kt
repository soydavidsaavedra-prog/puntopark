package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.account.AccountError
import com.estacionamiento.app.account.AccountException
import com.estacionamiento.app.account.MemberRole
import com.estacionamiento.app.account.RoleCheck
import com.estacionamiento.app.account.TeamGateway
import com.estacionamiento.app.account.TeamMember
import com.estacionamiento.app.account.TeamRepository
import com.estacionamiento.app.account.quick.AccessResult
import com.estacionamiento.app.account.quick.DetachedLogin
import com.estacionamiento.app.account.quick.Forgotten
import com.estacionamiento.app.account.quick.QuickAccess
import com.estacionamiento.app.account.quick.SessionHost
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.OperatorRepository
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.repository.operatingError
import com.estacionamiento.app.data.repository.permissionError
import com.estacionamiento.app.data.repository.unlockMethod
import com.estacionamiento.app.data.sync.RoomOutboxStore
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.app.data.sync.SyncSettings
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.quickaccess.CriticalActions
import com.estacionamiento.domain.quickaccess.DeviceCipher
import com.estacionamiento.domain.quickaccess.ProfileVault
import com.estacionamiento.domain.quickaccess.UnlockMethod
import com.estacionamiento.domain.quickaccess.VaultStorage
import com.estacionamiento.domain.sync.SyncEngine
import com.estacionamiento.domain.sync.SyncTransport
import com.estacionamiento.domain.tariff.TariffParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * Acceso rápido por perfil (PIN), Equipo y turnos sobre Room real, con un servidor de
 * PRUEBA en memoria: cuentas individuales, perfiles y RLS simulados. Sin red ni datos reales.
 */
@RunWith(RobolectricTestRunner::class)
class QuickAccessRoomTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "quick-access-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox
    private lateinit var stays: StayRepository
    private lateinit var shifts: ShiftRepository
    private lateinit var operators: OperatorRepository
    private lateinit var qa: QuickAccess
    private lateinit var team: TeamRepository
    private lateinit var vault: ProfileVault
    /** Lo que QuickAccess lanza en segundo plano (revocar sesiones); las pruebas lo avanzan a mano. */
    private val parkedWork = StandardTestDispatcher()
    private val server = FakeServer()
    private var tariffId = 0L
    private var cashId = 0L

    private val owner = "e0000000-0000-4000-8000-0000000000a1"
    private val ana = "a0000000-0000-4000-8000-0000000000a2"
    private val bea = "b0000000-0000-4000-8000-0000000000b3"

    // ───────────── Servidor de PRUEBA ─────────────

    private class Account(val id: String, val password: String)

    /** Supabase Auth + `public.profile` simulados. Solo el dueño activo escribe perfiles (como RLS). */
    private inner class FakeServer : SessionHost, TeamGateway {
        val accounts = mutableMapOf<String, Account>()
        val profiles = mutableMapOf<String, TeamMember>()
        var online = true
        var active: String? = null
        val revoked = mutableListOf<String>()
        private var issued = 0

        fun check(id: String): RoleCheck {
            if (!online) return RoleCheck.Unavailable(AccountError.NETWORK.message)
            val p = profiles[id] ?: return RoleCheck.NoProfile
            return when {
                !p.active -> RoleCheck.Inactive(p.displayName)
                p.role == MemberRole.OWNER -> RoleCheck.Owner(p.displayName)
                else -> RoleCheck.OtherRole(p.displayName, p.role)
            }
        }

        override suspend fun signInDetached(email: String, password: String): DetachedLogin {
            if (!online) throw AccountException(AccountError.NETWORK)
            val a = accounts[email]?.takeIf { it.password == password } ?: throw AccountException(AccountError.INVALID_CREDENTIALS)
            val json = """{"access_token":"PRUEBA-${a.id}-${++issued}"}"""
            return object : DetachedLogin {
                override val userId = a.id
                override suspend fun sessionJson() = json
                override suspend fun ownProfile() = check(a.id)
                override suspend fun close() = Unit
            }
        }

        override suspend fun activate(userId: String, sessionJson: String) {
            assertTrue("La sesión activada debe ser de la misma persona", sessionJson.contains(userId))
            active = userId
        }

        override suspend fun deactivate() { active = null }
        override suspend fun activeProfile(userId: String) = check(userId)
        override suspend fun revoke(sessionJson: String) { revoked += sessionJson }

        private fun requireOwner() {
            val p = active?.let { profiles[it] }
            if (p == null || !p.active || p.role != MemberRole.OWNER) throw com.estacionamiento.app.account.TeamException("row-level security")
        }

        override suspend fun listProfilesJson(): String {
            requireOwner()
            return profiles.values.joinToString(",", "[", "]") {
                """{"id":"${it.userId}","display_name":"${it.displayName}","role":"${it.role.name}","active":${it.active}}"""
            }
        }

        override suspend fun insertProfile(member: TeamMember) { requireOwner(); profiles[member.userId] = member }
        override suspend fun updateProfile(member: TeamMember) { requireOwner(); profiles[member.userId] = member }
    }

    /** Envía con la sesión de [id] y el servidor acepta todo. */
    private class AsUser(val id: String) : SyncTransport {
        val sent = mutableListOf<String>()
        override suspend fun hasSession() = true
        override suspend fun sessionUserId() = id
        override suspend fun registerDevice(deviceId: String) = Unit
        override suspend fun ingest(deviceId: String, batchJson: String): String {
            val ids = Regex("\"operationId\":\"([^\"]+)\"").findAll(batchJson).map { it.groupValues[1] }.toList()
            sent += ids
            return ids.joinToString(",", "[", "]") { """{"operationId":"$it","status":"ACCEPTED","note":null}""" }
        }
    }

    private class MemoryStorage : VaultStorage {
        var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
    }

    private class GcmCipher : DeviceCipher {
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            return iv + Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }.doFinal(plain)
        }
        override fun decrypt(blob: ByteArray): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12)) }
                .doFinal(blob, 12, blob.size - 12)
    }

    private val hourly = TariffParams(
        tariffId = 0, version = 0, name = "Prueba hora", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(1000), unitMinutes = 60, fractionMinutes = 60,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        outbox = SyncOutbox(db, clock)
        stays = StayRepository(db, clock, outbox)
        shifts = ShiftRepository(db, clock, outbox)
        operators = OperatorRepository(db, clock)
        team = TeamRepository(server)
        vault = ProfileVault(MemoryStorage(), GcmCipher(), { now }, iterations = 1_000)
        // Lo que QuickAccess lanza en segundo plano queda en espera: las pruebas lo llaman a mano.
        val parked = CoroutineScope(Job() + parkedWork)
        qa = QuickAccess(
            vault, server, operators, parked, work = Dispatchers.IO,
            unsentFor = { RoomOutboxStore(db, outbox, SyncSettings(db, clock)).unsentFor(it) },
        )

        server.accounts["dueno@prueba.cl"] = Account(owner, "clave-dueno-PRUEBA")
        server.accounts["ana@prueba.cl"] = Account(ana, "clave-ana-PRUEBA")
        server.accounts["bea@prueba.cl"] = Account(bea, "clave-bea-PRUEBA")
        server.profiles[owner] = TeamMember(owner, "Dueño PRUEBA", MemberRole.OWNER, true)

        // Configuración de PRUEBA cargada por el dueño, que entra con su contraseña.
        ownerSignsIn()
        tariffId = (TariffRepository(db, clock).save(null, hourly) as AppResult.Ok).value
        cashId = (PaymentMethodRepository(db, clock).add("Efectivo", PaymentMethodKind.CASH) as AppResult.Ok).value
        SyncSettings(db, clock).enable()
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun ownerSignsIn(pin: String? = "482613") {
        val login = (qa.signInWithPassword("dueno@prueba.cl", "clave-dueno-PRUEBA") as AccessResult.Ok).value
        assertTrue(qa.completePasswordLogin(login, pin) is AccessResult.Ok)
    }

    /** El dueño habilita a Ana (empleada) y Bea (supervisora) con PIN inicial. */
    private suspend fun enableTeam() {
        if (operators.unlockMethod() != UnlockMethod.PASSWORD || (operators.current() as? Operator.Member)?.userId != owner) {
            qa.lock("prueba"); ownerSignsIn(null)
        }
        assertTrue(qa.enableWorker(team, owner, "ana@prueba.cl", "clave-ana-PRUEBA", "Ana PRUEBA", MemberRole.EMPLOYEE, "4826") is AccessResult.Ok)
        assertTrue(qa.enableWorker(team, owner, "bea@prueba.cl", "clave-bea-PRUEBA", "Bea PRUEBA", MemberRole.SUPERVISOR, "739105") is AccessResult.Ok)
        qa.lock("prueba")
    }

    private suspend fun unlock(id: String, pin: String) = qa.unlockWithPin(id, pin)

    private suspend fun member() = operators.current() as? Operator.Member

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random()) as AppResult.Ok).value as EntryOutcome.Created).stay

    @Test
    fun ownerKeepsPasswordLoginAndCriticalActionsNeedThePassword() = runTest {
        // 1. El dueño entra con su correo y contraseña y queda verificado con contraseña.
        assertEquals(owner, member()!!.userId)
        assertEquals(StaffRole.OWNER, member()!!.role)
        assertEquals(UnlockMethod.PASSWORD, db.unlockMethod())
        assertNull(db.permissionError(Permission.MANAGE_TEAM))
        assertNull(db.permissionError(Permission.EDIT_CONFIG))

        // 7. Cerrar sesión deja el teléfono sin autor: nada privado ni operable.
        qa.lock("cierre_de_sesion")
        assertNull(qa.unlocked.value)
        assertNull(member())
        assertNotNull(db.operatingError(Permission.REGISTER_ENTRY))
        assertNotNull(db.permissionError(Permission.VIEW_REPORTS))

        // Con el PIN opera, pero las acciones administrativas críticas piden la contraseña.
        assertTrue(unlock(owner, "482613") is AccessResult.Ok)
        assertEquals(UnlockMethod.PIN, db.unlockMethod())
        assertNull(db.permissionError(Permission.VIEW_REPORTS))
        for (p in CriticalActions.NEED_PASSWORD) assertEquals(CriticalActions.MESSAGE, db.permissionError(p)?.message)
        val pending = (qa.signInWithPassword("dueno@prueba.cl", "clave-dueno-PRUEBA", expectedUserId = owner) as AccessResult.Ok).value
        assertTrue(qa.completePasswordLogin(pending, null) is AccessResult.Ok)
        assertNull(db.permissionError(Permission.MANAGE_TEAM))
        // Conservó su PIN.
        qa.lock("prueba")
        assertTrue(unlock(owner, "482613") is AccessResult.Ok)

        // Contraseña equivocada: mensaje genérico, sin pistas.
        qa.lock("prueba")
        val wrong = qa.signInWithPassword("dueno@prueba.cl", "otra") as AccessResult.Failed
        assertEquals(AccountError.INVALID_CREDENTIALS.message, wrong.message)
        assertNull(member())
    }

    @Test
    fun aPinUnlocksOnlyItsOwnProfileAndFailuresLockIt() = runTest {
        enableTeam()
        // 3. El PIN de Ana no abre el perfil de Bea, ni uno inventado el de Ana.
        assertTrue(unlock(bea, "4826") is AccessResult.Denied)
        assertNull(member())
        assertNull(server.active)
        // 2. El PIN correcto abre solo su perfil, con su propia sesión.
        val ok = unlock(ana, "4826") as AccessResult.Ok
        assertTrue("El PIN inicial del dueño debe cambiarse", ok.value)
        assertTrue(qa.pinChangeRequired.value)
        assertEquals(ana, member()!!.userId)
        assertEquals(StaffRole.EMPLOYEE, member()!!.role)
        assertEquals(ana, server.active)
        assertTrue(qa.changeOwnPin("1234") is AccessResult.Failed) // secuencia: no se acepta
        assertTrue(qa.changeOwnPin("583927") is AccessResult.Ok)
        assertFalse(qa.pinChangeRequired.value)
        qa.lock("prueba")
        assertTrue(unlock(ana, "4826") is AccessResult.Denied)

        // 5. Tres fallos bloquean; con el bloqueo ni el PIN correcto entra.
        unlock(ana, "9051")
        val third = unlock(ana, "9051") as AccessResult.Denied
        assertEquals(now + 30_000, third.lockedUntil)
        assertTrue(unlock(ana, "583927") is AccessResult.Denied)
        assertNull(member())
        now += 31_000
        assertTrue(unlock(ana, "583927") is AccessResult.Ok)
    }

    @Test
    fun withTheCashOpenTheAppResumesWithoutPin() = runTest {
        enableTeam()
        // Debe cambiar el PIN inicial: no se retoma sin PIN.
        assertFalse(qa.resume(ana, UnlockMethod.PIN))
        assertTrue(unlock(ana, "4826") is AccessResult.Ok)
        assertTrue(qa.changeOwnPin("583927") is AccessResult.Ok)
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)

        // La app se cerró: nadie desbloqueado en memoria; se retoma su sesión sin PIN.
        qa.lock("prueba")
        server.active = null
        assertTrue(qa.resume(ana, UnlockMethod.PIN))
        assertEquals(ana, qa.unlocked.value)
        assertEquals(ana, member()!!.userId)
        assertEquals(ana, server.active)
        assertEquals(UnlockMethod.PIN, db.unlockMethod())
        assertNull(db.operatingError(Permission.CHECKOUT))
        // Otro perfil no se cuela si ya hay alguien.
        assertFalse(qa.resume(bea, UnlockMethod.PIN))
    }

    @Test
    fun aDeactivatedWorkerCannotEnterAndHistoryKeepsTheirName() = runTest {
        enableTeam()
        assertTrue(unlock(ana, "4826") is AccessResult.Ok)
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)
        val stay = enter("PRB401")
        qa.lock("prueba")

        // 12. El dueño la desactiva (lógico): su perfil sigue en el servidor, inactivo.
        server.profiles[ana] = server.profiles[ana]!!.copy(active = false)
        // Sin conexión el teléfono no lo sabe aún; al verificar con el servidor se le quita el acceso.
        assertTrue(unlock(ana, "4826") is AccessResult.Ok)
        val anaSession = vault.session(ana)!!
        qa.verifyOnline(ana)
        assertNull(qa.unlocked.value)
        assertNull(member())
        assertNotNull(qa.notice.value)
        assertTrue(qa.profiles.value.none { it.userId == ana })
        // Tenía operaciones sin enviar: su sesión queda solo para enviarlas (el servidor decide si las acepta).
        assertEquals(anaSession, vault.sessions()[ana])
        parkedWork.scheduler.advanceUntilIdle()
        assertFalse(anaSession in server.revoked)
        // 4. Ni con PIN ni con contraseña vuelve a entrar.
        assertTrue(unlock(ana, "4826") is AccessResult.Failed)
        assertTrue(qa.signInWithPassword("ana@prueba.cl", "clave-ana-PRUEBA") is AccessResult.Failed)

        // 13. Su historial conserva la autoría.
        assertEquals(ana, db.stayDao().getByUuid(stay.uuid)!!.entryUserRef)
        val anaOps = db.syncOperationDao().nextPending(1000).filter { it.actorUserRef == ana }
        assertEquals(setOf("SHIFT_OPENED", "STAY_ENTRY_REGISTERED"), anaOps.map { it.type.name }.toSet())
    }

    @Test
    fun onlyTheOwnerManagesTheTeamAndNobodyEscalates() = runTest {
        enableTeam()
        // 10. Un empleado no gestiona el equipo ni la configuración.
        unlock(ana, "4826")
        assertNotNull(db.permissionError(Permission.MANAGE_TEAM))
        assertNotNull(db.permissionError(Permission.EDIT_CONFIG))
        // 8. Ni siquiera llamando directo: el servidor rechaza sus escrituras (RLS).
        assertTrue(team.add(ana, "c0000000-0000-4000-8000-0000000000c4", "Otra PRUEBA", MemberRole.EMPLOYEE) is TeamRepository.Result.Failed)
        // 6/11. Ni subir su propio rol.
        assertTrue(team.update(ana, TeamMember(ana, "Ana PRUEBA", MemberRole.OWNER, true)) is TeamRepository.Result.Failed)
        assertTrue(team.update(owner, TeamMember(ana, "Ana PRUEBA", MemberRole.OWNER, true)) is TeamRepository.Result.Failed)
        assertEquals(MemberRole.EMPLOYEE, server.profiles[ana]!!.role)
        qa.lock("prueba")

        // 11. La supervisora tampoco.
        unlock(bea, "739105")
        assertNotNull(db.permissionError(Permission.MANAGE_TEAM))
        assertTrue(team.update(bea, TeamMember(bea, "Bea PRUEBA", MemberRole.OWNER, true)) is TeamRepository.Result.Failed)
        assertEquals(MemberRole.SUPERVISOR, server.profiles[bea]!!.role)
        qa.lock("prueba")

        // 9. El dueño (con contraseña) cambia roles; nunca crea dueños desde el alta ni se toca a sí mismo.
        ownerSignsIn(null)
        assertTrue(team.update(owner, TeamMember(ana, "Ana PRUEBA", MemberRole.SUPERVISOR, true)) is TeamRepository.Result.Ok)
        assertTrue(qa.enableWorker(team, owner, "bea@prueba.cl", "clave-bea-PRUEBA", "Bea", MemberRole.OWNER, "739105") is AccessResult.Failed)
        assertTrue(qa.enableWorker(team, owner, "dueno@prueba.cl", "clave-dueno-PRUEBA", "Yo", MemberRole.EMPLOYEE, "739105") is AccessResult.Failed)
        assertTrue(team.update(owner, TeamMember(owner, "Dueño", MemberRole.OWNER, false)) is TeamRepository.Result.Failed)
        assertTrue(server.profiles[owner]!!.active)
        // El cambio de rol llega al teléfono la próxima vez que Ana entra con conexión.
        qa.lock("prueba")
        unlock(ana, "4826")
        qa.verifyOnline(ana)
        assertEquals(StaffRole.SUPERVISOR, member()!!.role)
    }

    @Test
    fun handOverBetweenWorkersKeepsEachShiftAndAuthor() = runTest {
        enableTeam()
        // 14. A abre su caja y registra.
        unlock(ana, "4826")
        val shiftA = (shifts.openShift(Money(10_000)) as AppResult.Ok).value
        val stayed = enter("PRB501")
        val paidByA = enter("PRB502")
        now += 60 * 60_000
        stays.checkout(CheckoutRequest(paidByA.id, now, Money(1000), cashId, null, Uuids.random()), false, CurrencySpec.CLP)

        // A sale sin cerrar: la caja no se cierra sola y B no puede operar ni cerrarla (20).
        qa.lock("segundo_plano")
        assertEquals(shiftA.uuid, db.shiftDao().open()!!.uuid)
        unlock(bea, "739105")
        // La supervisora puede cerrar cajas ajenas solo con su permiso explícito; un empleado no.
        qa.lock("prueba")
        server.accounts["carla@prueba.cl"] = Account("c0000000-0000-4000-8000-0000000000c5", "clave-carla-PRUEBA")
        ownerSignsIn(null)
        assertTrue(qa.enableWorker(team, owner, "carla@prueba.cl", "clave-carla-PRUEBA", "Carla PRUEBA", MemberRole.EMPLOYEE, "615283") is AccessResult.Ok)
        qa.lock("prueba")
        unlock("c0000000-0000-4000-8000-0000000000c5", "615283")
        assertNotNull(db.operatingError(Permission.REGISTER_ENTRY))
        assertTrue(shifts.closeShift(Money(11_000), null) is AppResult.Err)
        assertTrue(shifts.openShift(Money(5_000)) is AppResult.Err)
        qa.lock("prueba")

        // 21. A vuelve con su PIN: retoma la misma caja, sin duplicarla, pero no la cierra (15).
        unlock(ana, "4826")
        assertNull(db.operatingError(Permission.REGISTER_ENTRY))
        assertEquals(shiftA.uuid, db.shiftDao().open()!!.uuid)
        assertTrue(shifts.closeShift(Money(11_000), null) is AppResult.Err)
        qa.lock("fin_de_turno")

        // La supervisora B entra y cierra la caja de A.
        unlock(bea, "739105")
        val closedA = (shifts.closeShift(Money(11_000), null) as AppResult.Ok).value
        assertEquals(bea, closedA.closedByRef)
        assertEquals(ana, closedA.userRef)
        val reportA = (shifts.closeReport(closedA.id) as AppResult.Ok).value

        // 16. B abre una caja independiente y cobra el vehículo que A dejó dentro (19).
        val shiftB = (shifts.openShift(Money(5_000)) as AppResult.Ok).value
        assertFalse(shiftA.uuid == shiftB.uuid)
        assertEquals(bea, shiftB.userRef)
        now += 60 * 60_000
        stays.checkout(CheckoutRequest(stayed.id, now, Money(2000), cashId, null, Uuids.random()), false, CurrencySpec.CLP)
        val s = db.stayDao().getByUuid(stayed.uuid)!!
        assertEquals(ana, s.entryUserRef); assertEquals(shiftA.uuid, s.entryShiftRef)
        assertEquals(bea, s.exitUserRef); assertEquals(shiftB.uuid, s.exitShiftRef)
        // 18. Los cobros de B no cambian el reporte congelado de A.
        assertEquals(reportA, (shifts.closeReport(closedA.id) as AppResult.Ok).value)
        qa.lock("prueba")

        // 17. Un empleado no ve cierres ajenos.
        unlock("c0000000-0000-4000-8000-0000000000c5", "615283")
        assertTrue(shifts.closed.first().none { it.userRef == ana })
        qa.lock("prueba")
        unlock(ana, "4826")
        assertEquals(listOf(shiftA.uuid), shifts.closed.first().map { it.uuid })
        // Ninguna caja duplicada: la de A cerrada una vez y la de B abierta.
        assertEquals(shiftB.uuid, db.shiftDao().open()!!.uuid)
    }

    @Test
    fun pendingOperationsTravelOnlyWithTheirAuthorsSession() = runTest {
        enableTeam()
        unlock(ana, "4826")
        shifts.openShift(Money(10_000))
        enter("PRB601")
        qa.lock("fin_de_turno")
        // La supervisora cierra la caja de Ana y abre la suya.
        unlock(bea, "739105")
        assertTrue(shifts.closeShift(Money(10_000), null) is AppResult.Ok)
        shifts.openShift(Money(5_000))
        enter("PRB602")

        // 22/24. Cada operación conserva su autor y su caja; el cambio de perfil no las reasigna.
        val all = db.syncOperationDao().nextPending(1000).filter { it.actorUserRef in setOf(ana, bea) }
        val anaOps = all.filter { it.actorUserRef == ana }
        val beaOps = all.filter { it.actorUserRef == bea }
        assertEquals(setOf("SHIFT_OPENED", "STAY_ENTRY_REGISTERED"), anaOps.map { it.type.name }.toSet())
        assertEquals(listOf("SHIFT_CLOSED", "SHIFT_OPENED", "STAY_ENTRY_REGISTERED"), beaOps.map { it.type.name })
        assertTrue(anaOps.all { it.shiftRef != null } && beaOps.all { it.shiftRef != null })
        // El cierre lo firma Bea, pero va en la caja de Ana; lo demás de Bea, en la suya.
        val anaShift = anaOps.first().shiftRef
        assertEquals(anaShift, beaOps.first().shiftRef)
        assertTrue(beaOps.drop(1).none { it.shiftRef == anaShift })

        val store = RoomOutboxStore(db, outbox, SyncSettings(db, clock))
        // Con la sesión de Bea solo salen las de Bea; las de Ana esperan su sesión.
        val asBea = AsUser(bea)
        SyncEngine(store, asBea).runOnce()
        assertEquals(beaOps.map { it.operationId }.toSet(), asBea.sent.toSet())
        assertTrue(anaOps.all { db.syncOperationDao().getByOperationId(it.operationId)!!.state.name == "PENDING" })
        val asAna = AsUser(ana)
        SyncEngine(store, asAna).runOnce()
        assertEquals(anaOps.map { it.operationId }.toSet(), asAna.sent.toSet())
        // 23. Reintentar no reenvía nada.
        val again = AsUser(ana)
        SyncEngine(store, again).runOnce()
        assertTrue(again.sent.isEmpty())
        assertTrue(db.syncOperationDao().nextPending(1000).none { it.type == SyncOperationType.SHIFT_CLOSED && it.actorUserRef == bea })
    }

    @Test
    fun removingSomeoneWithUnsentOperationsKeepsTheirSessionUntilTheServerHasThem() = runTest {
        enableTeam()
        unlock(ana, "4826")
        shifts.openShift(Money(10_000))
        enter("PRB701")
        qa.lock("prueba")
        val anaSession = vault.session(ana)!!

        val r = qa.forget(ana) as Forgotten.KeptForSending
        assertTrue(r.pending >= 2) // su caja y la entrada
        assertNotNull(qa.notice.value)
        // Ya no aparece ni entra, pero su sesión sigue para enviar lo suyo.
        assertTrue(qa.profiles.value.none { it.userId == ana })
        assertTrue(unlock(ana, "4826") is AccessResult.Failed)
        assertEquals(anaSession, vault.sessions()[ana])
        // Mientras quede algo por enviar, no se borra.
        qa.releaseSent()
        parkedWork.scheduler.advanceUntilIdle()
        assertEquals(anaSession, vault.session(ana))
        assertFalse(anaSession in server.revoked)

        val asAna = AsUser(ana)
        SyncEngine(RoomOutboxStore(db, outbox, SyncSettings(db, clock)), asAna).runOnce()
        assertEquals(r.pending, asAna.sent.size)
        assertEquals(0, RoomOutboxStore(db, outbox, SyncSettings(db, clock)).unsentFor(ana))
        qa.releaseSent()
        parkedWork.scheduler.advanceUntilIdle()
        assertNull(vault.session(ana))
        assertTrue(anaSession in server.revoked)

        // Sin pendientes, quitar un perfil lo borra de inmediato.
        assertEquals(Forgotten.Removed, qa.forget(bea))
        assertNull(vault.session(bea))
    }

    @Test
    fun theTenthWrongPinKeepsTheSessionOfSomeoneWithUnsentOperations() = runTest {
        enableTeam()
        unlock(ana, "4826")
        shifts.openShift(Money(10_000))
        qa.lock("prueba")
        var last: AccessResult<Boolean>? = null
        repeat(10) {
            now += 24 * 60 * 60_000L // sin esperar el bloqueo progresivo
            last = unlock(ana, "9051")
        }
        assertTrue((last as AccessResult.Failed).message.contains("se seguirán enviando"))
        // El PIN ya no sirve, pero su caja abierta todavía puede llegar al servidor.
        assertTrue(unlock(ana, "4826") !is AccessResult.Ok)
        assertNotNull(vault.sessions()[ana])
        // Bea no tenía nada pendiente: al décimo fallo su sesión se borra.
        repeat(10) {
            now += 24 * 60 * 60_000L
            unlock(bea, "000000")
        }
        assertNull(vault.sessions()[bea])
    }
}
