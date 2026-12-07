import type { Metadata } from "next";
import Link from "next/link";
import { connection } from "next/server";

export const metadata: Metadata = { title: "Página no encontrada" };

// Se renderiza en cada petición para que, con PANEL_CSP encendida, sus scripts lleven nonce.
export default async function NotFound() {
  await connection();
  return (
    <main className="flex min-h-dvh items-center justify-center px-4">
      <div className="w-full max-w-md space-y-4 rounded-2xl border border-line-soft bg-white p-6 text-center shadow-sm">
        <h1 className="text-lg font-semibold text-brand-dark">Página no encontrada</h1>
        <p className="text-sm text-ink-soft">La dirección no existe en el panel.</p>
        <Link href="/" className="inline-block rounded-lg bg-brand px-4 py-2 text-sm font-medium text-white hover:bg-brand-dark">
          Ir al resumen
        </Link>
      </div>
    </main>
  );
}
