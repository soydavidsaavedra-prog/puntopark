/** Validación de las acciones del panel antes de llamar a las funciones del servidor. */
import { formatClp } from "@/lib/format";
import { OWNER_ONLY_REQUEST_TYPES } from "@/lib/labels";
export interface ActionState {
  ok: boolean;
  message: string | null;
}

export const IDLE: ActionState = { ok: false, message: null };

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export type Parsed<T> = { ok: true; value: T } | { ok: false; error: string };

export function parseDecision(form: FormData): Parsed<{ id: string; decision: "AUTHORIZED" | "REJECTED"; note: string | null }> {
  const id = String(form.get("id") ?? "");
  const decision = String(form.get("decision") ?? "");
  const note = String(form.get("note") ?? "").trim();
  if (!UUID.test(id)) return { ok: false, error: "Solicitud no válida." };
  if (decision !== "AUTHORIZED" && decision !== "REJECTED") return { ok: false, error: "Decisión no válida." };
  if (note.length > 500) return { ok: false, error: "La nota admite hasta 500 caracteres." };
  return { ok: true, value: { id, decision, note: note || null } };
}

export function parseResolution(form: FormData): Parsed<{ id: string; resolution: string }> {
  const id = String(form.get("id") ?? "");
  const resolution = String(form.get("note") ?? "").trim();
  if (!UUID.test(id)) return { ok: false, error: "Incidencia no válida." };
  // Mismo mínimo que resolve_incident en el servidor.
  if (resolution.length < 3) return { ok: false, error: "Escribe cómo se resolvió (al menos 3 caracteres)." };
  if (resolution.length > 1000) return { ok: false, error: "La resolución admite hasta 1000 caracteres." };
  return { ok: true, value: { id, resolution } };
}

/** ¿Puede este rol decidir este tipo? Solo para mostrar u ocultar botones: decide el servidor. */
/**
 * Vence a las 24 horas (hora del servidor): la pendiente desde que se pidió y la autorizada sin
 * usar desde que se autorizó. Solo esas dos muestran su vencimiento.
 */
export function showsDeadline(status: string, expiresAt: string | null | undefined): expiresAt is string {
  return (status === "PENDING_AUTHORIZATION" || status === "AUTHORIZED") && !!expiresAt;
}

export function mayDecide(
  role: string,
  userId: string,
  request: { request_type: string; requested_by: string; status: string },
  supervisorTypes: ReadonlySet<string>,
): { ok: true } | { ok: false; reason: string } {
  if (request.status === "EXPIRED") return { ok: false, reason: "Venció sin decisión: el teléfono tiene que pedirla de nuevo." };
  if (request.status !== "PENDING_AUTHORIZATION") return { ok: false, reason: "Ya fue decidida." };
  // El dueño decide todo, también lo que pidió él mismo (acceso total).
  if (role === "OWNER") return { ok: true };
  if (request.requested_by === userId) return { ok: false, reason: "Es tu propia solicitud: la decide otra persona o el dueño." };
  if (role === "SUPERVISOR" && supervisorTypes.has(request.request_type) && !OWNER_ONLY_REQUEST_TYPES.includes(request.request_type)) {
    return { ok: true };
  }
  return { ok: false, reason: "Este tipo lo decide solo el dueño." };
}

/** Revisión de un retiro o gasto en revisión: [id] es el de la revisión (idempotencia), [movement] el del movimiento. */
export function parseMovementReview(form: FormData): Parsed<{ id: string; movement: string; decision: "APPROVED" | "REJECTED"; note: string }> {
  const id = String(form.get("id") ?? "");
  const movement = String(form.get("movement") ?? "");
  const decision = String(form.get("decision") ?? "");
  const note = String(form.get("note") ?? "").trim();
  if (!UUID.test(id) || !UUID.test(movement)) return { ok: false, error: "Movimiento no válido." };
  if (decision !== "APPROVED" && decision !== "REJECTED") return { ok: false, error: "Decisión no válida." };
  // Mismos límites que review_cash_movement en el servidor.
  if (note.length < 3) return { ok: false, error: "Escribe el motivo de la decisión (al menos 3 caracteres)." };
  if (note.length > 500) return { ok: false, error: "La nota admite hasta 500 caracteres." };
  return { ok: true, value: { id, movement, decision, note } };
}

/** Conciliación de un pago electrónico: [id] es el de la conciliación (idempotencia), [payment] el del pago. */
export function parseReconciliation(form: FormData): Parsed<{ id: string; payment: string; result: "RECEIVED" | "NOT_RECEIVED"; note: string }> {
  const id = String(form.get("id") ?? "");
  const payment = String(form.get("payment") ?? "");
  const result = String(form.get("result") ?? "");
  const note = String(form.get("note") ?? "").trim();
  if (!UUID.test(id) || !UUID.test(payment)) return { ok: false, error: "Pago no válido." };
  if (result !== "RECEIVED" && result !== "NOT_RECEIVED") return { ok: false, error: "Resultado no válido." };
  // Mismos límites que reconcile_payment en el servidor.
  if (note.length < 3) return { ok: false, error: "Escribe cómo lo comprobaste (al menos 3 caracteres)." };
  if (note.length > 500) return { ok: false, error: "La nota admite hasta 500 caracteres." };
  return { ok: true, value: { id, payment, result, note } };
}

const STAFF = new Set(["OWNER", "SUPERVISOR"]);

/** ¿Mostrar «Aprobar / No aprobar»? Solo para la pantalla: decide review_cash_movement. */
export function mayReviewMovement(
  role: string,
  userId: string,
  movement: { user_id: string | null; submitted_by: string },
  state: { flagged: boolean; reviewed: boolean },
): { ok: true } | { ok: false; reason: string } {
  if (!state.flagged) return { ok: false, reason: "No está en revisión." };
  if (state.reviewed) return { ok: false, reason: "Ya fue revisado." };
  if (!STAFF.has(role)) return { ok: false, reason: "Lo revisa la supervisora o el dueño." };
  // El dueño revisa también lo suyo (acceso total); la supervisora, no.
  if (role !== "OWNER" && (movement.submitted_by === userId || movement.user_id === userId))
    return { ok: false, reason: "Es tu propio movimiento: lo revisa otra persona o el dueño." };
  return { ok: true };
}

/** Qué conciliaciones se pueden registrar ahora. Solo para la pantalla: decide reconcile_payment. */
export function mayReconcile(
  role: string,
  userId: string,
  payment: { status: string; verification: string; user_id: string | null },
  done: readonly { result: string }[],
): { ok: true; results: ("RECEIVED" | "NOT_RECEIVED")[] } | { ok: false; reason: string } {
  if (payment.status !== "CONFIRMED" || payment.verification !== "DECLARED_UNVERIFIED") return { ok: false, reason: "No es un pago electrónico por conciliar." };
  if (done.some((d) => d.result === "RECEIVED")) return { ok: false, reason: "Ya conciliado como recibido." };
  if (!STAFF.has(role)) return { ok: false, reason: "Lo concilia la supervisora o el dueño." };
  // El dueño concilia también sus cobros (acceso total); la supervisora, no.
  if (role !== "OWNER" && payment.user_id === userId) return { ok: false, reason: "Es tu propio cobro: lo concilia otra persona o el dueño." };
  // Después de «no recibido» solo cabe «recibido» (el dinero llegó tarde).
  return { ok: true, results: done.some((d) => d.result === "NOT_RECEIVED") ? ["RECEIVED"] : ["RECEIVED", "NOT_RECEIVED"] };
}

/** Confirmación de que el dinero de un retiro o gasto aprobado salió: [id] es el de la ejecución (idempotencia). */
export function parseExecution(form: FormData): Parsed<{ id: string; movement: string; note: string }> {
  const id = String(form.get("id") ?? "");
  const movement = String(form.get("movement") ?? "");
  const note = String(form.get("note") ?? "").trim();
  if (!UUID.test(id) || !UUID.test(movement)) return { ok: false, error: "Movimiento no válido." };
  // Mismos límites que confirm_cash_movement_execution en el servidor.
  if (note.length < 3) return { ok: false, error: "Escribe cómo se comprobó la salida del dinero (al menos 3 caracteres)." };
  if (note.length > 500) return { ok: false, error: "La nota admite hasta 500 caracteres." };
  return { ok: true, value: { id, movement, note } };
}

/** ¿Mostrar «Confirmar ejecución»? Solo para la pantalla: decide confirm_cash_movement_execution. */
export function mayConfirmExecution(
  role: string,
  userId: string,
  movement: { user_id: string | null; submitted_by: string },
  state: string,
): { ok: true } | { ok: false; reason: string } {
  if (state !== "APPROVED_PENDING_EXECUTION") return { ok: false, reason: "No hay una salida autorizada por confirmar." };
  if (!STAFF.has(role)) return { ok: false, reason: "La confirma la supervisora o el dueño." };
  // El dueño confirma también lo suyo (acceso total); la supervisora, no.
  if (role !== "OWNER" && (movement.submitted_by === userId || movement.user_id === userId))
    return { ok: false, reason: "Es tu propio movimiento: lo confirma otra persona o el dueño." };
  return { ok: true };
}

/**
 * ¿Mostrar «Resolver»? Solo para la pantalla: decide resolve_incident. Con P19 la supervisora
 * no resuelve una incidencia sobre su propia operación o cobro; el dueño resuelve todo.
 */
export function mayResolve(
  role: string,
  userId: string,
  incident: { status: string; operation: { submitted_by: string; actor_user_id: string | null } | null; payment: { user_id: string | null } | null },
): { ok: true } | { ok: false; reason: string } {
  if (incident.status !== "OPEN") return { ok: false, reason: "Ya fue resuelta." };
  if (!STAFF.has(role)) return { ok: false, reason: "La resuelve la supervisora o el dueño." };
  if (role === "OWNER") return { ok: true };
  const op = incident.operation;
  if (op && (op.submitted_by === userId || op.actor_user_id === userId)) return { ok: false, reason: "Trata de algo tuyo: la resuelve otra persona o el dueño." };
  if (incident.payment?.user_id === userId) return { ok: false, reason: "Trata de un cobro tuyo: la resuelve otra persona o el dueño." };
  return { ok: true };
}

/** Habilitación de un nuevo intento de cobro: [id] es el de la habilitación (idempotencia). */
export function parseRetry(form: FormData): Parsed<{ id: string; payment: string; note: string }> {
  const id = String(form.get("id") ?? "");
  const payment = String(form.get("payment") ?? "");
  const note = String(form.get("note") ?? "").trim();
  if (!UUID.test(id) || !UUID.test(payment)) return { ok: false, error: "Pago no válido." };
  // Mismos límites que authorize_payment_retry en el servidor.
  if (note.length < 3) return { ok: false, error: "Escribe el motivo (al menos 3 caracteres)." };
  if (note.length > 500) return { ok: false, error: "La nota admite hasta 500 caracteres." };
  return { ok: true, value: { id, payment, note } };
}

/**
 * ¿Mostrar «Habilitar nuevo cobro»? Solo para la pantalla: decide authorize_payment_retry.
 * Solo tras «no recibido», nunca si después se recibió, una sola vez.
 */
export function mayAuthorizeRetry(
  role: string,
  userId: string,
  payment: { user_id: string | null },
  done: readonly { result: string }[],
  authorized: boolean,
): { ok: true } | { ok: false; reason: string } {
  if (!done.some((d) => d.result === "NOT_RECEIVED")) return { ok: false, reason: "Solo tras confirmar que no se recibió." };
  if (done.some((d) => d.result === "RECEIVED")) return { ok: false, reason: "El pago se recibió: no se cobra de nuevo." };
  if (authorized) return { ok: false, reason: "El nuevo cobro ya fue habilitado." };
  if (!STAFF.has(role)) return { ok: false, reason: "Lo habilita la supervisora o el dueño." };
  if (role !== "OWNER" && payment.user_id === userId) return { ok: false, reason: "Es tu propio cobro: lo habilita otra persona o el dueño." };
  return { ok: true };
}

/** Regla de autorización desde el panel (solo dueño): tipo conocido y sí/no. */
export function parseRule(form: FormData, types: readonly string[]): Parsed<{ type: string; supervisorMayDecide: boolean }> {
  const type = String(form.get("type") ?? "");
  const value = String(form.get("supervisor") ?? "");
  if (!types.includes(type)) return { ok: false, error: "Tipo de solicitud no válido." };
  if (value !== "true" && value !== "false") return { ok: false, error: "Valor no válido." };
  if (value === "true" && OWNER_ONLY_REQUEST_TYPES.includes(type)) {
    return { ok: false, error: "La salida con saldo la autoriza solo el dueño." };
  }
  return { ok: true, value: { type, supervisorMayDecide: value === "true" } };
}

/** Lo exacto que pide una solicitud, para decidir con el dato a la vista; null si no hay nada que agregar. */
export function requestDetail(type: string, payload: Record<string, unknown> | null | undefined): string | null {
  if (!payload) return null;
  if (type === "STAY_PLATE_CORRECTION" && typeof payload.plateAfter === "string") return `Patente nueva: ${payload.plateAfter}`;
  if (type === "EXIT_WITH_BALANCE") {
    const max = Number(payload.maxBalanceClp);
    if (Number.isSafeInteger(max) && max > 0) return `Saldo máximo: ${formatClp(max)}`;
  }
  return null;
}
