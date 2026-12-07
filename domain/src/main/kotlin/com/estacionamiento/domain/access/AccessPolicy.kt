package com.estacionamiento.domain.access

/** Rol de una cuenta. Lo decide el servidor (`public.profile.role`), nunca el teléfono. */
enum class StaffRole(val label: String) {
    EMPLOYEE("Empleado"),
    SUPERVISOR("Supervisora"),
    OWNER("Dueño"),
}

/** Acciones que dependen del rol de quien opera el teléfono. */
enum class Permission {
    REGISTER_ENTRY,
    CHECKOUT,
    OPERATE_SHIFT,
    CORRECT_PLATE,
    VOID_STAY,
    VOID_PAYMENT,
    ISSUE_SPECIAL_TICKET,
    /** Anular un ticket especial: solo el dueño, hasta que exista un flujo de autorización propio. */
    VOID_SPECIAL_TICKET,
    /** Registrar un ingreso con una matrícula que ya está dentro (con motivo; siempre deja incidencia). */
    AUTHORIZE_DUPLICATE_PLATE,
    /** Despachar con saldo pendiente sin pedir autorización: solo el dueño (los demás la piden al dueño). */
    EXIT_WITH_BALANCE,
    VIEW_REPORTS,
    CREATE_BACKUP,
    RESTORE_BACKUP,
    EDIT_CONFIG,
    DOWNLOAD_CONFIG,
    MANAGE_TEAM,
    /** Elegir la impresora y probarla. */
    CONFIGURE_PRINTER,
    /** Cerrar la caja (arqueo). El empleado abre y opera su caja, pero no la cierra. */
    CLOSE_SHIFT,
    /** Cerrar el turno que abrió otra persona (por ejemplo, el de un empleado). */
    CLOSE_OTHERS_SHIFT,
    /** Ver los cierres de todos y regenerar sus reportes. Sin él, solo los propios. */
    VIEW_ALL_CLOSES,
}

/** Quién opera el teléfono ahora. */
sealed interface Operator {
    /** Teléfono que nunca tuvo una cuenta verificada. No puede operar: debe iniciar sesión. */
    data object Unlinked : Operator

    /** Teléfono que tuvo una cuenta, ahora sin sesión válida. No puede operar: debe iniciar sesión. */
    data object Anonymous : Operator

    /** Cuenta verificada por el servidor (perfil activo). El id es el UUID de Supabase Auth. */
    data class Member(val userId: String, val displayName: String, val role: StaffRole) : Operator
}

/**
 * Permisos por rol. Coinciden con lo que el servidor permite (RLS): solo el dueño
 * cambia la configuración y el equipo, anula tickets especiales y despacha con saldo sin
 * pedir autorización; las demás anulaciones son de supervisora o dueño. La excepción de
 * matrícula duplicada la autoriza la supervisora o el dueño con su sesión.
 * Un empleado abre su caja y opera ingresos, cobros y movimientos, y puede corregir
 * una matrícula (la corrección viaja al servidor para revisión). El cierre de caja
 * (arqueo) lo hace la supervisora o el dueño.
 *
 * Sin una cuenta verificada no se permite nada: no hay operación anónima.
 */
object AccessPolicy {
    private val EMPLOYEE = setOf(
        Permission.REGISTER_ENTRY,
        Permission.CHECKOUT,
        Permission.OPERATE_SHIFT,
        Permission.CORRECT_PLATE,
        Permission.DOWNLOAD_CONFIG,
        Permission.CONFIGURE_PRINTER,
    )

    private val SUPERVISOR = EMPLOYEE + setOf(
        Permission.VOID_STAY,
        Permission.VOID_PAYMENT,
        Permission.ISSUE_SPECIAL_TICKET,
        Permission.AUTHORIZE_DUPLICATE_PLATE,
        Permission.VIEW_REPORTS,
        Permission.CLOSE_SHIFT,
        Permission.CREATE_BACKUP,
        Permission.CLOSE_OTHERS_SHIFT,
        Permission.VIEW_ALL_CLOSES,
    )

    fun allows(operator: Operator, permission: Permission): Boolean = when (operator) {
        Operator.Unlinked, Operator.Anonymous -> false
        is Operator.Member -> when (operator.role) {
            StaffRole.OWNER -> true
            StaffRole.SUPERVISOR -> permission in SUPERVISOR
            StaffRole.EMPLOYEE -> permission in EMPLOYEE
        }
    }

    /** Mensaje para la pantalla cuando no está permitido; null si está permitido. */
    fun denial(operator: Operator, permission: Permission): String? = when {
        allows(operator, permission) -> null
        operator !is Operator.Member -> SIGN_IN_REQUIRED
        permission == Permission.MANAGE_TEAM -> "Solo el dueño, con su cuenta iniciada, administra el equipo."
        permission == Permission.CLOSE_SHIFT -> CLOSE_BY_SUPERVISOR
        else -> "Tu rol (${operator.role.label}) no permite esta acción."
    }

    const val SIGN_IN_REQUIRED = "Inicia sesión con tu cuenta para operar."

    const val CLOSE_BY_SUPERVISOR = "El cierre de caja lo hace la supervisora o el dueño."

    /** Referencia del autor que viaja en cada operación; null si no hay cuenta verificada. */
    fun userRef(operator: Operator): String? = (operator as? Operator.Member)?.userId
}
