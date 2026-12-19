package com.estacionamiento.app.account

import io.github.jan.supabase.SupabaseClient
import com.estacionamiento.app.account.quick.DetachedLogin
import com.estacionamiento.app.account.quick.SessionHost
import com.estacionamiento.domain.quickaccess.ProfileVault
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.exception.AuthErrorCode
import io.github.jan.supabase.auth.exception.AuthRestException
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.exceptions.HttpRequestException
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Columns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Implementación con el cliente oficial de Kotlin (supabase-kt 3.0.2).
 * Solo usa la *publishable key*: lo que cada cuenta puede ver lo decide RLS en
 * el servidor. No hay llamadas de administración ni claves secretas.
 *
 * Cada persona tiene su propia sesión, guardada cifrada en [vault] (Android Keystore).
 * El cliente principal usa la sesión de quien desbloqueó el teléfono; al bloquear no
 * queda ninguna activa. La recuperación de contraseña por correo está aplazada: las
 * contraseñas las asigna el administrador fuera de la app.
 */
class SupabaseAccountGateway(
    private val config: AccountConfig,
    private val vault: ProfileVault,
    /** La sesión activa quedó lista para usar con el servidor (p. ej. se renovó al volver la red). */
    private val onSessionReady: () -> Unit = {},
    /** false solo en pruebas: sin ciclo de vida ni preferencias de Android. */
    androidPlatform: Boolean = true,
) : AccountGateway, TeamGateway, ConfigGateway, SharedStaysGateway, SessionHost {

    /** Quién tiene el teléfono desbloqueado: su sesión es la del cliente principal. */
    @Volatile
    private var activeUser: String? = null

    private val client: SupabaseClient = createSupabaseClient(config.url, config.publishableKey) {
        install(Auth) {
            // Nada en preferencias: la sesión vive cifrada en el almacén de perfiles y se
            // renueva sola mientras hay conexión. Al arrancar no hay ninguna activa.
            sessionManager = VaultSessionManager(vault) { activeUser }
            autoLoadFromStorage = true
            autoSaveToStorage = true
            if (!androidPlatform) {
                enableLifecycleCallbacks = false
                codeVerifierCache = MemoryCodeVerifierCache()
            }
        }
        install(Postgrest)
    }

    /** Renovación de la sesión activa, aparte de quien desbloquea: sin red puede tardar mucho. */
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile
    private var refreshJob: Job? = null

    /**
     * Hay alguien desbloqueado y su sesión sirve ahora para hablar con el servidor (no está
     * vencida). Sin red una sesión puede quedar vencida un buen rato: se espera a que se renueve.
     */
    internal fun sessionUsable(): Boolean {
        if (activeUser == null) return false
        val session = client.auth.currentSessionOrNull() ?: return false
        return session.expiresAt > Clock.System.now() + 30.seconds
    }

    /** Envío de la cola con la sesión de quien desbloqueó el teléfono (solo sus operaciones). */
    fun syncTransport(deviceName: String): SupabaseSyncTransport =
        SupabaseSyncTransport(
            client, deviceName,
            userIdOf = { activeUser?.takeIf { client.auth.currentSessionOrNull() != null } },
            // Con la sesión vencida (sin red hace rato) no se envía: el servidor respondería 401.
            prepare = { sessionUsable() },
        )

    // ───────────── Sesiones por persona (acceso rápido) ─────────────

    override suspend fun signInDetached(email: String, password: String): DetachedLogin = mapped {
        val c = detachedClient(config, MemorySessionManager())
        try {
            c.auth.signInWith(Email) {
                this.email = email
                this.password = password
            }
        } catch (e: Exception) {
            c.close()
            throw e
        }
        val session = c.auth.currentSessionOrNull()
        val id = c.auth.currentUserOrNull()?.id ?: session?.user?.id
        if (session == null || id == null) {
            c.close()
            throw AccountException(AccountError.NOT_SIGNED_IN)
        }
        object : DetachedLogin {
            override val userId: String = id
            override suspend fun sessionJson(): String = encodeSession(c.auth.currentSessionOrNull() ?: session)
            override suspend fun ownProfile(): RoleCheck = try {
                parseOwnProfile(c.from("profile").select(Columns.list("display_name", "role", "active")) { filter { eq("id", id) } }.data)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RoleCheck.Unavailable(toAccountError(e).message)
            }
            override suspend fun close() {
                runCatching { c.auth.stopAutoRefreshForCurrentSession() }
                c.close()
            }
        }
    }

    /**
     * Nunca espera a la red. supabase-kt (3.0.2), al importar una sesión vencida con renovación
     * automática, intenta renovarla dentro de la misma llamada y, sin conexión, reintenta cada
     * 10 s para siempre: el PIN no terminaba de abrir y la app quedaba pegada. Ahora la sesión
     * se carga tal cual (sin red) y la renovación corre aparte; cuando lo logra, avisa.
     */
    override suspend fun activate(userId: String, sessionJson: String) {
        refreshJob?.cancel()
        activeUser = userId
        client.auth.importSession(decodeSession(sessionJson), autoRefresh = false)
        refreshJob = refreshScope.launch {
            try {
                // Vigente: programa la renovación y vuelve enseguida. Vencida: reintenta hasta
                // que vuelva la red (o el servidor la rechace).
                client.auth.startAutoRefreshForCurrentSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            if (activeUser == userId && sessionUsable()) onSessionReady()
        }
    }

    override suspend fun deactivate() {
        refreshJob?.cancel()
        refreshJob = null
        activeUser = null
        // Solo la quita del cliente: la sesión guardada de esa persona sigue en el almacén.
        runCatching { client.auth.clearSession() }
    }

    override suspend fun activeProfile(userId: String): RoleCheck {
        // Sin una sesión vigente la consulta saldría sin cuenta y el servidor devolvería «sin
        // perfil», como si la hubieran desactivado. Se espera un poco a que se renueve.
        withTimeoutOrNull(20_000) { client.auth.sessionStatus.first { sessionUsable() } }
        if (!sessionUsable()) return RoleCheck.Unavailable(AccountError.NETWORK.message)
        return try {
            parseOwnProfile(fetchOwnProfileJson(userId))
        } catch (e: AccountException) {
            RoleCheck.Unavailable(e.error.message)
        }
    }

    override suspend fun revoke(sessionJson: String) {
        val c = detachedClient(config, MemorySessionManager())
        try {
            c.auth.importSession(decodeSession(sessionJson), false)
            c.auth.signOut()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Sin red: la sesión ya no está en el teléfono y vence sola en el servidor.
        } finally {
            c.close()
        }
    }

    override suspend fun restoreSession(): AccountUser? = mapped {
        // La sesión guardada se carga en segundo plano; se espera a que termine.
        withTimeoutOrNull(10_000) {
            client.auth.sessionStatus.first { it !is SessionStatus.Initializing }
        }
        currentUser()
    }

    override suspend fun signIn(email: String, password: String): AccountUser = mapped {
        client.auth.signInWith(Email) {
            this.email = email
            this.password = password
        }
        currentUser() ?: throw AccountException(AccountError.NOT_SIGNED_IN)
    }

    override suspend fun signOut() {
        try {
            client.auth.signOut()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Sin red no se puede avisar al servidor; igual se borra la sesión local.
            client.auth.clearSession()
        }
    }

    override suspend fun fetchOwnProfileJson(userId: String): String = mapped {
        client.from("profile")
            .select(Columns.list("display_name", "role", "active")) {
                filter { eq("id", userId) }
            }
            .data
    }

    // ───────────── Equipo (solo el dueño escribe: RLS) ─────────────

    override suspend fun listProfilesJson(): String = team {
        client.from("profile").select(Columns.list("id", "display_name", "role", "active")).data
    }

    override suspend fun insertProfile(member: TeamMember) {
        team { client.from("profile").insert(member.toJson(withId = true)) }
    }

    override suspend fun updateProfile(member: TeamMember) {
        team {
            val rows = client.from("profile").update(member.toJson(withId = false)) {
                select(Columns.list("id"))
                filter { eq("id", member.userId) }
            }.data
            // RLS filtra en silencio: 0 filas = no se cambió nada (sin permiso o sin perfil).
            if (rows.trim() == "[]") throw TeamException("No se cambió nada: la cuenta no existe o tu sesión no es de dueño.")
        }
    }

    private fun TeamMember.toJson(withId: Boolean) = buildJsonObject {
        if (withId) put("id", userId)
        put("display_name", displayName)
        put("role", role.name)
        put("active", active)
    }

    private suspend fun <T> team(block: suspend () -> T): T = try {
        block()
    } catch (e: TeamException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: RestException) {
        throw TeamException(TeamRules.explain(e.statusCode, e.error), e)
    } catch (e: Exception) {
        throw AccountException(toAccountError(e), e)
    }

    // ───────────── Configuración (lectura de miembro) ─────────────

    override suspend fun fetchConfig(): ServerConfigJson = mapped {
        ServerConfigJson(
            tariffs = client.from("tariff").select(Columns.list("id", "name", "active")).data,
            versions = client.from("tariff_version").select(
                Columns.list(
                    "tariff_id", "version", "mode", "unit_price_clp", "unit_minutes", "fraction_minutes",
                    "grace_minutes", "grace_mode", "max_amount_clp", "max_window_minutes", "rounding_step",
                    "rounding", "valid_from", "valid_to", "tiers",
                ),
            ).data,
            methods = client.from("payment_method").select(Columns.list("id", "name", "kind", "active", "sort_order")).data,
        )
    }

    // ───────────── Vehículos compartidos entre teléfonos (lectura de miembro) ─────────────

    override suspend fun fetchActiveIdsJson(): String = mapped {
        // Sin sesión, RLS respondería una lista vacía, que se confundiría con «no queda nadie».
        if (client.auth.currentSessionOrNull() == null) throw AccountException(AccountError.NOT_SIGNED_IN)
        client.from("stay").select(Columns.list("id", "entry_device_id")) { filter { eq("status", "ACTIVE") } }.data
    }

    override suspend fun fetchStaysJson(uuids: List<String>): String = mapped {
        if (client.auth.currentSessionOrNull() == null) throw AccountException(AccountError.NOT_SIGNED_IN)
        if (uuids.isEmpty()) "[]"
        else client.from("stay").select(Columns.list(*SHARED_STAY_COLUMNS.toTypedArray())) { filter { isIn("id", uuids) } }.data
    }

    override suspend fun fetchPausedJson(): String = mapped {
        if (client.auth.currentSessionOrNull() == null) throw AccountException(AccountError.NOT_SIGNED_IN)
        client.postgrest.rpc("paused_stay_ids", buildJsonObject { }).data
    }

    private fun currentUser(): AccountUser? {
        val user = client.auth.currentUserOrNull() ?: return null
        return AccountUser(id = user.id, email = user.email.orEmpty())
    }

    private suspend fun <T> mapped(block: suspend () -> T): T = try {
        block()
    } catch (e: AccountException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw AccountException(toAccountError(e), e)
    }

    companion object {
        /**
         * Envío de las operaciones de [userId] con su propia sesión guardada, aunque ahora opere
         * otra persona. Un cliente aparte, sin renovación automática, que se cierra al terminar.
         */
        fun userSyncTransport(config: AccountConfig, vault: ProfileVault, userId: String, deviceName: String): SupabaseSyncTransport {
            val c = detachedClient(config, VaultSessionManager(vault) { userId })
            return SupabaseSyncTransport(
                c, deviceName,
                userIdOf = { userId },
                prepare = prepare@{
                    val stored = withContext(Dispatchers.IO) { vault.session(userId) }
                        ?.let { runCatching { decodeSession(it) }.getOrNull() } ?: return@prepare false
                    val session = if (stored.expiresAt <= Clock.System.now() + 60.seconds) {
                        // Los tokens rotan: la sesión nueva se guarda antes de usarla.
                        val renewed = try {
                            c.auth.refreshSession(stored.refreshToken)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            return@prepare false
                        }
                        withContext(Dispatchers.IO) { vault.saveSession(userId, encodeSession(renewed)) }
                        renewed
                    } else {
                        stored
                    }
                    c.auth.importSession(session, false)
                    true
                },
                onClose = { c.close() },
            )
        }

        /** Cliente aparte: sin preferencias, sin ciclo de vida de Android y sin renovación automática. */
        internal fun detachedClient(config: AccountConfig, manager: SessionManager): SupabaseClient =
            createSupabaseClient(config.url, config.publishableKey) {
                install(Auth) {
                    sessionManager = manager
                    codeVerifierCache = MemoryCodeVerifierCache()
                    autoLoadFromStorage = false
                    autoSaveToStorage = true
                    alwaysAutoRefresh = false
                    enableLifecycleCallbacks = false
                }
                install(Postgrest)
            }
    }
}

private val sessionCodec = Json { ignoreUnknownKeys = true; encodeDefaults = true }

internal fun encodeSession(s: UserSession): String = sessionCodec.encodeToString(UserSession.serializer(), s)

internal fun decodeSession(json: String): UserSession = sessionCodec.decodeFromString(UserSession.serializer(), json)

/**
 * Guarda la sesión de Supabase en el almacén cifrado, a nombre de la persona dueña de esa
 * sesión. Borrar no hace nada: un perfil se quita del teléfono solo a propósito.
 */
class VaultSessionManager(private val vault: ProfileVault, private val userId: () -> String?) : SessionManager {
    override suspend fun saveSession(session: UserSession) {
        val id = session.user?.id ?: userId() ?: return
        withContext(Dispatchers.IO) { vault.saveSession(id, encodeSession(session)) }
    }

    override suspend fun loadSession(): UserSession? {
        val id = userId() ?: return null
        return withContext(Dispatchers.IO) { vault.session(id) }?.let { runCatching { decodeSession(it) }.getOrNull() }
    }

    override suspend fun deleteSession() = Unit
}

/** Traduce las excepciones de supabase-kt a errores que la pantalla sabe explicar. */
internal fun toAccountError(e: Throwable): AccountError = when (e) {
    is HttpRequestException -> AccountError.NETWORK
    is AuthRestException -> when (e.errorCode) {
        AuthErrorCode.InvalidCredentials -> AccountError.INVALID_CREDENTIALS
        AuthErrorCode.OverRequestRateLimit -> AccountError.RATE_LIMITED
        AuthErrorCode.SessionNotFound, AuthErrorCode.SessionExpired -> AccountError.NOT_SIGNED_IN
        else -> if (e.statusCode == 429) AccountError.RATE_LIMITED else AccountError.UNKNOWN
    }
    is RestException -> when (e.statusCode) {
        429 -> AccountError.RATE_LIMITED
        401 -> AccountError.NOT_SIGNED_IN
        else -> AccountError.UNKNOWN
    }
    is java.io.IOException -> AccountError.NETWORK
    else -> AccountError.UNKNOWN
}
