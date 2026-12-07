package com.estacionamiento.app.account

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

// Equipo (cuentas individuales) y descarga de configuración. Sin dependencias de
// Android para probarlo en la JVM. Las cuentas de Auth se crean en el panel de
// Supabase (Authentication → Users), nunca desde la app ni por SQL: la app solo
// registra el perfil (`public.profile`), y RLS deja hacerlo únicamente al dueño.

/** Perfil de un trabajador tal como lo ve el dueño. */
data class TeamMember(val userId: String, val displayName: String, val role: MemberRole, val active: Boolean)

/** Respuesta cruda de PostgREST para las tres tablas de configuración. */
data class ServerConfigJson(val tariffs: String, val versions: String, val methods: String)

/** Lo que el dueño hace con el equipo en el servidor. */
interface TeamGateway {
    /** JSON (arreglo) de `public.profile`: id, display_name, role, active. */
    suspend fun listProfilesJson(): String
    suspend fun insertProfile(member: TeamMember)
    suspend fun updateProfile(member: TeamMember)
}

/** Lectura de la configuración que administra el servidor (solo lectura, RLS de miembro). */
interface ConfigGateway {
    suspend fun fetchConfig(): ServerConfigJson
}

/** Falla de una operación de equipo, con un mensaje ya traducido para la pantalla. */
class TeamException(message: String, cause: Throwable? = null) : Exception(message, cause)

object TeamRules {
    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    fun normalizeUserId(raw: String): String = raw.trim().lowercase()

    fun userIdProblem(raw: String): String? =
        if (UUID.matches(normalizeUserId(raw))) null
        else "El código de cuenta debe ser el UUID que aparece en «Cuenta» del teléfono del trabajador."

    fun nameProblem(raw: String): String? = raw.trim().let {
        when {
            it.isEmpty() -> "Escribe el nombre del trabajador."
            it.length > 80 -> "El nombre no puede superar 80 caracteres."
            else -> null
        }
    }

    /**
     * El dueño no cambia su propio perfil desde la app: así nunca se quita a sí
     * mismo el acceso por un toque. (El servidor además exige un dueño activo.)
     */
    fun selfEditProblem(ownUserId: String, target: String): String? =
        if (normalizeUserId(ownUserId) == normalizeUserId(target)) "Tu propia cuenta de dueño no se modifica desde aquí." else null

    /** Traduce el mensaje del servidor a algo que el dueño entienda. */
    fun explain(status: Int?, serverMessage: String?): String {
        val m = serverMessage.orEmpty()
        return when {
            m.contains("foreign key", ignoreCase = true) ->
                "Ese código no corresponde a una cuenta del servidor. Crea primero la cuenta en el panel de Supabase (Authentication → Users)."
            m.contains("duplicate key", ignoreCase = true) -> "Esa cuenta ya tiene perfil: edítala en la lista."
            m.contains("dueño activo", ignoreCase = true) -> "Debe quedar al menos un dueño activo."
            m.contains("row-level security", ignoreCase = true) || status == 401 || status == 403 ->
                "Solo el dueño, con su sesión iniciada, puede administrar el equipo."
            else -> "El servidor no aceptó el cambio${status?.let { " ($it)" } ?: ""}. No se modificó nada."
        }
    }
}

/** Interpreta `select id, display_name, role, active from profile`. Filas inválidas se ignoran. */
fun parseTeam(json: String): List<TeamMember>? {
    val rows = runCatching { Json.parseToJsonElement(json) as? JsonArray }.getOrNull() ?: return null
    return rows.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val role = MemberRole.entries.firstOrNull { it.name == o["role"]?.jsonPrimitive?.contentOrNull } ?: return@mapNotNull null
        TeamMember(
            userId = id,
            displayName = o["display_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            role = role,
            active = o["active"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }.sortedWith(compareBy({ !it.active }, { -it.role.ordinal }, { it.displayName.lowercase() }))
}

/**
 * Casos de uso del equipo. Valida en el teléfono y deja la última palabra al
 * servidor (RLS y el guardia del último dueño). Nunca deja escapar excepciones.
 */
class TeamRepository(private val gateway: TeamGateway) {
    sealed interface Result<out T> {
        data class Ok<T>(val value: T) : Result<T>
        data class Failed(val message: String) : Result<Nothing>
    }

    suspend fun list(): Result<List<TeamMember>> = call {
        parseTeam(gateway.listProfilesJson()) ?: throw TeamException("Respuesta del servidor no válida.")
    }

    suspend fun add(ownUserId: String, rawUserId: String, rawName: String, role: MemberRole): Result<TeamMember> {
        TeamRules.userIdProblem(rawUserId)?.let { return Result.Failed(it) }
        TeamRules.nameProblem(rawName)?.let { return Result.Failed(it) }
        TeamRules.selfEditProblem(ownUserId, rawUserId)?.let { return Result.Failed(it) }
        val m = TeamMember(TeamRules.normalizeUserId(rawUserId), rawName.trim(), role, active = true)
        return call { gateway.insertProfile(m); m }
    }

    suspend fun update(ownUserId: String, member: TeamMember): Result<TeamMember> {
        TeamRules.nameProblem(member.displayName)?.let { return Result.Failed(it) }
        TeamRules.selfEditProblem(ownUserId, member.userId)?.let { return Result.Failed(it) }
        val m = member.copy(displayName = member.displayName.trim())
        return call { gateway.updateProfile(m); m }
    }

    private suspend fun <T> call(block: suspend () -> T): Result<T> = try {
        Result.Ok(block())
    } catch (e: TeamException) {
        Result.Failed(e.message ?: "No se pudo completar la operación.")
    } catch (e: AccountException) {
        Result.Failed(e.error.message)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.Failed(AccountError.UNKNOWN.message)
    }
}
