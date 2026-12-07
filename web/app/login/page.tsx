import type { Metadata } from "next";
import Image from "next/image";
import { ApkDownload } from "./ApkDownload";
import { LoginForm } from "./LoginForm";
import { fetchLatestApk } from "@/lib/apk";
import { EnvError, supabaseEnv } from "@/lib/env";
import { LOGIN_REASON } from "@/lib/login";
import { safeNext } from "@/lib/routes";
import { LOGO_ALTO, LOGO_ANCHO, MARCA_NOMBRE } from "@/lib/marca";

export const metadata: Metadata = { title: "Iniciar sesión" };

type Search = Promise<Record<string, string | string[] | undefined>>;

function envProblem(): string | null {
  try {
    supabaseEnv();
    return null;
  } catch (e) {
    return e instanceof EnvError ? e.message : "Configuración inválida.";
  }
}

export default async function LoginPage({ searchParams }: { searchParams: Search }) {
  const params = await searchParams;
  const reason = typeof params.motivo === "string" ? LOGIN_REASON[params.motivo] : undefined;
  const next = safeNext(typeof params.siguiente === "string" ? params.siguiente : null);
  const problem = envProblem();
  const apk = await fetchLatestApk(process.env.APK_RELEASES_REPO);
  return (
    <main className="flex min-h-dvh flex-col items-center justify-center gap-4 px-4 py-10">
      <div className="w-full max-w-sm rounded-2xl border border-line-soft bg-white p-6 shadow-sm">
        <Image src="/logo.png" alt={MARCA_NOMBRE} width={LOGO_ANCHO} height={LOGO_ALTO} priority className="mx-auto mb-4 h-auto w-40" />
        <h1 className="mb-1 text-center text-lg font-semibold text-brand-dark">Panel administrativo</h1>
        <p className="mb-5 text-center text-sm text-ink-soft">Para el dueño y la supervisora. Los empleados usan la app del teléfono.</p>
        {reason && <p className="mb-4 rounded-lg bg-brand-tint px-3 py-2 text-sm text-brand">{reason}</p>}
        {problem ? (
          <p role="alert" className="rounded-lg bg-bad-bg px-3 py-2 text-sm text-bad">
            El panel no está configurado: {problem} Revisa <code>web/.env.local</code> (ver <code>.env.example</code>).
          </p>
        ) : (
          <LoginForm next={next} />
        )}
      </div>
      <ApkDownload state={apk} />
    </main>
  );
}
