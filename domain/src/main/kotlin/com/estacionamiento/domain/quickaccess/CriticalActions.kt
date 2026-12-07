package com.estacionamiento.domain.quickaccess

import com.estacionamiento.domain.access.Permission

/** Cómo entró quien opera ahora: con correo y contraseña (verificado por el servidor) o con su PIN local. */
enum class UnlockMethod { PASSWORD, PIN }

/**
 * Un PIN local no es una autorización ilimitada: las acciones administrativas críticas
 * exigen haber entrado con correo y contraseña en esta sesión. Las demás siguen el rol
 * ([com.estacionamiento.domain.access.AccessPolicy]) y el servidor las vuelve a validar al sincronizar.
 */
object CriticalActions {
    val NEED_PASSWORD: Set<Permission> = setOf(Permission.MANAGE_TEAM, Permission.EDIT_CONFIG, Permission.RESTORE_BACKUP)

    const val MESSAGE = "Para esta acción confirma tu identidad con tu correo y contraseña (Cuenta → Confirmar con contraseña)."

    fun denial(method: UnlockMethod, permission: Permission): String? =
        if (method == UnlockMethod.PIN && permission in NEED_PASSWORD) MESSAGE else null
}
