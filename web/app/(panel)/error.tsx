"use client";

/**
 * Falla inesperada al armar una página (las de consulta se muestran dentro de cada módulo).
 * En producción Next oculta el detalle del error del servidor, así que el texto es fijo.
 */
export default function PanelError({ error, reset }: { error: Error & { digest?: string }; reset: () => void }) {
  return (
    <div role="alert" className="max-w-xl space-y-3 rounded-xl border border-bad/30 bg-bad-bg p-5 text-sm text-bad">
      <p className="font-semibold">No se pudo mostrar esta página.</p>
      <p>Puede ser un problema de conexión con el servidor. Revisa la conexión y vuelve a intentarlo.</p>
      {error.digest && <p className="text-xs">Código para soporte: {error.digest}</p>}
      <button onClick={reset} className="rounded-lg bg-bad px-3 py-1.5 font-medium text-white">
        Reintentar
      </button>
    </div>
  );
}
