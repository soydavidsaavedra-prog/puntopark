"use server";

import { redirect } from "next/navigation";
import { createClient } from "@/lib/supabase/server";
import { EnvError } from "@/lib/env";
import { describeError } from "@/lib/errors";
import { safeNext } from "@/lib/routes";
import { readCredentials, loginErrorText } from "@/lib/login";

export interface LoginState {
  error: string | null;
  email: string;
}

/** Inicia sesión con Supabase Auth. El rol se verifica después, en el layout del panel. */
export async function signIn(_prev: LoginState, form: FormData): Promise<LoginState> {
  const creds = readCredentials(form);
  if (!creds.ok) return { error: creds.error, email: creds.email };
  let supabase;
  try {
    supabase = await createClient();
  } catch (e) {
    if (e instanceof EnvError) return { error: `El panel no está configurado: ${e.message}`, email: creds.email };
    throw e;
  }
  const { error } = await supabase.auth.signInWithPassword({ email: creds.email, password: creds.password });
  if (error) {
    const problem = describeError(error);
    return { error: problem?.kind === "conexion" ? problem.message : loginErrorText(error), email: creds.email };
  }
  redirect(safeNext(String(form.get("siguiente") ?? "")));
}
