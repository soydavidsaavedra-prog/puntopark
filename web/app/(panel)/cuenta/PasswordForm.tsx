"use client";

import { useActionState } from "react";
import { PasswordInput } from "@/components/PasswordInput";
import { PASSWORD_MIN } from "@/lib/login";
import { changePassword, type PasswordState } from "./actions";

const initial: PasswordState = { ok: false, message: null };
const field = "mt-1 w-full rounded-lg border border-line px-3 py-2";

export function PasswordForm() {
  const [state, action, pending] = useActionState(changePassword, initial);
  return (
    <form action={action} className="max-w-sm space-y-4" noValidate>
      <label className="block text-sm font-medium">
        Contraseña actual
        <PasswordInput name="actual" autoComplete="current-password" required className={field} />
      </label>
      <label className="block text-sm font-medium">
        Contraseña nueva <span className="font-normal text-ink-soft">(al menos {PASSWORD_MIN} caracteres)</span>
        <PasswordInput name="nueva" autoComplete="new-password" minLength={PASSWORD_MIN} required className={field} />
      </label>
      <label className="block text-sm font-medium">
        Repite la contraseña nueva
        <PasswordInput name="repetir" autoComplete="new-password" minLength={PASSWORD_MIN} required className={field} />
      </label>
      {state.message && (
        <p role={state.ok ? "status" : "alert"} className={`rounded-lg px-3 py-2 text-sm ${state.ok ? "bg-ok-bg text-ok" : "bg-bad-bg text-bad"}`}>
          {state.message}
        </p>
      )}
      <button
        type="submit"
        disabled={pending}
        className="rounded-lg bg-brand px-4 py-2.5 font-medium text-white hover:bg-brand-dark disabled:opacity-60"
      >
        {pending ? "Guardando…" : "Cambiar contraseña"}
      </button>
    </form>
  );
}
