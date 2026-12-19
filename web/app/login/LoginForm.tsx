"use client";

import { useActionState } from "react";
import { PasswordInput } from "@/components/PasswordInput";
import { signIn, type LoginState } from "./actions";

const initial: LoginState = { error: null, email: "" };

export function LoginForm({ next }: { next: string }) {
  const [state, action, pending] = useActionState(signIn, initial);
  return (
    <form action={action} className="space-y-4" noValidate>
      <input type="hidden" name="siguiente" value={next} />
      <label className="block text-sm font-medium">
        Correo
        <input
          name="email"
          type="email"
          autoComplete="username"
          required
          defaultValue={state.email}
          className="mt-1 w-full rounded-lg border border-line px-3 py-2"
        />
      </label>
      <label className="block text-sm font-medium">
        Contraseña
        <PasswordInput name="password" autoComplete="current-password" required className="w-full rounded-lg border border-line px-3 py-2" />
      </label>
      {state.error && (
        <p role="alert" className="rounded-lg bg-bad-bg px-3 py-2 text-sm text-bad">
          {state.error}
        </p>
      )}
      <button
        type="submit"
        disabled={pending}
        className="w-full rounded-lg bg-brand px-4 py-2.5 font-medium text-white hover:bg-brand-dark disabled:opacity-60"
      >
        {pending ? "Entrando…" : "Entrar"}
      </button>
    </form>
  );
}
