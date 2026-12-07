/** Roles tal como los guarda `public.profile.role`. El rol lo decide el servidor, nunca el panel. */
export type Role = "OWNER" | "SUPERVISOR" | "EMPLOYEE";

export interface Profile {
  id: string;
  display_name: string;
  role: Role;
  active: boolean;
}

export const ROLE_LABEL: Record<Role, string> = {
  OWNER: "Dueño",
  SUPERVISOR: "Supervisora",
  EMPLOYEE: "Empleado",
};

/** Roles que entran al panel. Los empleados trabajan desde la app Android. */
export const PANEL_ROLES: readonly Role[] = ["OWNER", "SUPERVISOR"];

export function isRole(value: unknown): value is Role {
  return value === "OWNER" || value === "SUPERVISOR" || value === "EMPLOYEE";
}

export type PanelAccess =
  | { ok: true; role: Role }
  | { ok: false; reason: "sin_perfil" | "inactivo" | "rol_sin_panel" };

/** Quién puede entrar: perfil activo de dueño o supervisora. */
export function panelAccess(profile: Pick<Profile, "role" | "active"> | null | undefined): PanelAccess {
  if (!profile || !isRole(profile.role)) return { ok: false, reason: "sin_perfil" };
  if (!profile.active) return { ok: false, reason: "inactivo" };
  if (!PANEL_ROLES.includes(profile.role)) return { ok: false, reason: "rol_sin_panel" };
  return { ok: true, role: profile.role };
}

export const ACCESS_DENIED_TEXT: Record<Exclude<PanelAccess, { ok: true }>["reason"], string> = {
  sin_perfil: "Tu cuenta no tiene un perfil en este sistema. Pide al dueño que te registre en «Equipo».",
  inactivo: "Tu cuenta está desactivada. Habla con el dueño.",
  rol_sin_panel: "El panel es para el dueño y la supervisora. Los empleados trabajan desde la app del teléfono.",
};
