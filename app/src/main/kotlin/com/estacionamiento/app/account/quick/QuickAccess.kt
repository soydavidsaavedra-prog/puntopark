package com.estacionamiento.app.account.quick

import com.estacionamiento.app.account.AccountError
import com.estacionamiento.app.account.AccountException
import com.estacionamiento.app.account.AccountRules
import com.estacionamiento.app.account.MemberRole
import com.estacionamiento.app.account.RoleCheck
import com.estacionamiento.app.account.TeamMember
import com.estacionamiento.app.account.TeamRepository
import com.estacionamiento.app.account.TeamRules
import com.estacionamiento.app.data.repository.OperatorRepository
import com.estacionamiento.app.data.sync.AuthorReach
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.quickaccess.PinPolicy
import com.estacionamiento.domain.quickaccess.ProfileVault
import com.estacionamiento.domain.quickaccess.UnlockMethod
import com.estacionamiento.domain.quickaccess.UnlockResult
import com.estacionamiento.domain.quickaccess.VaultProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Sesión de Supabase abierta aparte con correo y contraseña, sin tocar la sesión activa del teléfono. */
interface DetachedLogin {
    val userId: String
    suspend fun sessionJson(): String
    /** Perfil propio leído con esta misma sesión (RLS solo deja ver el propio). */
    suspend fun ownProfile(): RoleCheck
    /** Deja de renovar la sesión; la sesión sigue válida en el servidor. */
    suspend fun close()
}

/** La sesión de Supabase del teléfono, vista por [QuickAccess]. */
interface SessionHost {
    /** Lanza [AccountException] si el servidor no acepta el correo y la contraseña. */
    suspend fun signInDetached(email: String, password: String): DetachedLogin
    /** Deja activa en el teléfono la sesión propia de [userId]. */
    suspend fun activate(userId: String, sessionJson: String)
    /** Ninguna sesión activa. No borra la sesión guardada de nadie. */
    suspend fun deactivate()
    /** Perfil de la cuenta activa según el servidor. */
    suspend fun activeProfile(userId: String): RoleCheck
    /** Cierra en el servidor una sesión que ya no se usará (mejor esfuerzo). */
    suspend fun revoke(sessionJson: String)
}

/** Ingreso con correo y contraseña ya comprobado, a la espera de que la persona elija su PIN. */
data class PendingLogin(val userId: String, val displayName: String, val role: StaffRole, internal val sessionJson: String) {
    /** El dueño puede seguir entrando solo con contraseña; los demás necesitan PIN. */
    val pinRequired: Boolean get() = role != StaffRole.OWNER

    override fun toString() = "PendingLogin(userId=$userId, role=$role)"
}

/** Qué pasó al quitar un perfil de este teléfono. */
sealed interface Forgotten {
    /** Se borraron su sesión y su PIN. */
    data object Removed : Forgotten

    /**
     * Ya no entra, pero tenía [pending] operaciones sin enviar: su sesión se conserva solo para
     * enviarlas y se borra sola cuando el servidor las recibe.
     */
    data class KeptForSending(val pending: Int) : Forgotten

    /** Aviso para quien quitó el perfil, o null si no hay nada que advertir. */
    fun notice(): String? = when (this) {
        Removed -> null
        is KeptForSending -> "Tenía $pending operación(es) o solicitud(es) sin terminar: se enviarán con su sesión, que se " +
            "borrará de este teléfono cuando el servidor las reciba y se decidan. Ya no puede entrar aquí."
    }
}

sealed interface AccessResult<out T> {
    data class Ok<T>(val value: T) : AccessResult<T>
    data class Failed(val message: String) : AccessResult<Nothing>
    /** PIN incorrecto o perfil bloqueado. [lockedUntil] = hora en que se puede volver a intentar. */
    data class Denied(val message: String, val lockedUntil: Long? = null) : AccessResult<Nothing>
}

/**
 * Acceso rápido por perfil en un teléfono compartido.
 *
 * - Cada trabajador tiene su propia cuenta de Supabase Auth. Entra una vez con su correo y
 *   contraseña; su sesión queda guardada cifrada ([ProfileVault]) y desde entonces la libera
 *   con su PIN. El PIN no existe en el servidor y no reemplaza a Supabase Auth: todo lo que
 *   llega al servidor va con la sesión de esa persona y lo autoriza RLS.
 * - Un PIN solo abre su propio perfil. Hay bloqueo progresivo y, al décimo fallo, se borra
 *   el PIN (hay que volver a entrar con correo y contraseña).
 * - Nunca se borra la sesión de alguien que tiene operaciones sin enviar: sus operaciones
 *   solo pueden salir con su propia sesión. Se conserva «solo para enviar» y se borra cuando
 *   el servidor las recibió ([releaseSent]).
 * - Al bloquear (cambio de trabajador, cierre de caja, segundo plano) nadie queda como autor.
 */
class QuickAccess(
    private val vault: ProfileVault,
    private val host: SessionHost,
    private val operators: OperatorRepository,
    private val scope: CoroutineScope,
    /** Ejecuta el cambio de sesión sin que haya un envío de la cola en curso. */
    private val exclusive: suspend (suspend () -> Unit) -> Unit = { it() },
    private val work: CoroutineDispatcher = Dispatchers.Default,
    /** Operaciones de esa persona que aún no recibió el servidor (pendientes o enviándose). */
    private val unsentFor: suspend (userId: String) -> Int = { 0 },
) {
    private val _unlocked = MutableStateFlow<String?>(null)
    /** UUID de quien tiene el teléfono desbloqueado ahora; null = pantalla de selección. */
    val unlocked: StateFlow<String?> = _unlocked.asStateFlow()

    private val _profiles = MutableStateFlow<List<VaultProfile>>(emptyList())
    /** Perfiles habilitados en este teléfono (sin correos, sesiones ni PIN). */
    val profiles: StateFlow<List<VaultProfile>> = _profiles.asStateFlow()

    private val _pinChangeRequired = MutableStateFlow(false)
    /** Quien entró con el PIN inicial que le puso el dueño debe elegir uno propio antes de operar. */
    val pinChangeRequired: StateFlow<Boolean> = _pinChangeRequired.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    /** Aviso para la pantalla de selección (por ejemplo, cuenta desactivada por el dueño). */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    suspend fun refreshProfiles() {
        _profiles.value = withContext(work) { vault.profiles() }
    }

    fun clearNotice() { _notice.value = null }

    /** PIN del perfil elegido. Devuelve si debe cambiar el PIN que le puso el dueño. */
    suspend fun unlockWithPin(userId: String, pin: String): AccessResult<Boolean> {
        val keep = unsentFor(userId) > 0
        val r = withContext(work) { vault.unlock(userId, pin, keepSessionOnWipe = keep) }
        refreshProfiles()
        return when (r) {
            is UnlockResult.Ok -> {
                _pinChangeRequired.value = r.profile.mustChangePin
                activate(r.profile.userId, r.profile.displayName, r.profile.role, r.sessionJson, UnlockMethod.PIN)
                scope.launch { verifyOnline(r.profile.userId) }
                AccessResult.Ok(r.profile.mustChangePin)
            }
            is UnlockResult.Wrong -> AccessResult.Denied(
                if (r.lockedUntil != null) "PIN incorrecto. Perfil bloqueado por unos minutos." else "PIN incorrecto.",
                r.lockedUntil,
            )
            is UnlockResult.Locked -> AccessResult.Denied("Perfil bloqueado por demasiados intentos.", r.until)
            is UnlockResult.Wiped -> AccessResult.Failed(
                "Demasiados intentos fallidos. Por seguridad, este perfil debe volver a ingresar con su correo y contraseña." +
                    if (r.sessionKept) " Sus operaciones pendientes se seguirán enviando." else "",
            )
            UnlockResult.NeedsPassword -> AccessResult.Failed("Este perfil debe ingresar con su correo y contraseña.")
            UnlockResult.NotFound -> AccessResult.Failed("Este perfil ya no está habilitado en este teléfono.")
        }
    }

    /**
     * Correo y contraseña contra Supabase Auth. Sirve al dueño, a quien entra por primera vez
     * en este teléfono y a quien olvidó su PIN. [expectedUserId]: el perfil elegido en la
     * pantalla; otro correo no lo reemplaza.
     */
    suspend fun signInWithPassword(email: String, password: String, expectedUserId: String? = null): AccessResult<PendingLogin> {
        AccountRules.emailProblem(email)?.let { return AccessResult.Failed(it) }
        if (password.isEmpty()) return AccessResult.Failed("Escribe la contraseña.")
        val login = try {
            host.signInDetached(AccountRules.normalizeEmail(email), password)
        } catch (e: AccountException) {
            return AccessResult.Failed(e.error.message)
        }
        var keep = false
        try {
            if (expectedUserId != null && login.userId != expectedUserId) {
                return AccessResult.Failed("Ese correo no corresponde al perfil elegido.")
            }
            val (name, role) = when (val check = login.ownProfile()) {
                is RoleCheck.Owner -> check.displayName to StaffRole.OWNER
                is RoleCheck.OtherRole -> check.displayName to StaffRole.valueOf(check.role.name)
                is RoleCheck.Inactive -> {
                    forget(login.userId)
                    return AccessResult.Failed("Tu cuenta está desactivada. Habla con el dueño.")
                }
                RoleCheck.NoProfile -> return AccessResult.Failed("Tu cuenta todavía no está registrada en «Equipo». Pide al dueño que te registre.")
                is RoleCheck.Unavailable -> return AccessResult.Failed(check.message)
            }
            keep = true
            return AccessResult.Ok(PendingLogin(login.userId, name, role, login.sessionJson()))
        } catch (e: AccountException) {
            return AccessResult.Failed(e.error.message)
        } finally {
            val json = if (keep) null else runCatching { login.sessionJson() }.getOrNull()
            login.close()
            json?.let { scope.launch { runCatching { host.revoke(it) } } }
        }
    }

    /**
     * Termina el ingreso con contraseña: guarda la sesión cifrada con el PIN nuevo (o, solo
     * el dueño, sin PIN nuevo: conserva el que tenía o seguirá entrando con contraseña).
     */
    suspend fun completePasswordLogin(login: PendingLogin, newPin: String?): AccessResult<Unit> {
        if (newPin == null && login.pinRequired) return AccessResult.Failed("Elige un PIN de 4 a 6 números.")
        newPin?.let { p -> PinPolicy.problem(p)?.let { return AccessResult.Failed(it) } }
        withContext(work) {
            if (newPin != null || !vault.renew(login.userId, login.displayName, login.role, login.sessionJson)) {
                vault.enroll(login.userId, login.displayName, login.role, login.sessionJson, newPin, mustChangePin = false)
            }
        }
        refreshProfiles()
        _pinChangeRequired.value = false
        activate(login.userId, login.displayName, login.role, login.sessionJson, UnlockMethod.PASSWORD)
        return AccessResult.Ok(Unit)
    }

    /** Abandona un ingreso con contraseña sin terminar: esa sesión se cierra en el servidor. */
    fun discard(login: PendingLogin) {
        scope.launch { runCatching { host.revoke(login.sessionJson) } }
    }

    /** Cambia el PIN de quien está desbloqueado (identidad ya comprobada). */
    suspend fun changeOwnPin(newPin: String): AccessResult<Unit> {
        val id = _unlocked.value ?: return AccessResult.Failed("Primero identifícate.")
        PinPolicy.problem(newPin)?.let { return AccessResult.Failed(it) }
        withContext(work) { vault.setPin(id, newPin) }
        _pinChangeRequired.value = false
        refreshProfiles()
        return AccessResult.Ok(Unit)
    }

    /** Comprueba el PIN vigente de quien está desbloqueado (cuenta como intento). */
    suspend fun checkOwnPin(pin: String): AccessResult<Unit> {
        val id = _unlocked.value ?: return AccessResult.Failed("Primero identifícate.")
        val keep = unsentFor(id) > 0
        return when (val r = withContext(work) { vault.unlock(id, pin, keepSessionOnWipe = keep) }) {
            is UnlockResult.Ok -> AccessResult.Ok(Unit)
            is UnlockResult.Wiped -> { lock("pin_borrado_por_intentos"); AccessResult.Failed("Demasiados intentos fallidos: ingresa con tu correo y contraseña.") }
            is UnlockResult.Locked -> AccessResult.Denied("Perfil bloqueado por demasiados intentos.", r.until)
            is UnlockResult.Wrong -> AccessResult.Denied("PIN incorrecto.", r.lockedUntil)
            else -> AccessResult.Failed("Ingresa con tu correo y contraseña.")
        }.also { refreshProfiles() }
    }

    /**
     * Retoma, sin pedir el PIN, a quien tiene la caja abierta en este teléfono (la app se
     * cerró o pasó a segundo plano). Solo si su perfil sigue habilitado aquí con su sesión y no
     * debe cambiar el PIN; si no, devuelve false y hay que entrar con PIN como siempre.
     */
    suspend fun resume(userId: String, method: UnlockMethod): Boolean {
        _unlocked.value?.let { return it == userId }
        val p = withContext(work) { vault.profile(userId) } ?: return false
        if (!p.hasSession || p.sendOnly || p.mustChangePin) return false
        val json = withContext(work) { vault.session(userId) } ?: return false
        _pinChangeRequired.value = false
        activate(userId, p.displayName, p.role, json, method)
        scope.launch { verifyOnline(userId) }
        return true
    }

    /**
     * Cierra la sesión operativa: vuelve a la selección de perfil. No cierra la caja ni borra
     * la sesión guardada; las operaciones ya registradas conservan a su autor.
     */
    suspend fun lock(reason: String) {
        exclusive { host.deactivate() }
        _unlocked.value = null
        _pinChangeRequired.value = false
        operators.clear(reason)
        refreshProfiles()
    }

    /**
     * Quita el perfil de este teléfono y cierra esa sesión en el servidor. Si la persona tiene
     * operaciones sin enviar, su sesión se conserva solo para enviarlas: deja de aparecer y de
     * poder entrar, y [releaseSent] la borra cuando el servidor las recibió.
     */
    suspend fun forget(userId: String): Forgotten {
        if (_unlocked.value == userId) lock("perfil_quitado")
        val pending = unsentFor(userId)
        if (pending > 0 && withContext(work) { vault.keepForSending(userId) }) {
            refreshProfiles()
            // Se ve en la selección de perfil, adonde vuelve el teléfono si era quien operaba.
            return Forgotten.KeptForSending(pending).also { _notice.value = it.notice() }
        }
        val json = withContext(work) { vault.session(userId).also { vault.remove(userId) } }
        refreshProfiles()
        json?.let { scope.launch { runCatching { host.revoke(it) } } }
        return Forgotten.Removed
    }

    /** Nombre guardado aquí de [userId] (null si no está) y cómo pueden salir sus operaciones. */
    suspend fun reachOf(userId: String): Pair<String?, AuthorReach> = withContext(work) {
        val p = vault.profile(userId)
        p?.displayName to when {
            p == null || !p.hasSession -> AuthorReach.NO_SESSION
            p.sendOnly -> AuthorReach.SEND_ONLY
            else -> AuthorReach.ENABLED
        }
    }

    /** Borra las sesiones conservadas «solo para enviar» cuyas operaciones ya recibió el servidor. */
    suspend fun releaseSent() {
        for (id in withContext(work) { vault.sendOnlyIds() }) {
            if (unsentFor(id) > 0) continue
            val json = withContext(work) { vault.session(id).also { vault.remove(id) } }
            json?.let { scope.launch { runCatching { host.revoke(it) } } }
        }
    }

    /**
     * El dueño habilita en este teléfono a un trabajador: entra con la cuenta que creó para
     * esa persona en el panel de Supabase, registra o actualiza su perfil en el servidor y
     * le deja un PIN inicial que deberá cambiar al entrar. También sirve para restablecer el PIN.
     */
    suspend fun enableWorker(
        team: TeamRepository,
        ownUserId: String,
        email: String,
        password: String,
        displayName: String,
        role: MemberRole,
        initialPin: String,
    ): AccessResult<TeamMember> {
        if (role == MemberRole.OWNER) return AccessResult.Failed("Desde la app solo se registran empleados y supervisoras.")
        TeamRules.nameProblem(displayName)?.let { return AccessResult.Failed(it) }
        PinPolicy.problem(initialPin)?.let { return AccessResult.Failed(it) }
        AccountRules.emailProblem(email)?.let { return AccessResult.Failed(it) }
        if (password.isEmpty()) return AccessResult.Failed("Escribe la contraseña que creaste para esa cuenta.")
        val login = try {
            host.signInDetached(AccountRules.normalizeEmail(email), password)
        } catch (e: AccountException) {
            return AccessResult.Failed(e.error.message)
        }
        try {
            TeamRules.selfEditProblem(ownUserId, login.userId)?.let { return AccessResult.Failed(it) }
            val member = TeamMember(login.userId, displayName.trim(), role, active = true)
            val saved = when (login.ownProfile()) {
                RoleCheck.NoProfile -> team.add(ownUserId, member.userId, member.displayName, role)
                is RoleCheck.Owner -> return AccessResult.Failed("Esa cuenta es de dueño: no se registra como trabajador.")
                is RoleCheck.Unavailable -> return AccessResult.Failed(AccountError.NETWORK.message)
                else -> team.update(ownUserId, member)
            }
            if (saved is TeamRepository.Result.Failed) return AccessResult.Failed(saved.message)
            // El servidor tiene la última palabra: se lee de nuevo el perfil con la sesión del trabajador.
            val confirmed = login.ownProfile()
            if (confirmed !is RoleCheck.OtherRole || confirmed.role != role) {
                return AccessResult.Failed("El servidor no confirmó el perfil. No se habilitó en este teléfono.")
            }
            val json = login.sessionJson()
            withContext(work) { vault.enroll(member.userId, confirmed.displayName, StaffRole.valueOf(role.name), json, initialPin, mustChangePin = true) }
            refreshProfiles()
            return AccessResult.Ok(member.copy(displayName = confirmed.displayName))
        } catch (e: AccountException) {
            return AccessResult.Failed(e.error.message)
        } finally {
            login.close()
        }
    }

    private suspend fun activate(userId: String, name: String, role: StaffRole, sessionJson: String, method: UnlockMethod) {
        clearNotice()
        exclusive { host.activate(userId, sessionJson) }
        _unlocked.value = userId
        operators.setVerified(userId, name, role, method)
    }

    /** Con conexión, confirma en el servidor que el perfil sigue activo y con el mismo rol. */
    internal suspend fun verifyOnline(userId: String) {
        val check = try {
            host.activeProfile(userId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        if (_unlocked.value != userId) return
        when (check) {
            is RoleCheck.Owner -> sync(userId, check.displayName, StaffRole.OWNER)
            is RoleCheck.OtherRole -> sync(userId, check.displayName, StaffRole.valueOf(check.role.name))
            is RoleCheck.Inactive, RoleCheck.NoProfile -> {
                val kept = forget(userId).notice()
                _notice.value = "Esa cuenta fue desactivada por el dueño. Ya no puede operar en este teléfono." + (kept?.let { " $it" } ?: "")
            }
            is RoleCheck.Unavailable -> Unit // Sin conexión: sigue la última verificación.
        }
    }

    private suspend fun sync(userId: String, name: String, role: StaffRole) {
        val current = withContext(work) { vault.profile(userId) } ?: return
        if (current.displayName == name && current.role == role) return
        withContext(work) { vault.updateProfile(userId, name, role) }
        refreshProfiles()
        val op = operators.current()
        if (op is Operator.Member && op.userId == userId) operators.setVerified(userId, name, role, operators.unlockMethod())
    }
}
