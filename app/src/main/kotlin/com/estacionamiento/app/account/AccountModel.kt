package com.estacionamiento.app.account

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

// Modelo de la cuenta en la nube (fase 5). Sin dependencias de Android para
// poder probarlo en la JVM. La operación del estacionamiento no depende de nada
// de este paquete: la cuenta es opcional y solo se usa con conexión.

/** URL del proyecto y clave publicable, inyectadas al compilar. */
data class AccountConfig(val url: String, val publishableKey: String) {
    companion object {
        /**
         * Devuelve null si falta algo o si la clave no es una *publishable key*.
         * Rechaza a propósito las claves secretas (`sb_secret_…`) y las JWT antiguas
         * (`anon` o `service_role`): la app solo acepta la clave pensada para clientes.
         */
        fun from(url: String?, key: String?): AccountConfig? {
            val u = url?.trim().orEmpty().trimEnd('/')
            val k = key?.trim().orEmpty()
            if (!u.startsWith("https://") || u.length <= "https://".length) return null
            if (!k.startsWith(PUBLISHABLE_PREFIX) || k.length <= PUBLISHABLE_PREFIX.length) return null
            return AccountConfig(u, k)
        }

        const val PUBLISHABLE_PREFIX = "sb_publishable_"
    }
}

/** Usuario con sesión iniciada. El id es el UUID de Supabase Auth. */
data class AccountUser(val id: String, val email: String)

enum class MemberRole(val label: String) {
    EMPLOYEE("Empleado"),
    SUPERVISOR("Supervisora"),
    OWNER("Dueño"),
}

/** Resultado de leer el perfil propio en `public.profile` (RLS solo deja ver el propio). */
sealed interface RoleCheck {
    /** Perfil `OWNER` activo: el servidor reconoce a esta cuenta como dueño. */
    data class Owner(val displayName: String) : RoleCheck
    data class OtherRole(val displayName: String, val role: MemberRole) : RoleCheck
    data class Inactive(val displayName: String) : RoleCheck
    /** La cuenta existe en Auth pero no tiene perfil: no tiene ningún permiso. */
    data object NoProfile : RoleCheck
    data class Unavailable(val message: String) : RoleCheck
}

/**
 * Interpreta la respuesta de PostgREST a `select display_name, role, active`
 * filtrada por el propio id. Un rol desconocido no se trata como dueño.
 */
fun parseOwnProfile(json: String): RoleCheck {
    val rows = runCatching { Json.parseToJsonElement(json) as? JsonArray }.getOrNull()
        ?: return RoleCheck.Unavailable("Respuesta del servidor no válida.")
    val row = rows.firstOrNull() as? JsonObject ?: return RoleCheck.NoProfile
    val name = row["display_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "(sin nombre)"
    val active = row["active"]?.jsonPrimitive?.booleanOrNull ?: false
    val role = MemberRole.entries.firstOrNull { it.name == row["role"]?.jsonPrimitive?.contentOrNull }
        ?: return RoleCheck.Unavailable("El perfil tiene un rol desconocido.")
    return when {
        !active -> RoleCheck.Inactive(name)
        role == MemberRole.OWNER -> RoleCheck.Owner(name)
        else -> RoleCheck.OtherRole(name, role)
    }
}

/** Errores que la pantalla sabe explicar. */
enum class AccountError(val message: String) {
    NETWORK("Sin conexión con el servidor. Revisa internet e inténtalo de nuevo; la operación del estacionamiento sigue funcionando."),
    INVALID_CREDENTIALS("Correo o contraseña incorrectos."),
    RATE_LIMITED("Demasiados intentos. Espera un rato antes de volver a intentarlo."),
    NOT_SIGNED_IN("La sesión no está activa. Vuelve a ingresar."),
    UNKNOWN("No se pudo completar la operación. Inténtalo de nuevo."),
}

class AccountException(val error: AccountError, cause: Throwable? = null) : Exception(error.message, cause)

/**
 * Validaciones locales antes de llamar al servidor. Las contraseñas no se crean ni
 * se cambian desde la app: las asigna el administrador (ver
 * LEEME.md, «Restablecer una contraseña»).
 */
object AccountRules {
    fun normalizeEmail(raw: String): String = raw.trim().lowercase()

    fun emailProblem(raw: String): String? {
        val e = normalizeEmail(raw)
        return if (Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(e)) null else "Escribe un correo válido."
    }
}
