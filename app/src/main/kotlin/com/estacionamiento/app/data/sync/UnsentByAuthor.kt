package com.estacionamiento.app.data.sync

/** Cómo pueden salir de este teléfono las operaciones de un autor. */
enum class AuthorReach {
    /** Habilitado aquí: salen con su sesión. */
    ENABLED,

    /** Quitado o desactivado con operaciones pendientes: su sesión se conserva solo para enviarlas. */
    SEND_ONLY,

    /** Sin sesión guardada aquí: esperan a que vuelva a entrar en este teléfono. */
    NO_SESSION,

    /** Anteriores a las cuentas (sin autor): salen con cualquier sesión. */
    ANY_SESSION,
}

/** Operaciones que aún se enviarán de un autor, con lo necesario para mostrarlas. */
data class AuthorUnsent(
    val userId: String?,
    val name: String?,
    val reach: AuthorReach,
    val count: Int,
    val oldestAt: Long,
)

object UnsentAlert {
    /** Desde cuánto sin enviar se avisa en el inicio. */
    const val STALE_AFTER_MS = 12 * 60 * 60_000L

    fun isStale(list: List<AuthorUnsent>, now: Long): Boolean = list.any { now - it.oldestAt > STALE_AFTER_MS }

    /** Una línea por autor, para la tarjeta de envío y la de Equipo. */
    fun describe(a: AuthorUnsent, format: (Long) -> String): String {
        val who = when {
            a.userId == null -> "Sin autor (anteriores a las cuentas)"
            a.name != null -> a.name
            else -> "Cuenta …${a.userId.takeLast(4)}"
        }
        val base = "$who: ${a.count} por enviar desde ${format(a.oldestAt)}."
        return when (a.reach) {
            AuthorReach.ENABLED, AuthorReach.ANY_SESSION -> base
            AuthorReach.SEND_ONLY -> "$base Ya no entra aquí; su sesión se conserva solo para enviarlas."
            AuthorReach.NO_SESSION -> "$base Su sesión no está en este teléfono: saldrán cuando vuelva a entrar aquí."
        }
    }
}
