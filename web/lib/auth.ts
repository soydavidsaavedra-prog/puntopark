import { cache } from "react";
import { redirect } from "next/navigation";
import { createClient } from "@/lib/supabase/server";
import { panelAccess, type Profile, type Role } from "@/lib/roles";
import { describeError } from "@/lib/errors";
import { isAuthOutage, OUTAGE_MESSAGE } from "@/lib/supabase/options";
import { moduleByKey, scopeFor, type PanelModule, type Scope } from "@/lib/modules";

export interface Staff {
  userId: string;
  email: string | null;
  profile: Profile;
  role: Role;
}

/**
 * Quién navega, verificado en el servidor en cada petición: sesión válida en Supabase Auth
 * y perfil activo de dueño o supervisora en `public.profile` (leído con su propia sesión).
 */
export const requireStaff = cache(async (): Promise<Staff> => {
  const supabase = await createClient();
  const { data, error } = await supabase.auth.getUser();
  if (isAuthOutage(error)) throw new Error(OUTAGE_MESSAGE);
  if (error || !data.user) redirect("/login?motivo=sesion");
  const user = data.user;
  const res = await supabase.from("profile").select("id, display_name, role, active").eq("id", user.id).maybeSingle();
  if (res.error) {
    const problem = describeError(res.error);
    if (problem?.kind === "sesion") redirect("/login?motivo=sesion");
    throw new Error(problem?.message ?? "No se pudo leer el perfil.");
  }
  const profile = res.data as Profile | null;
  const access = panelAccess(profile);
  if (!access.ok) redirect(`/acceso-denegado?motivo=${access.reason}`);
  return { userId: user.id, email: user.email ?? null, profile: profile!, role: access.role };
});

/** Exige que el rol tenga acceso al módulo; ocultar el enlace no basta. RLS sigue filtrando las filas. */
export async function requireModule(key: string): Promise<Staff & { module: PanelModule; scope: Scope }> {
  const staff = await requireStaff();
  const mod = moduleByKey(key);
  const scope = scopeFor(mod, staff.role);
  if (scope === "ninguno") redirect("/acceso-denegado?motivo=modulo");
  return { ...staff, module: mod, scope };
}
