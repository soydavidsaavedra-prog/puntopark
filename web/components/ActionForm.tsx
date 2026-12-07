"use client";

import { startTransition, useActionState, useEffect, useRef } from "react";
import { IDLE, type ActionState } from "@/lib/decisions";

interface Props {
  action: (prev: ActionState, form: FormData) => Promise<ActionState>;
  /** Campos del formulario (los arma el servidor). */
  children: React.ReactNode;
  submit: string;
  danger?: boolean;
  className?: string;
}

/**
 * Formulario de una acción del servidor con su resultado. La validez la decide el servidor.
 * Se envía con onSubmit y no con `action`: React vacía los formularios con `action` al terminar,
 * y un rechazo dejaría a quien escribe sin sus datos. Solo se vacía si la acción tuvo éxito.
 */
export function ActionForm({ action, children, submit, danger, className = "" }: Props) {
  const [state, run, pending] = useActionState(action, IDLE);
  const form = useRef<HTMLFormElement>(null);
  useEffect(() => {
    if (state.ok) form.current?.reset();
  }, [state]);
  const color = danger ? "bg-bad hover:bg-bad/90" : "bg-brand hover:bg-brand-dark";
  return (
    <form
      ref={form}
      onSubmit={(e) => {
        e.preventDefault();
        const data = new FormData(e.currentTarget);
        startTransition(() => run(data));
      }}
      className={`space-y-3 ${className}`}
    >
      {children}
      {state.message && (
        <p role={state.ok ? "status" : "alert"} className={`rounded-lg px-3 py-2 text-sm ${state.ok ? "bg-ok-bg text-ok" : "bg-bad-bg text-bad"}`}>
          {state.message}
        </p>
      )}
      <button type="submit" disabled={pending} className={`rounded-lg px-3 py-2 text-sm font-medium text-white disabled:opacity-60 ${color}`}>
        {pending ? "Enviando…" : submit}
      </button>
    </form>
  );
}
