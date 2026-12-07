/** Textos en español de los estados y tipos que guarda el servidor (ver supabase/migrations). */
type Tone = "ok" | "warn" | "bad" | "info" | "neutral";

export interface Label {
  text: string;
  tone: Tone;
}

function lookup(map: Record<string, Label>, value: string | null | undefined): Label {
  return (value && map[value]) || { text: value ?? "—", tone: "neutral" };
}

const STAY_STATUS: Record<string, Label> = {
  ACTIVE: { text: "Dentro", tone: "info" },
  CLOSED: { text: "Salió", tone: "ok" },
  VOIDED: { text: "Anulada", tone: "bad" },
};
export const stayStatus = (v: string | null | undefined) => lookup(STAY_STATUS, v);

const STAY_TYPE: Record<string, Label> = {
  NORMAL: { text: "Normal", tone: "neutral" },
  AGREEMENT: { text: "Convenio", tone: "info" },
  SPECIAL_TICKET: { text: "Ticket especial", tone: "info" },
};
export const stayType = (v: string | null | undefined) => lookup(STAY_TYPE, v);

const PAYMENT_STATUS: Record<string, Label> = {
  CONFIRMED: { text: "Vigente", tone: "ok" },
  VOIDED: { text: "Anulado", tone: "bad" },
};
export const paymentStatus = (v: string | null | undefined) => lookup(PAYMENT_STATUS, v);

const VERIFICATION: Record<string, Label> = {
  CASH_RECEIVED: { text: "Efectivo recibido", tone: "ok" },
  DECLARED_UNVERIFIED: { text: "Se cuadra en el cierre de caja", tone: "neutral" },
  VERIFIED: { text: "Verificado", tone: "ok" },
  DISCREPANT: { text: "Con diferencia", tone: "bad" },
  UNCLASSIFIED: { text: "Sin clasificar", tone: "warn" },
};
export const verification = (v: string | null | undefined) => lookup(VERIFICATION, v);

const METHOD_KIND: Record<string, Label> = {
  CASH: { text: "Efectivo", tone: "neutral" },
  ELECTRONIC: { text: "Electrónico", tone: "neutral" },
  UNSPECIFIED: { text: "Sin clasificar", tone: "warn" },
};
export const methodKind = (v: string | null | undefined) => lookup(METHOD_KIND, v);

const SHIFT_STATUS: Record<string, Label> = {
  OPEN: { text: "Abierta", tone: "info" },
  CLOSED: { text: "Cerrada", tone: "ok" },
};
export const shiftStatus = (v: string | null | undefined) => lookup(SHIFT_STATUS, v);

const CASH_MOVEMENT: Record<string, Label> = {
  DEPOSIT: { text: "Ingreso", tone: "ok" },
  WITHDRAWAL: { text: "Retiro", tone: "warn" },
  ADJUSTMENT: { text: "Ajuste", tone: "neutral" },
  EXPENSE: { text: "Gasto", tone: "warn" },
};
export const cashMovement = (v: string | null | undefined) => lookup(CASH_MOVEMENT, v);

const REQUEST_TYPE: Record<string, Label> = {
  STAY_VOID: { text: "Anular estadía", tone: "neutral" },
  STAY_PLATE_CORRECTION: { text: "Corregir patente", tone: "neutral" },
  PAYMENT_VOID: { text: "Anular pago", tone: "neutral" },
  EXIT_WITH_BALANCE: { text: "Salida con saldo", tone: "neutral" },
};
export const requestType = (v: string | null | undefined) => lookup(REQUEST_TYPE, v);
export const REQUEST_TYPES = Object.keys(REQUEST_TYPE);
/** Tipos que decide solo el dueño, sin regla que lo delegue (P21: la salida con saldo, por ahora). */
export const OWNER_ONLY_REQUEST_TYPES: readonly string[] = ["EXIT_WITH_BALANCE"];

const REQUEST_STATUS: Record<string, Label> = {
  PENDING_AUTHORIZATION: { text: "Pendiente", tone: "warn" },
  AUTHORIZED: { text: "Autorizada, sin aplicar", tone: "info" },
  APPLIED: { text: "Aplicada en el teléfono", tone: "ok" },
  REJECTED: { text: "Rechazada", tone: "bad" },
  EXPIRED: { text: "Vencida", tone: "neutral" },
  CANCELLED: { text: "Cancelada", tone: "neutral" },
};
export const requestStatus = (v: string | null | undefined) => lookup(REQUEST_STATUS, v);

const VOID_AUTH: Record<string, Label> = {
  ...REQUEST_STATUS,
  NOT_REQUIRED: { text: "No requiere", tone: "neutral" },
  REQUIRED_NOT_REQUESTED: { text: "Requería y no se pidió", tone: "bad" },
  REQUESTED_LOCAL: { text: "Pedida en el teléfono", tone: "warn" },
};
export const authorizationStatus = (v: string | null | undefined) => lookup(VOID_AUTH, v);

const INCIDENT_TYPE: Record<string, string> = {
  DUPLICATE_PUBLIC_CODE: "Código de ticket repetido",
  DUPLICATE_ACTIVE_PLATE: "Patente dentro dos veces",
  POSSIBLE_DOUBLE_CHARGE: "Posible cobro doble",
  DOUBLE_CLOSE: "Salida registrada dos veces",
  CLOSE_AFTER_VOID: "Salida de una estadía anulada",
  UNAUTHORIZED_VOID: "Anulación sin autorización",
  UNAUTHORIZED_PLATE_CORRECTION: "Corrección de patente sin autorización",
  PLATE_CORRECTION_MISMATCH: "Corrección de patente no coincide",
  PAYMENT_ON_VOIDED_STAY: "Pago sobre estadía anulada",
  MANUAL: "Manual",
  UNAUTHORIZED_PAYMENT_VOID: "Anulación de pago sin autorización",
  UNAUTHORIZED_SPECIAL_TICKET_VOID: "Anulación de ticket especial sin autorización",
  SHIFT_OVERLAP: "Cajas superpuestas",
  SPECIAL_TICKET_USED_AFTER_VOID: "Ticket especial usado después de anulado",
  SPECIAL_TICKET_OVERUSED: "Ticket especial usado más veces de lo permitido",
  UNAUTHORIZED_SHIFT_CLOSE: "Cierre de caja sin rol de supervisión",
  UNAUTHORIZED_CASH_WITHDRAWAL: "Retiro de caja sin rol de supervisión",
  UNAUTHORIZED_CASH_EXPENSE: "Gasto de caja sin rol de supervisión",
  ELECTRONIC_PAYMENT_NOT_RECEIVED: "Pago electrónico no recibido",
};
export const incidentType = (v: string | null | undefined) => (v && INCIDENT_TYPE[v]) || v || "—";

const INCIDENT_STATUS: Record<string, Label> = {
  OPEN: { text: "Abierta", tone: "warn" },
  RESOLVED: { text: "Resuelta", tone: "ok" },
};
export const incidentStatus = (v: string | null | undefined) => lookup(INCIDENT_STATUS, v);

const MOVEMENT_REVIEW: Record<string, Label> = {
  APPROVED: { text: "Aprobado", tone: "ok" },
  REJECTED: { text: "No aprobado", tone: "bad" },
};
export const movementReview = (v: string | null | undefined) => lookup(MOVEMENT_REVIEW, v);

/** Estado de un movimiento según el servidor (P19): solo lo confirmado cuenta en el efectivo. */
const MOVE_STATE: Record<string, Label> = {
  CONFIRMED: { text: "Confirmado", tone: "ok" },
  PENDING_REVIEW: { text: "En revisión", tone: "warn" },
  APPROVED_PENDING_EXECUTION: { text: "Autorizado, sin ejecutar", tone: "warn" },
  REJECTED: { text: "No aprobado", tone: "bad" },
};
export const moveState = (v: string | null | undefined) => lookup(MOVE_STATE, v);

const RECONCILIATION: Record<string, Label> = {
  RECEIVED: { text: "Recibido", tone: "ok" },
  NOT_RECEIVED: { text: "No recibido", tone: "bad" },
};
export const reconciliation = (v: string | null | undefined) => lookup(RECONCILIATION, v);

const OPERATION_RESULT: Record<string, Label> = {
  ACCEPTED: { text: "Aceptada", tone: "ok" },
  CONFLICT: { text: "Conflicto", tone: "warn" },
  REJECTED: { text: "Rechazada", tone: "bad" },
};
export const operationResult = (v: string | null | undefined) => lookup(OPERATION_RESULT, v);

const OPERATION_TYPE: Record<string, string> = {
  STAY_ENTRY_REGISTERED: "Entrada",
  STAY_CLOSED: "Salida",
  PAYMENT_REGISTERED: "Pago",
  STAY_VOIDED: "Anulación de estadía",
  STAY_PLATE_CORRECTED: "Corrección de patente",
  PAYMENT_VOIDED: "Anulación de pago",
  SHIFT_OPENED: "Apertura de caja",
  SHIFT_CLOSED: "Cierre de caja",
  CASH_MOVEMENT_REGISTERED: "Movimiento de caja",
  SPECIAL_TICKET_ISSUED: "Ticket especial emitido",
  SPECIAL_TICKET_VOIDED: "Ticket especial anulado",
};
export const operationType = (v: string | null | undefined) => (v && OPERATION_TYPE[v]) || v || "—";

const TARIFF_MODE: Record<string, string> = { PER_MINUTE: "por minuto", PER_BLOCK: "por bloque", FLAT: "monto fijo" };
export const tariffMode = (v: string | null | undefined) => (v && TARIFF_MODE[v]) || v || "—";

const GRACE_MODE: Record<string, string> = {
  FREE_WITHIN_THEN_FULL: "gratis dentro de la gracia; después se cobra todo",
  ALWAYS_DEDUCTED: "siempre se descuenta",
};
export const graceMode = (v: string | null | undefined) => (v && GRACE_MODE[v]) || v || "—";
