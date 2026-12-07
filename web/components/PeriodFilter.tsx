import Link from "next/link";
import { withParams } from "@/lib/filters";
import { PERIOD_SHORTCUTS, SHORTCUT_LABEL, type Period } from "@/lib/period";

/**
 * Campos de fecha para un FilterBar (formulario GET): fecha exacta o rango Desde/Hasta, atajos,
 * el periodo activo y la fecha que usa el módulo. Los atajos y «Quitar fechas» conservan los
 * demás filtros ([keep]); «Restablecer» vuelve al módulo sin filtros.
 */
export function PeriodFilter({
  period,
  base,
  keep,
  field,
}: {
  period: Period;
  base: string;
  keep: Record<string, string | number | undefined>;
  /** Qué fecha se filtra, por ejemplo «fecha de entrada». */
  field: string;
}) {
  const chip = (active: boolean) =>
    `rounded-full px-3 py-1 text-xs ${active ? "bg-brand text-white" : "border border-line bg-white text-ink-soft hover:bg-surface-alt"}`;
  const input = "rounded-lg border border-line bg-white px-2 py-2 text-sm text-ink";
  return (
    <fieldset className="flex w-full flex-col gap-2 sm:w-auto">
      <legend className="sr-only">Periodo por {field}</legend>
      <div className="flex flex-wrap items-end gap-3">
        <label className="flex flex-col gap-1 text-xs font-medium text-ink-soft">
          Desde
          <input type="date" name="desde" defaultValue={period.desde ?? ""} min="2020-01-01" max="2100-12-31" className={input} />
        </label>
        <label className="flex flex-col gap-1 text-xs font-medium text-ink-soft">
          Hasta
          <input type="date" name="hasta" defaultValue={period.hasta ?? ""} min="2020-01-01" max="2100-12-31" className={input} />
        </label>
      </div>
      <div className="flex flex-wrap items-center gap-2" aria-label="Atajos de periodo">
        {PERIOD_SHORTCUTS.map((s) => (
          <Link key={s} href={withParams(base, { ...keep, periodo: s })} className={chip(period.shortcut === s)} aria-current={period.shortcut === s ? "true" : undefined}>
            {SHORTCUT_LABEL[s]}
          </Link>
        ))}
        <Link href={withParams(base, keep)} className="text-xs text-ink-soft underline">
          Quitar fechas
        </Link>
        <Link href={base} className="text-xs text-ink-soft underline">
          Restablecer
        </Link>
      </div>
      <p className="text-xs text-ink-soft" role="status">
        Periodo: <strong className="text-ink">{period.label}</strong>, por {field} (hora de Santiago).
      </p>
      {period.error && (
        <p className="text-xs text-bad" role="alert">
          {period.error}
        </p>
      )}
    </fieldset>
  );
}
