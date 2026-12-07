import { formatBytes, type ApkState } from "@/lib/apk";
import { formatDateTime } from "@/lib/format";
import { MARCA_NOMBRE_CORTO } from "@/lib/marca";

/**
 * Descarga de la app para los teléfonos, visible antes de iniciar sesión. Solo muestra el
 * botón cuando hay una versión estable publicada y sus datos se pudieron leer.
 */
export function ApkDownload({ state }: { state: ApkState }) {
  return (
    <section aria-labelledby="apk-titulo" className="w-full max-w-sm rounded-2xl border border-line-soft bg-white p-5 shadow-sm">
      <h2 id="apk-titulo" className="text-base font-semibold text-brand-dark">
        App {MARCA_NOMBRE_CORTO} para Android
      </h2>
      {state.kind === "available" ? (
        <>
          <p className="mt-1 text-sm text-ink-soft">
            Versión {state.release.versionName} · {formatDateTime(state.release.publishedAt)} · {formatBytes(state.release.sizeBytes)}
          </p>
          <a
            href={state.release.downloadUrl}
            download
            rel="noopener"
            data-testid="apk-descarga"
            className="mt-3 block w-full rounded-lg bg-brand px-4 py-2.5 text-center font-medium text-white hover:bg-brand-dark"
          >
            Descargar APK para Android
          </a>
          <p className="mt-3 text-xs text-ink-soft">
            La instalación es manual: abre el archivo en el teléfono y, si Android lo pide, permite instalar apps de esta
            fuente. Android te pedirá confirmar la instalación.
          </p>
          <details className="mt-2 text-xs text-ink-soft">
            <summary className="cursor-pointer">Verificar el archivo (SHA-256)</summary>
            <code className="mt-1 block break-all">{state.release.sha256}</code>
          </details>
        </>
      ) : (
        <p role="status" data-testid="apk-estado" className="mt-1 text-sm text-ink-soft">
          {state.kind === "none"
            ? "Todavía no hay una versión estable publicada de la app."
            : "No se pudo consultar la versión publicada de la app. Intenta de nuevo más tarde."}
        </p>
      )}
    </section>
  );
}
