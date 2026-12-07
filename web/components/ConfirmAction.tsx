"use client";

import { useActionState, useEffect, useRef } from "react";
import { IDLE, type ActionState } from "@/lib/decisions";

interface Props {
  action: (prev: ActionState, form: FormData) => Promise<ActionState>;
  fields: Record<string, string>;
  trigger: string;
  title: string;
  description: string;
  confirm: string;
  danger?: boolean;
  note?: { label: string; required: boolean; maxLength: number };
}

/** Botón que abre una confirmación antes de una acción sensible. La validez la decide el servidor. */
export function ConfirmAction({ action, fields, trigger, title, description, confirm, danger, note }: Props) {
  const [state, run, pending] = useActionState(action, IDLE);
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    if (state.ok) dialog.current?.close();
  }, [state]);
  const color = danger ? "bg-bad hover:bg-bad/90" : "bg-brand hover:bg-brand-dark";
  return (
    <>
      <button type="button" onClick={() => dialog.current?.showModal()} className={`rounded-lg px-3 py-1.5 text-xs font-medium text-white ${color}`}>
        {trigger}
      </button>
      {state.ok && state.message && <p className="mt-1 text-xs text-ok">{state.message}</p>}
      <dialog ref={dialog} className="m-auto w-[min(28rem,calc(100vw-2rem))] rounded-xl p-0 backdrop:bg-black/40">
        <form action={run} className="space-y-3 p-5">
          {Object.entries(fields).map(([k, v]) => (
            <input key={k} type="hidden" name={k} value={v} />
          ))}
          <h2 className="text-base font-semibold text-brand-dark">{title}</h2>
          <p className="text-sm text-ink-soft">{description}</p>
          {note && (
            <label className="block text-sm font-medium">
              {note.label}
              <textarea name="note" required={note.required} maxLength={note.maxLength} rows={3} className="mt-1 w-full rounded-lg border border-line px-3 py-2 text-sm" />
            </label>
          )}
          {!state.ok && state.message && (
            <p role="alert" className="rounded-lg bg-bad-bg px-3 py-2 text-sm text-bad">
              {state.message}
            </p>
          )}
          <div className="flex justify-end gap-2">
            <button type="button" onClick={() => dialog.current?.close()} className="rounded-lg border border-line px-3 py-2 text-sm">
              Cancelar
            </button>
            <button type="submit" disabled={pending} className={`rounded-lg px-3 py-2 text-sm font-medium text-white disabled:opacity-60 ${color}`}>
              {pending ? "Enviando…" : confirm}
            </button>
          </div>
        </form>
      </dialog>
    </>
  );
}
