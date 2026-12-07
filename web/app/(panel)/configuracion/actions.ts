"use server";

import { revalidatePath } from "next/cache";
import { requireModule } from "@/lib/auth";
import { parseRule, type ActionState } from "@/lib/decisions";
import { actionErrorText } from "@/lib/errors";
import { REQUEST_TYPES } from "@/lib/labels";
import { isMissingOnServer } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";

/**
 * Cambia quién decide un tipo de solicitud con `set_authorization_rule` (propuesta P21). El
 * servidor exige dueño activo y deja quién y cuándo; aquí solo se evita llamar a otros roles.
 */
export async function setRule(_prev: ActionState, form: FormData): Promise<ActionState> {
  const { role } = await requireModule("configuracion");
  if (role !== "OWNER") return { ok: false, message: "Solo el dueño cambia las reglas de autorización." };
  const parsed = parseRule(form, REQUEST_TYPES);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const supabase = await createClient();
  const { error } = await supabase.rpc("set_authorization_rule", {
    p_type: parsed.value.type,
    p_supervisor_may_decide: parsed.value.supervisorMayDecide,
  });
  if (isMissingOnServer(error)) {
    return { ok: false, message: "El servidor todavía no permite editar reglas desde el panel (falta aplicar la propuesta P21)." };
  }
  if (error) return { ok: false, message: actionErrorText(error, "No se pudo guardar la regla.") };
  revalidatePath("/configuracion");
  revalidatePath("/autorizaciones");
  return { ok: true, message: "Regla guardada." };
}
