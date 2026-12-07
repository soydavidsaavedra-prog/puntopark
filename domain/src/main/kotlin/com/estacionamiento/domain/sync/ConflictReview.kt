package com.estacionamiento.domain.sync

import com.estacionamiento.domain.model.SyncOperationType

/**
 * Motivos que el servidor devuelve en `note` cuando una operación queda en CONFLICT o
 * REJECTED, en palabras para quien usa el teléfono. Un motivo desconocido se muestra tal cual.
 */
object ServerNotes {
    private val texts = mapOf(
        "retiro_sin_permiso" to "Retiro registrado sin permiso de supervisión: queda en revisión",
        "gasto_sin_permiso" to "Gasto registrado sin permiso de supervisión: queda en revisión",
        "cierre_de_caja_sin_permiso" to "Cierre de caja hecho sin permiso de supervisión",
        "accion_sensible_sin_autorizacion" to "Acción que requiere autorización y se hizo sin ella",
        "accion_sensible_no_autorizada" to "La autorización no corresponde a esta acción",
        "autorizacion_inexistente" to "La autorización indicada no existe en el servidor",
        "autorizacion_vencida" to "La autorización venció (24 horas): hay que pedir una nueva",
        "salida_con_saldo_sin_autorizacion" to "Salida con saldo sin autorización del dueño: queda en revisión",
        "salida_con_saldo_sin_autorizacion: autorizacion_vencida" to
            "Salida con saldo con una autorización vencida: queda en revisión",
        "posible_cobro_doble" to "Posible cobro doble del mismo ticket",
        "cobro_con_pago_en_investigacion" to "No se cobra de nuevo: un pago de este ticket está en investigación",
        "cobro_en_investigacion" to "El cobro está en investigación (no recibido): no se anula",
        "cobro_con_pago_recibido" to "No se cobra de nuevo: el pago de este ticket se recibió",
        "reintento_ya_usado" to "No se cobra de nuevo: el nuevo intento habilitado ya se usó",
        "patente_ya_activa" to "La patente ya tenía una estadía abierta",
        "patente_anterior_no_coincide" to "La patente anterior no coincide con la del servidor",
        "codigo_publico_repetido_en_otro_telefono" to "El código del ticket ya existe en otro teléfono",
        "codigo_de_ticket_repetido" to "Código de ticket especial repetido",
        "codigo_de_ticket_repetido_en_otro_registro" to "Código de ticket especial repetido en otro registro",
        "cierre_de_estancia_anulada" to "Se cerró una estadía que estaba anulada",
        "cobro_de_estancia_anulada" to "Se cobró una estadía que estaba anulada",
        "estancia_ya_anulada" to "La estadía ya estaba anulada",
        "estancia_ya_cerrada" to "La estadía ya estaba cerrada",
        "estancia_ya_existe" to "La estadía ya existía en el servidor",
        "cobro_ya_anulado" to "El cobro ya estaba anulado",
        "cobro_ya_existe" to "El cobro ya existía en el servidor",
        "cobro_rechazado" to "El cobro fue rechazado antes",
        "ticket_rechazado" to "El ticket especial fue rechazado antes",
        "ticket_ya_anulado" to "El ticket especial ya estaba anulado",
        "ticket_ya_existe" to "El ticket especial ya existía",
        "ticket_desconocido" to "El servidor no conoce ese ticket especial",
        "ticket_de_otro_telefono" to "El ticket especial es de otro teléfono",
        "ticket_ya_usado_en_esta_estancia" to "El ticket especial ya se usó en esta estadía",
        "uso_de_ticket_anulado" to "Se usó un ticket especial anulado",
        "uso_ya_existe" to "El uso del ticket ya estaba registrado",
        "usos_por_encima_del_maximo" to "El ticket especial superó su máximo de usos",
        "turno_anterior_abierto" to "Había otro turno abierto en el servidor",
        "turno_cerrado" to "El turno ya estaba cerrado",
        "turno_ya_cerrado" to "El turno ya estaba cerrado",
        "turno_ya_existe" to "El turno ya existía en el servidor",
        "turno_desconocido" to "El servidor no conoce ese turno",
        "turno_de_otro_telefono" to "El turno es de otro teléfono",
        "movimiento_ya_existe" to "El movimiento de caja ya existía",
        "operacion_previa_rechazada" to "Una operación anterior de la que depende fue rechazada",
        "verificacion_no_permitida" to "Tipo de verificación del pago no permitido",
        "version_de_esquema_no_soportada" to "Versión de datos que el servidor no acepta",
        "tipo_desconocido" to "Tipo de operación que el servidor no conoce",
        "payload_invalido" to "Datos de la operación inválidos",
        "error_de_validacion" to "El servidor no pudo validar la operación",
        "operation_id_reutilizado" to "Identificador de operación repetido con otro contenido",
        "autor_distinto_de_la_sesion" to "La operación es de otra persona que la sesión que la envió",
        "dispositivo_distinto" to "La operación es de otro teléfono",
    )

    fun describe(note: String?): String = note?.let { texts[it] ?: it } ?: "Sin motivo informado"

    /** Qué fue la operación, en pocas palabras. */
    fun operationLabel(type: SyncOperationType): String = when (type) {
        SyncOperationType.STAY_ENTRY_REGISTERED -> "Entrada"
        SyncOperationType.STAY_CLOSED -> "Salida"
        SyncOperationType.PAYMENT_REGISTERED -> "Cobro"
        SyncOperationType.STAY_VOIDED -> "Anulación de ticket"
        SyncOperationType.STAY_PLATE_CORRECTED -> "Corrección de patente"
        SyncOperationType.PAYMENT_VOIDED -> "Anulación de cobro"
        SyncOperationType.SHIFT_OPENED -> "Apertura de turno"
        SyncOperationType.SHIFT_CLOSED -> "Cierre de caja"
        SyncOperationType.CASH_MOVEMENT_REGISTERED -> "Movimiento de caja"
        SyncOperationType.SPECIAL_TICKET_ISSUED -> "Ticket especial"
        SyncOperationType.SPECIAL_TICKET_VOIDED -> "Anulación de ticket especial"
        SyncOperationType.SPECIAL_TICKET_USED -> "Uso de ticket especial"
    }
}

/** Revisión en el servidor de una operación enviada por esta cuenta (`my_operation_reviews`). */
data class OperationReview(
    val operationId: String,
    val result: String,
    val note: String?,
    val incidentType: String?,
    val incidentStatus: String?,
    val reviewDecision: String?,
    /** Motivo de la revisión (P19; null si el servidor aún no lo informa). */
    val reviewNote: String? = null,
    /** Hay ejecución confirmada del retiro o gasto aprobado (P19). */
    val executed: Boolean = false,
    /** Última conciliación de un cobro electrónico: RECEIVED o NOT_RECEIVED (P19). */
    val reconciliationResult: String? = null,
) {
    /**
     * Estado de revisión en una línea. La aprobación, la ejecución y la incidencia son
     * hechos distintos: aprobar no ejecuta y resolver la incidencia no aprueba.
     */
    fun describe(): String {
        val why = reviewNote?.let { ": $it" } ?: ""
        val review = when (reviewDecision) {
            "APPROVED" -> if (executed) "Aprobado y ejecutado$why" else "Aprobado; falta confirmar que el dinero salió$why"
            "REJECTED" -> "No aprobado por supervisión$why"
            else -> null
        }
        val reconciliation = when (reconciliationResult) {
            "NOT_RECEIVED" -> "Pago no recibido: en investigación; no se cobra de nuevo al cliente"
            "RECEIVED" -> "Pago conciliado como recibido"
            else -> null
        }
        val incident = when (incidentStatus) {
            "OPEN" -> "incidencia abierta"
            "RESOLVED" -> "incidencia resuelta"
            else -> null
        }
        return when {
            review != null -> review + (incident?.let { "; $it" } ?: "")
            reconciliation != null -> reconciliation + (incident?.let { "; $it" } ?: "")
            result == "REJECTED" -> "Rechazada por el servidor: no queda en revisión"
            incidentStatus == "RESOLVED" && isCashReview() -> "Incidencia resuelta; el movimiento sigue sin aprobar"
            incidentStatus == "RESOLVED" -> "Incidencia resuelta"
            else -> "Pendiente de revisión"
        }
    }

    private fun isCashReview() = note == "retiro_sin_permiso" || note == "gasto_sin_permiso"
}

/** Lo que se pudo saber de las revisiones. */
sealed interface ReviewLookup {
    data class Found(val byOperation: Map<String, OperationReview>) : ReviewLookup

    /** El servidor aún no ofrece la consulta, no hay sesión o no hay red. */
    data class Unavailable(val reason: String) : ReviewLookup
}

object ReviewWire {
    /** Lee la lista que devuelve `my_operation_reviews`. Una forma inesperada lanza [SyncWireException]. */
    fun decode(json: String): Map<String, OperationReview> {
        val root = MiniJson(json).parseDocument()
        if (root !is List<*>) throw SyncWireException("La respuesta no es una lista")
        return root.associate { item ->
            if (item !is Map<*, *>) throw SyncWireException("Elemento de respuesta no es un objeto")
            fun text(k: String) = when (val v = item[k]) {
                null -> null
                is String -> v
                else -> throw SyncWireException("$k no es texto")
            }
            val id = text("operation_id") ?: throw SyncWireException("Respuesta sin operation_id")
            id to OperationReview(
                operationId = id,
                result = text("result") ?: throw SyncWireException("Respuesta sin result"),
                note = text("note"),
                incidentType = text("incident_type"),
                incidentStatus = text("incident_status"),
                reviewDecision = text("review_decision"),
                reviewNote = text("review_note"),
                executed = text("executed_at") != null,
                reconciliationResult = text("reconciliation_result"),
            )
        }
    }
}
