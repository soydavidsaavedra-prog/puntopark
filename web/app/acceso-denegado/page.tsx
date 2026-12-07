import type { Metadata } from "next";
import Link from "next/link";
import { ACCESS_DENIED_TEXT } from "@/lib/roles";

export const metadata: Metadata = { title: "Acceso denegado" };

const TEXT: Record<string, string> = {
  ...ACCESS_DENIED_TEXT,
  modulo: "Tu rol no tiene acceso a esta sección del panel.",
};

export default async function AccessDenied({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const { motivo } = await searchParams;
  const text = (typeof motivo === "string" && TEXT[motivo]) || "No tienes acceso a esta página.";
  const inPanel = motivo === "modulo";
  return (
    <main className="flex min-h-dvh items-center justify-center px-4">
      <div className="w-full max-w-md space-y-4 rounded-2xl border border-line-soft bg-white p-6 text-center shadow-sm">
        <h1 className="text-lg font-semibold text-brand-dark">Acceso denegado</h1>
        <p className="text-sm text-ink-soft">{text}</p>
        <div className="flex justify-center gap-3">
          {inPanel && (
            <Link href="/" className="rounded-lg border border-line px-4 py-2 text-sm">
              Volver al resumen
            </Link>
          )}
          <form action="/auth/salir" method="post">
            <button className="rounded-lg bg-brand px-4 py-2 text-sm font-medium text-white hover:bg-brand-dark">Cerrar sesión</button>
          </form>
        </div>
      </div>
    </main>
  );
}
