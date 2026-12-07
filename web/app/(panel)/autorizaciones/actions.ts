"use server";

import { revalidatePath } from "next/cache";
import { redirect } from "next/navigation";
import { requireModule } from "@/lib/auth";
import { parseDecision, type ActionState } from "@/lib/decisions";
import { actionErrorText } from "@/lib/errors";
import { createClient } from "@/lib/supabase/server";

/** Decide una solicitud con `decide_authorization`: el servidor comprueba rol, regla y que no sea propia. */
export async function decideRequest(_prev: ActionState, form: FormData): Promise<ActionState> {
  await requireModule("autorizaciones");
  const parsed = parseDecision(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const supabase = await createClient();
  const { error } = await supabase.rpc("decide_authorization", {
    p_request_id: parsed.value.id,
    p_decision: parsed.value.decision,
    p_note: parsed.value.note,
  });
  if (error) return { ok: false, message: actionErrorText(error, "No se pudo registrar la decisión.") };
  revalidatePath("/autorizaciones");
  revalidatePath("/");
  // La fila sale de «Pendientes»: el aviso va en la página, no junto al botón.
  redirect(`/autorizaciones?hecho=${parsed.value.decision}`);
}
