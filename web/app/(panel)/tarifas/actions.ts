"use server";

import { revalidatePath } from "next/cache";
import { requireModule } from "@/lib/auth";
import type { ActionState } from "@/lib/decisions";
import { actionErrorText } from "@/lib/errors";
import { isMissingOnServer } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";
import { parseMethod, parseTariff } from "@/lib/tariffForm";

const MISSING_STEP = "El servidor todavía no permite editar desde el panel: falta pegar el SQL del paso 4 (4_tarifas_desde_panel.sql).";

/**
 * Guarda una versión nueva de una tarifa (o la crea) con `save_tariff`. El servidor exige dueño
 * activo, valida todo y deja quién y cuándo; los teléfonos la descargan solos.
 */
export async function saveTariff(_prev: ActionState, form: FormData): Promise<ActionState> {
  const { role } = await requireModule("tarifas");
  if (role !== "OWNER") return { ok: false, message: "Solo el dueño cambia las tarifas." };
  const parsed = parseTariff(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const v = parsed.value;
  const supabase = await createClient();
  const { data, error } = await supabase.rpc("save_tariff", {
    p_tariff_id: v.tariffId,
    p_name: v.name,
    p_unit_price_clp: v.unitPriceClp,
    p_unit_minutes: v.unitMinutes,
    p_grace_minutes: v.graceMinutes,
    p_grace_mode: v.graceMode,
    p_tiers: v.tiers,
    p_active: v.active,
  });
  if (isMissingOnServer(error)) return { ok: false, message: MISSING_STEP };
  if (error) return { ok: false, message: actionErrorText(error, "No se pudo guardar la tarifa.") };
  revalidatePath("/tarifas");
  const version = (data as { version?: number } | null)?.version;
  return {
    ok: true,
    message: `Tarifa guardada${version ? ` (versión ${version})` : ""}. Los teléfonos la toman en unos minutos; los vehículos que ya están adentro pagan con la tarifa con la que entraron.`,
  };
}

/** Crea o cambia un medio de pago con `save_payment_method` (solo el dueño). */
export async function saveMethod(_prev: ActionState, form: FormData): Promise<ActionState> {
  const { role } = await requireModule("tarifas");
  if (role !== "OWNER") return { ok: false, message: "Solo el dueño cambia los medios de pago." };
  const parsed = parseMethod(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const v = parsed.value;
  const supabase = await createClient();
  const { error } = await supabase.rpc("save_payment_method", {
    p_id: v.id,
    p_name: v.name,
    p_kind: v.kind,
    p_active: v.active,
    p_sort_order: v.sortOrder,
  });
  if (isMissingOnServer(error)) return { ok: false, message: MISSING_STEP };
  if (error) return { ok: false, message: actionErrorText(error, "No se pudo guardar el medio de pago.") };
  revalidatePath("/tarifas");
  revalidatePath("/configuracion");
  return { ok: true, message: "Medio de pago guardado. Los teléfonos lo toman en unos minutos." };
}
