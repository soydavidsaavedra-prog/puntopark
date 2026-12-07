"use server";

import { revalidatePath } from "next/cache";
import { requireModule } from "@/lib/auth";
import { parseExecution, parseMovementReview, parseReconciliation, parseRetry, type ActionState } from "@/lib/decisions";
import { actionErrorText } from "@/lib/errors";
import { isMissingOnServer } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";

const NOT_YET = "El servidor todavía no tiene esta función.";

/**
 * Aprueba o no un retiro o gasto en revisión con `review_cash_movement` (el servidor exige
 * supervisora o dueño y que no sea su propio movimiento). No resuelve la incidencia.
 */
export async function reviewMovement(_prev: ActionState, form: FormData): Promise<ActionState> {
  await requireModule("pagos");
  const parsed = parseMovementReview(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const supabase = await createClient();
  const { id, movement, decision, note } = parsed.value;
  // El id viene del formulario: un reintento del mismo envío devuelve lo ya guardado.
  const { error } = await supabase.rpc("review_cash_movement", { p_id: id, p_movement_id: movement, p_decision: decision, p_note: note });
  if (isMissingOnServer(error)) return { ok: false, message: NOT_YET };
  if (error) return { ok: false, message: actionErrorText(error, "No se pudo registrar la revisión.") };
  revalidatePath("/pagos");
  return { ok: true, message: decision === "APPROVED" ? "Aprobado." : "Marcado como no aprobado." };
}

/**
 * Confirma que el dinero de un retiro o gasto aprobado salió de la caja, con
 * `confirm_cash_movement_execution` (propuesta P19). Aprobar no basta: hasta esto, el
 * movimiento no descuenta del efectivo confirmado.
 */
export async function confirmExecution(_prev: ActionState, form: FormData): Promise<ActionState> {
  await requireModule("pagos");
  const parsed = parseExecution(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const supabase = await createClient();
  const { id, movement, note } = parsed.value;
  // El id viene del formulario: un reintento del mismo envío devuelve lo ya guardado.
  const { error } = await supabase.rpc("confirm_cash_movement_execution", { p_id: id, p_movement_id: movement, p_note: note });
  if (isMissingOnServer(error)) return { ok: false, message: NOT_YET };
  if (error) return { ok: false, message: actionErrorText(error, "No se pudo confirmar la ejecución.") };
  revalidatePath("/pagos");
  revalidatePath("/turnos");
  return { ok: true, message: "Salida confirmada." };
}

/**
 * Registra si el dinero de un pago electrónico llegó, con `reconcile_payment`. «No recibido»
 * abre una incidencia; el pago y su estado declarado no cambian.
 */
export async function reconcilePayment(_prev: ActionState, form: FormData): Promise<ActionState> {
  await requireModule("pagos");
  const parsed = parseReconciliation(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const supabase = await createClient();
  const { id, payment, result, note } = parsed.value;
  const { error } = await supabase.rpc("reconcile_payment", { p_id: id, p_payment_id: payment, p_result: result, p_note: note });
  if (isMissingOnServer(error)) return { ok: false, message: NOT_YET };
  if (error) return { ok: false, message: actionErrorText(error, "No se pudo registrar la conciliación.") };
  revalidatePath("/pagos");
  revalidatePath("/incidencias");
  return { ok: true, message: result === "RECEIVED" ? "Conciliado como recibido." : "Marcado como no recibido; se abrió una incidencia." };
}

/**
 * Habilita UN nuevo intento de cobro de la estadía de un pago confirmado como no recibido,
 * con `authorize_payment_retry` (propuesta P19). No resuelve la incidencia ni toca el pago.
 */
export async function authorizeRetry(_prev: ActionState, form: FormData): Promise<ActionState> {
  await requireModule("pagos");
  const parsed = parseRetry(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const supabase = await createClient();
  const { id, payment, note } = parsed.value;
  const { error } = await supabase.rpc("authorize_payment_retry", { p_id: id, p_payment_id: payment, p_note: note });
  if (isMissingOnServer(error)) return { ok: false, message: NOT_YET };
  if (error) return { ok: false, message: actionErrorText(error, "No se pudo habilitar el nuevo cobro.") };
  revalidatePath("/pagos");
  return { ok: true, message: "Nuevo cobro habilitado: se acepta un solo intento." };
}
