package com.estacionamiento.domain.model

/**
 * Enumeraciones persistidas por nombre en la base de datos. No renombrar
 * valores existentes: hacerlo invalidaría registros históricos.
 */

enum class StayStatus { ACTIVE, CLOSED, VOIDED }

enum class StayType { NORMAL, AGREEMENT, SPECIAL_TICKET }

/**
 * Estado del ticket impreso. [SENT_UNCONFIRMED] significa que la pila Bluetooth
 * aceptó los bytes: NO confirma que el papel haya salido. Solo el operador
 * puede pasar a [CONFIRMED].
 */
enum class PrintStatus(val label: String) {
    PENDING("Pendiente de impresión"),
    SENDING("Enviando"),
    SENT_UNCONFIRMED("Enviado a la impresora"),
    CONFIRMED("Confirmado por el operador"),
    ERROR("Error de envío"),
    CANCELLED("Cancelado"),
}

/**
 * Vigencia del registro de pago: [CONFIRMED] = registro vigente, [VOIDED] =
 * anulado. No dice nada de si el dinero se verificó: eso es [PaymentVerification].
 * El nombre CONFIRMED se conserva porque está persistido.
 */
enum class PaymentStatus { CONFIRMED, VOIDED }

enum class PrintDocumentType { ENTRY_TICKET, EXIT_RECEIPT, TEST_PAGE }

/** Modalidad de cobro de una tarifa. */
enum class TariffMode {
    /** Precio por minuto (unidad de 1 minuto). */
    PER_MINUTE,

    /** Precio por bloque de N minutos, cobrado por fracciones de M minutos. */
    PER_BLOCK,

    /** Importe fijo por estancia, independiente del tiempo. */
    FLAT,
}

/**
 * Modalidad de cobro rápida a la que corresponde una tarifa (los botones del ingreso).
 * Una tarifa sin modalidad sigue funcionando como antes y se elige a mano.
 */
enum class TariffQuickMode {
    /** Tarifa general, para cualquier vehículo. */
    GENERAL,

    /** Tarifa de camión, asociada a ese tipo de vehículo. */
    TRUCK,

    /** Ticket diario: precio fijo por las primeras 24 h desde el ingreso. */
    DAILY,
}

/** Cómo se trata el tiempo de cortesía cuando se supera. */
enum class GraceMode {
    /** Dentro de la cortesía no se cobra; al superarla se cobra todo el tiempo desde la entrada. */
    FREE_WITHIN_THEN_FULL,

    /** La cortesía se descuenta siempre del tiempo cobrable. */
    ALWAYS_DEDUCTED,
}

/** Dirección de redondeo del importe final a un múltiplo configurado. */
enum class AmountRounding { UP, HALF_UP, DOWN }

enum class AgreementKind {
    /** Descuento porcentual sobre el importe calculado (en puntos básicos: 10000 = 100 %). */
    PERCENT_DISCOUNT,

    /** Descuento de un importe fijo, sin bajar de cero. */
    FIXED_DISCOUNT,

    /** Minutos gratuitos descontados del tiempo cobrable. */
    FREE_MINUTES,

    /** Se cobra con otra tarifa acordada. */
    AGREED_TARIFF,
}

enum class OperationType {
    SETUP_COMPLETED,
    STAY_CREATED,
    STAY_CORRECTED,
    STAY_CLOSED,
    STAY_VOIDED,
    PAYMENT_REGISTERED,
    PAYMENT_VOIDED,
    TICKET_PRINT_REQUESTED,
    TICKET_REPRINTED,
    TICKET_PRINT_CONFIRMED,
    TARIFF_CREATED,
    TARIFF_UPDATED,
    TARIFF_STATUS_CHANGED,
    AGREEMENT_CHANGED,
    SPECIAL_TICKET_CHANGED,
    SETTINGS_CHANGED,
    BACKUP_CREATED,
    BACKUP_RESTORED,
    VEHICLE_TYPE_CHANGED,
    SPECIAL_TICKET_ISSUED,
    SPECIAL_TICKET_VOIDED,
    SPECIAL_TICKET_USED,
    AGREEMENT_APPLIED,
    SHIFT_OPENED,
    SHIFT_CLOSED,
    CASH_MOVEMENT,
    REPORT_EXPORTED,
    CONFIG_DOWNLOADED,
    TEAM_CHANGED,
    OPERATOR_CHANGED,

    /** Una solicitud de autorización venció (24 h sin decidir, o autorizada y sin usar). */
    AUTHORIZATION_EXPIRED,

    /** Se intentó usar una autorización vencida: no se usó. */
    AUTHORIZATION_EXPIRED_USE,
}

/** Modalidad de un ticket especial. Las reglas detalladas se definen en la Fase 4. */
enum class SpecialTicketMode {
    /** Precio fijo por la estancia, con duración máxima opcional. */
    FLAT_PRICE,

    /** Sin cargo (p. ej. cortesía autorizada), con duración máxima opcional. */
    FREE,

    /** Descuento porcentual sobre la tarifa del vehículo (en puntos básicos: 10000 = 100 %). */
    PERCENT_DISCOUNT,
}

/** Estado de un ticket especial emitido (el talón con código `ESP1:`). */
enum class SpecialTicketIssueStatus { ACTIVE, EXHAUSTED, EXPIRED, VOIDED }

/** De dónde salió el precio de una estancia. Prioridad: ticket especial > convenio > tarifa. */
enum class PricingSource { TARIFF, AGREEMENT, SPECIAL_TICKET }

/** Estado de un turno de caja. Un turno cerrado no se modifica. */
enum class ShiftStatus { OPEN, CLOSED }

/** Movimiento manual de caja dentro de un turno. */
enum class CashMovementType {
    /** Ingreso de efectivo (p. ej. sencillo). */
    DEPOSIT,

    /** Retiro de efectivo (p. ej. depósito al banco). */
    WITHDRAWAL,

    /** Ajuste con motivo, positivo o negativo. */
    ADJUSTMENT,

    /**
     * Gasto pagado con el efectivo del cajón (p. ej. artículos de aseo). Sale de la caja
     * como un retiro, pero se suma aparte: no es dinero que se lleva el negocio.
     */
    EXPENSE,
}

/**
 * Estado de envío de una operación de la cola de sincronización. Es
 * independiente del estado operativo de la estancia ([StayStatus]) y del cobro.
 * Las transiciones válidas están en [com.estacionamiento.domain.sync.SyncTransitions]:
 * [SYNCED] solo se alcanza con un acuse del servidor para esa misma operación.
 */
enum class SyncState {
    /** Guardada en el teléfono y en cola; aún no enviada o se reintentará. */
    PENDING,

    /** Envío en curso. Si la app muere aquí, al reiniciar vuelve a [PENDING]. */
    SENDING,

    /** El servidor confirmó que la tiene (aceptada o ya existente). */
    SYNCED,

    /** El servidor la rechazó por validación; requiere revisión humana. */
    REJECTED,

    /** El servidor la aceptó pero la marcó en conflicto (p. ej. cobro doble entre teléfonos). */
    CONFLICT,
}

/** Qué ocurrió, tal como se enviará al servidor. No renombrar: se persiste. */
enum class SyncOperationType {
    STAY_ENTRY_REGISTERED,
    STAY_CLOSED,
    PAYMENT_REGISTERED,
    STAY_VOIDED,
    STAY_PLATE_CORRECTED,
    // Fase 7. El servidor las acepta desde la migración 20261022000100.
    PAYMENT_VOIDED,
    SHIFT_OPENED,
    SHIFT_CLOSED,
    CASH_MOVEMENT_REGISTERED,
    SPECIAL_TICKET_ISSUED,
    SPECIAL_TICKET_VOIDED,
    // v3. El servidor lo acepta desde la migración 20261022000200 (pendiente de aplicar).
    SPECIAL_TICKET_USED,
}

/** Tipo de registro al que se refiere una operación. */
enum class SyncEntityType { STAY, PAYMENT, SHIFT, CASH_MOVEMENT, SPECIAL_TICKET }

/**
 * Estado de autorización de una acción sensible. Las decisiones
 * ([AUTHORIZED], [REJECTED]) solo pueden venir del servidor, nunca se
 * simulan en el teléfono. Aún no hay solicitudes de autorización: hoy las
 * acciones sensibles quedan como [REQUIRED_NOT_REQUESTED].
 */
enum class AuthorizationStatus {
    /** La acción no necesita autorización. */
    NOT_REQUIRED,

    /** Se ejecutó con el régimen actual, sin solicitud de autorización (antes de que exista ese flujo). */
    REQUIRED_NOT_REQUESTED,
    REQUESTED_LOCAL,
    PENDING_AUTHORIZATION,
    AUTHORIZED,
    REJECTED,
    EXPIRED,
    CANCELLED,
}

/** Naturaleza de un método de pago. Sin clasificar hasta que el dueño la defina. */
enum class PaymentMethodKind { CASH, ELECTRONIC, UNSPECIFIED }

/**
 * Qué se sabe del dinero de un pago, separado de [PaymentStatus] (que solo
 * indica si el registro está vigente o anulado).
 */
enum class PaymentVerification {
    /** Efectivo recibido por el empleado. */
    CASH_RECEIVED,

    /** Pago electrónico declarado (p. ej. con referencia), sin verificación real. */
    DECLARED_UNVERIFIED,

    /** Verificado contra una fuente real (banco, terminal). Hoy no existe ninguna. */
    VERIFIED,

    /** La verificación encontró una diferencia. */
    DISCREPANT,

    /** Método sin clasificar o pago anterior a esta distinción: no se afirma nada. */
    UNCLASSIFIED,
}

/** Estado del cobro de una estancia, derivado de sus importes (ver [com.estacionamiento.domain.sync.ChargeStatusRules]). */
enum class ChargeStatus {
    /** Estancia activa: aún no hay importe calculado. */
    NOT_CALCULATED,
    NO_CHARGE,
    PAID,
    PARTIALLY_PAID,
    VOIDED,
}
