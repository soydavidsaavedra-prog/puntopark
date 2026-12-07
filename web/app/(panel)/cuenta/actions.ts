"use server";

import { requireStaff } from "@/lib/auth";
import { describeError } from "@/lib/errors";
import { passwordChangeErrorText, readPasswordChange } from "@/lib/login";
import { createClient } from "@/lib/supabase/server";

export interface PasswordState {
  ok: boolean;
  message: string | null;
}

/**
 * Cambia la contraseña de quien tiene la sesión. Antes comprueba la contraseña actual con un
 * inicio de sesión nuevo: así nadie que encuentre una sesión abierta puede cambiarla, y Supabase
 * ve una autenticación reciente.
 */
export async function changePassword(_prev: PasswordState, form: FormData): Promise<PasswordState> {
  const staff = await requireStaff();
  if (!staff.email) return { ok: false, message: "Tu cuenta no tiene correo: pide ayuda al dueño." };
  const parsed = readPasswordChange(form);
  if (!parsed.ok) return { ok: false, message: parsed.error };
  const supabase = await createClient();
  const check = await supabase.auth.signInWithPassword({ email: staff.email, password: parsed.current });
  if (check.error) {
    const problem = describeError(check.error);
    if (problem?.kind === "conexion") return { ok: false, message: problem.message };
    if (check.error.status === 429 || check.error.code === "over_request_rate_limit") return { ok: false, message: passwordChangeErrorText(check.error) };
    return { ok: false, message: "La contraseña actual no es correcta." };
  }
  if (check.data.user?.id !== staff.userId) return { ok: false, message: "La sesión cambió de cuenta. Vuelve a entrar." };
  const { error } = await supabase.auth.updateUser({ password: parsed.next });
  if (error) {
    const problem = describeError(error);
    return { ok: false, message: problem?.kind === "conexion" ? problem.message : passwordChangeErrorText(error) };
  }
  return { ok: true, message: "Contraseña cambiada. Úsala la próxima vez que entres, también en la app." };
}
