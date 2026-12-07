package com.estacionamiento.domain.access

/** El turno abierto en este teléfono, visto por las reglas de operación. */
data class OpenShiftRef(val uuid: String, val ownerRef: String?, val ownerName: String?)

/**
 * Flujo obligatorio: identificarse → abrir caja → operar → cerrar. Lo aplican los
 * repositorios antes de guardar, no solo las pantallas. El cierre lo hace la
 * supervisora o el dueño, también el de la caja de un empleado.
 *
 * - Ingresos, cobros y movimientos de caja: solo quien abrió el turno abierto.
 * - Anulaciones y correcciones: quien tenga el permiso, dentro del turno abierto del
 *   teléfono (una supervisora puede anular en el turno de un empleado). Un empleado,
 *   solo en su propio turno.
 * - Sin turno abierto no se hace ninguna operación financiera.
 *
 * Política provisional (ver docs): no existe la reapertura de un turno cerrado.
 */
object OperatingRules {
    /** Operaciones que solo hace quien abrió el turno. */
    val OWN_SHIFT_ONLY = setOf(Permission.REGISTER_ENTRY, Permission.CHECKOUT, Permission.OPERATE_SHIFT)

    const val NO_SHIFT = "Abre la caja (turno) antes de operar."

    fun foreignShift(open: OpenShiftRef) =
        "La caja abierta es de ${open.ownerName?.takeIf { it.isNotBlank() } ?: "otra persona"}. " +
            "Debe cerrarla una supervisora o el dueño antes de que operes."

    /** Mensaje si [operator] no puede hacer [permission] ahora; null si puede. */
    fun denial(operator: Operator, permission: Permission, open: OpenShiftRef?): String? {
        AccessPolicy.denial(operator, permission)?.let { return it }
        val member = operator as Operator.Member
        if (open == null) return NO_SHIFT
        val own = open.ownerRef == member.userId
        val needsOwn = permission in OWN_SHIFT_ONLY || member.role == StaffRole.EMPLOYEE
        return if (needsOwn && !own) foreignShift(open) else null
    }

    /** Puede abrir un turno: con sesión, permiso y sin otro turno abierto. */
    fun openDenial(operator: Operator, open: OpenShiftRef?): String? {
        AccessPolicy.denial(operator, Permission.OPERATE_SHIFT)?.let { return it }
        return if (open != null) "Ya hay un turno abierto en este teléfono" else null
    }

    /** Puede cerrar el turno abierto: supervisora o dueño, el suyo o el de otra persona. */
    fun closeDenial(operator: Operator, open: OpenShiftRef?): String? {
        AccessPolicy.denial(operator, Permission.CLOSE_SHIFT)?.let { return it }
        val member = operator as Operator.Member
        if (open == null) return "No hay un turno abierto"
        if (open.ownerRef == member.userId) return null
        return if (AccessPolicy.allows(member, Permission.CLOSE_OTHERS_SHIFT)) null else AccessPolicy.CLOSE_BY_SUPERVISOR
    }

    /** Puede ver el cierre de [ownerRef]: el propio, o todos con permiso. */
    fun canViewClose(operator: Operator, ownerRef: String?): Boolean = when {
        operator !is Operator.Member -> false
        AccessPolicy.allows(operator, Permission.VIEW_ALL_CLOSES) -> true
        else -> AccessPolicy.allows(operator, Permission.OPERATE_SHIFT) && ownerRef == operator.userId
    }
}
