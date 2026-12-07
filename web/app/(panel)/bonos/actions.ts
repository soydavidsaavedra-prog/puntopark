"use server";

import { revalidatePath } from "next/cache";
import { requireModule } from "@/lib/auth";
import type { ActionState } from "@/lib/decisions";
import { actionErrorText } from "@/lib/errors";
import { parseBonusDecision, parseBonusPayment, parseCalculation, parsePlan, parseReview, parseVersion } from "@/lib/performance";
import { isMissingOnServer } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";

/**
 * Acciones de bonificaciones (propuesta P22). Cada una llama a una función del servidor, que
 * vuelve a exigir el rol, la regla y el estado; aquí solo se evita llamar con datos incompletos.
 * Ninguna mueve la caja operativa.
 */
const MISSING = "El servidor todavía no tiene bonificaciones (falta aplicar la propuesta P22).";

async function owner(): Promise<ActionState | null> {
  const { role } = await requireModule("bonos");
  return role === "OWNER" ? null : { ok: false, message: "Solo el dueño puede hacer esto." };
}

function done(error: { code?: string; message?: string } | null, fallback: string, ok: string): ActionState {
  if (isMissingOnServer(error)) return { ok: false, message: MISSING };
  if (error) return { ok: false, message: actionErrorText(error, fallback) };
  revalidatePath("/bonos");
  return { ok: true, message: ok };
}

export async function savePlan(_prev: ActionState, form: FormData): Promise<ActionState> {
  const denied = await owner();
  if (denied) return denied;
  const parsed = parsePlan(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const p = parsed.value;
  const supabase = await createClient();
  const { error } = await supabase.rpc("save_bonus_plan", { p_id: p.id, p_name: p.name, p_eligible_roles: p.eligibleRoles, p_active: p.active });
  return done(error, "No se pudo guardar el plan.", "Plan guardado.");
}

export async function publishVersion(_prev: ActionState, form: FormData): Promise<ActionState> {
  const denied = await owner();
  if (denied) return denied;
  const parsed = parseVersion(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const v = parsed.value;
  const supabase = await createClient();
  const { error } = await supabase.rpc("publish_bonus_plan_version", {
    p_id: v.id, p_plan_id: v.planId, p_base_amount_clp: v.baseAmountClp, p_min_score: v.minScore,
    p_max_amount_clp: v.maxAmountClp, p_min_shifts: v.minShifts, p_components: v.components, p_note: v.note,
  });
  return done(error, "No se pudo publicar la versión.", "Versión publicada. Las evaluaciones anteriores conservan la suya.");
}

export async function calculateEvaluation(_prev: ActionState, form: FormData): Promise<ActionState> {
  const denied = await owner();
  if (denied) return denied;
  const parsed = parseCalculation(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const c = parsed.value;
  const supabase = await createClient();
  const { error } = await supabase.rpc("calculate_bonus_evaluation", {
    p_id: c.id, p_version_id: c.versionId, p_user: c.employeeId, p_from: c.from.toISOString(), p_to: c.to.toISOString(),
  });
  return done(error, "No se pudo calcular la evaluación.", "Evaluación guardada como «Calculada». Falta revisarla y decidirla; no está pagada.");
}

export async function reviewEvaluation(_prev: ActionState, form: FormData): Promise<ActionState> {
  const { role } = await requireModule("bonos");
  if (role !== "OWNER" && role !== "SUPERVISOR") return { ok: false, message: "Tu rol no revisa evaluaciones." };
  const parsed = parseReview(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const supabase = await createClient();
  const { error } = await supabase.rpc("review_bonus_evaluation", { p_id: parsed.value.id, p_note: parsed.value.note });
  return done(error, "No se pudo revisar la evaluación.", "Evaluación revisada.");
}

export async function decideEvaluation(_prev: ActionState, form: FormData): Promise<ActionState> {
  const denied = await owner();
  if (denied) return denied;
  const estimate = Number(form.get("estimado"));
  const parsed = parseBonusDecision(form, Number.isFinite(estimate) ? estimate : null);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const d = parsed.value;
  const supabase = await createClient();
  const { error } = await supabase.rpc("decide_bonus_evaluation", {
    p_id: d.id, p_decision: d.decision, p_final_amount_clp: d.finalAmountClp, p_note: d.note || null,
  });
  return done(error, "No se pudo registrar la decisión.", d.decision === "APPROVED" ? "Bono aprobado. Aún no está pagado." : "Evaluación rechazada.");
}

export async function registerPayment(_prev: ActionState, form: FormData): Promise<ActionState> {
  const denied = await owner();
  if (denied) return denied;
  const parsed = parseBonusPayment(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const p = parsed.value;
  const supabase = await createClient();
  const { error } = await supabase.rpc("register_bonus_payment", {
    p_id: p.id, p_evaluation_id: p.evaluationId, p_paid_at: p.paidAt.toISOString(), p_reference: p.reference || null, p_note: p.note || null,
  });
  return done(error, "No se pudo registrar el pago.", "Pago registrado. No se movió la caja.");
}
