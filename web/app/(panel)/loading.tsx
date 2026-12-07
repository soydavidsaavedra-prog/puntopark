export default function Loading() {
  return (
    <div role="status" aria-live="polite" className="space-y-3">
      <div className="h-7 w-56 animate-pulse rounded bg-surface-alt" />
      <div className="h-4 w-80 max-w-full animate-pulse rounded bg-surface-alt" />
      <div className="h-48 animate-pulse rounded-xl bg-surface-alt" />
      <span className="sr-only">Cargando…</span>
    </div>
  );
}
