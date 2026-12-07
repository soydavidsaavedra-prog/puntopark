"use server";

import { revalidatePath } from "next/cache";
import { redirect } from "next/navigation";
import { requireModule } from "@/lib/auth";
import { parseResolution, type ActionState } from "@/lib/decisions";
import { actionErrorText } from "@/lib/errors";
import { createClient } from "@/lib/supabase/server";

/** Resuelve una incidencia con `resolve_incident` (el servidor exige supervisora o dueño). */
export async function resolveIncident(_prev: ActionState, form: FormData): Promise<ActionState> {
  await requireModule("incidencias");
  const parsed = parseResolution(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const supabase = await createClient();
  const { error } = await supabase.rpc("resolve_incident", { p_incident_id: parsed.value.id, p_resolution: parsed.value.resolution });
  if (error) return { ok: false, message: actionErrorText(error, "No se pudo resolver la incidencia.") };
  revalidatePath("/incidencias");
  revalidatePath("/");
  // La fila sale de «Abiertas»: el aviso va en la página, no junto al botón.
  redirect("/incidencias?hecho=resuelta");
}
