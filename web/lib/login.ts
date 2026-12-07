/** Validación del formulario de acceso, separada para poder probarla sin servidor. */
export type Credentials = { ok: true; email: string; password: string } | { ok: false; email: string; error: string };

export function readCredentials(form: FormData): Credentials {
  const email = String(form.get("email") ?? "").trim().toLowerCase().slice(0, 254);
  const password = String(form.get("password") ?? "");
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) return { ok: false, email, error: "Escribe un correo válido." };
  if (password.length === 0) return { ok: false, email, error: "Escribe tu contraseña." };
  if (password.length > 200) return { ok: false, email, error: "La contraseña es demasiado larga." };
  return { ok: true, email, password };
}

/** Mensaje de un error de Supabase Auth al iniciar sesión. Nunca dice si el correo existe. */
export function loginErrorText(error: { code?: string; status?: number; message?: string }): string {
  if (error.code === "email_not_confirmed") return "Tu correo todavía no está confirmado. Pide ayuda al dueño.";
  if (error.status === 429 || error.code === "over_request_rate_limit") return "Demasiados intentos. Espera unos minutos y vuelve a probar.";
  if (error.code === "user_banned") return "Tu cuenta está bloqueada. Habla con el dueño.";
  return "Correo o contraseña incorrectos.";
}

export const LOGIN_REASON: Record<string, string> = {
  sesion: "Tu sesión venció o se cerró. Vuelve a iniciar sesión.",
  salida: "Cerraste sesión.",
};

/** Cambio de contraseña desde el panel: la actual, la nueva y su repetición. */
export type PasswordChange = { ok: true; current: string; next: string } | { ok: false; error: string };

/** Largo mínimo de una contraseña nueva y máximo que acepta Supabase Auth. */
export const PASSWORD_MIN = 12;
export const PASSWORD_MAX = 72;

export function readPasswordChange(form: FormData): PasswordChange {
  const current = String(form.get("actual") ?? "");
  const next = String(form.get("nueva") ?? "");
  const repeat = String(form.get("repetir") ?? "");
  if (current.length === 0) return { ok: false, error: "Escribe tu contraseña actual." };
  if (next.length < PASSWORD_MIN) return { ok: false, error: `La contraseña nueva debe tener al menos ${PASSWORD_MIN} caracteres.` };
  if (new TextEncoder().encode(next).length > PASSWORD_MAX) return { ok: false, error: "La contraseña nueva es demasiado larga." };
  if (next !== repeat) return { ok: false, error: "La contraseña nueva y su repetición no coinciden." };
  if (next === current) return { ok: false, error: "La contraseña nueva debe ser distinta de la actual." };
  return { ok: true, current, next };
}

/** Mensaje de un error de Supabase Auth al guardar la contraseña nueva. */
export function passwordChangeErrorText(error: { code?: string; status?: number; message?: string }): string {
  if (error.code === "weak_password") return "Supabase considera débil esa contraseña. Usa una más larga o con más variedad.";
  if (error.code === "same_password") return "La contraseña nueva debe ser distinta de la actual.";
  if (error.status === 429 || error.code === "over_request_rate_limit") return "Demasiados intentos. Espera unos minutos y vuelve a probar.";
  if (error.code === "reauthentication_needed") return "Por seguridad, cierra sesión, vuelve a entrar e inténtalo de nuevo.";
  return "No se pudo cambiar la contraseña.";
}
