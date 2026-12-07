package com.estacionamiento.domain.sync

import com.estacionamiento.domain.model.SyncOperationType

/**
 * Tipos de operación que el servidor sabe recibir. Un tipo que el servidor no
 * acepta queda guardado en el teléfono (PENDING) en vez de enviarse, porque
 * enviarlo lo haría quedar como REJECTED para siempre.
 */
object SyncCompatibility {
    /** Lo que aceptaba `ingest_operations` antes de la migración 20261022000100. */
    val SERVER_V1: Set<SyncOperationType> = setOf(
        SyncOperationType.STAY_ENTRY_REGISTERED,
        SyncOperationType.STAY_CLOSED,
        SyncOperationType.PAYMENT_REGISTERED,
        SyncOperationType.STAY_VOIDED,
        SyncOperationType.STAY_PLATE_CORRECTED,
    )

    /** Lo que acepta desde la migración 20261022000100 (aplicada en dev el 22-10-2026). */
    val SERVER_V2: Set<SyncOperationType> = SERVER_V1 + setOf(
        SyncOperationType.PAYMENT_VOIDED,
        SyncOperationType.SHIFT_OPENED,
        SyncOperationType.SHIFT_CLOSED,
        SyncOperationType.CASH_MOVEMENT_REGISTERED,
        SyncOperationType.SPECIAL_TICKET_ISSUED,
        SyncOperationType.SPECIAL_TICKET_VOIDED,
    )

    /**
     * Lo que acepta desde la migración 20261022000200 (uso de tickets especiales),
     * aplicada en dev el 22-10-2026 (versión remota 20261022014222). Los usos que
     * esperaban en la cola salen en su orden, una sola vez.
     */
    val SERVER_V3: Set<SyncOperationType> = SyncOperationType.entries.toSet()

    /** Conjunto vigente en esta versión de la app. */
    val sendable: Set<SyncOperationType> = SERVER_V3

    /**
     * El servidor acepta movimientos de caja de tipo EXPENSE (gasto) desde la migración P17
     * (supabase/migrations/20261028000400_retiros_y_gastos.sql), aplicada y verificada en dev
     * el 28-10-2026. Antes de eso la app no dejaba registrar gastos: el servidor los habría
     * rechazado para siempre.
     */
    const val acceptsCashExpenses: Boolean = true
}
