import { startOfDay, TIME_ZONE } from "./format";

/**
 * Periodo de fechas de los filtros del panel, en la zona horaria del estacionamiento.
 *
 * - En la URL: `periodo=hoy|ayer|semana|mes`, o `desde` / `hasta` (AAAA-MM-DD, días locales
 *   completos). Si vienen fechas, mandan ellas; sin nada, no se filtra por fecha.
 * - Para la consulta: `from` incluido y `to` excluido (el primer instante del día siguiente a
 *   «hasta»), así no se pierde el final del día ni se cuentan dos veces los bordes.
 * - Los días se cortan con la hora de Santiago, también el día del cambio de horario.
 */
export const PERIOD_SHORTCUTS = ["hoy", "ayer", "semana", "mes"] as const;
export type PeriodShortcut = (typeof PERIOD_SHORTCUTS)[number];

export const SHORTCUT_LABEL: Record<PeriodShortcut, string> = {
  hoy: "Hoy",
  ayer: "Ayer",
  semana: "Esta semana",
  mes: "Este mes",
};

export interface Period {
  /** Primer instante incluido; null = sin límite. */
  from: Date | null;
  /** Primer instante excluido; null = sin límite. */
  to: Date | null;
  /** Días locales elegidos (incluidos), para los campos del formulario. */
  desde: string | null;
  hasta: string | null;
  shortcut: PeriodShortcut | null;
  /** Texto del periodo activo, por ejemplo «01/10/2026 al 29/10/2026». */
  label: string;
  /** Fechas inválidas: se explica y no se filtra. */
  error: string | null;
}

type Params = Record<string, string | string[] | undefined>;

function first(params: Params, key: string): string | undefined {
  const v = params[key];
  return Array.isArray(v) ? v[0] : v;
}

const YMD = /^(\d{4})-(\d{2})-(\d{2})$/;

/** AAAA-MM-DD de una fecha real entre 2020 y 2100; si no, null. */
export function parseDay(value: string | undefined | null): string | null {
  const m = YMD.exec(value ?? "");
  if (!m) return null;
  const [y, mo, d] = [Number(m[1]), Number(m[2]), Number(m[3])];
  if (y < 2020 || y > 2100) return null;
  const date = new Date(Date.UTC(y, mo - 1, d));
  return date.getUTCFullYear() === y && date.getUTCMonth() === mo - 1 && date.getUTCDate() === d ? value! : null;
}

/** Día local de [instant] en [timeZone], como AAAA-MM-DD. */
export function localDay(instant: Date, timeZone: string = TIME_ZONE): string {
  return new Intl.DateTimeFormat("en-CA", { timeZone, year: "numeric", month: "2-digit", day: "2-digit" }).format(instant);
}

export function addDays(day: string, n: number): string {
  const [y, m, d] = day.split("-").map(Number) as [number, number, number];
  return new Date(Date.UTC(y, m - 1, d + n)).toISOString().slice(0, 10);
}

/** Primer instante del día local [day] en [timeZone]. */
export function startOfLocalDay(day: string, timeZone: string = TIME_ZONE): Date {
  const [y, m, d] = day.split("-").map(Number) as [number, number, number];
  // Mediodía UTC cae en ese mismo día local en cualquier zona entre −11 y +11.
  return startOfDay(new Date(Date.UTC(y, m - 1, d, 12)), timeZone);
}

function weekday(day: string): number {
  const [y, m, d] = day.split("-").map(Number) as [number, number, number];
  return (new Date(Date.UTC(y, m - 1, d)).getUTCDay() + 6) % 7; // lunes = 0
}

export function formatDay(day: string): string {
  const [y, m, d] = day.split("-");
  return `${d}/${m}/${y}`;
}

function rangeOfShortcut(s: PeriodShortcut, today: string): [string, string] {
  switch (s) {
    case "hoy":
      return [today, today];
    case "ayer":
      return [addDays(today, -1), addDays(today, -1)];
    case "semana":
      return [addDays(today, -weekday(today)), today];
    case "mes":
      return [`${today.slice(0, 8)}01`, today];
  }
}

const NONE: Period = { from: null, to: null, desde: null, hasta: null, shortcut: null, label: "Todas las fechas", error: null };

export function readPeriod(params: Params, now: Date = new Date(), timeZone: string = TIME_ZONE): Period {
  const rawDesde = first(params, "desde")?.trim() || undefined;
  const rawHasta = first(params, "hasta")?.trim() || undefined;
  if (rawDesde !== undefined || rawHasta !== undefined) {
    const desde = rawDesde === undefined ? null : parseDay(rawDesde);
    const hasta = rawHasta === undefined ? null : parseDay(rawHasta);
    if ((rawDesde !== undefined && !desde) || (rawHasta !== undefined && !hasta)) {
      return { ...NONE, error: "Alguna fecha no es válida (usa una fecha real entre 2020 y 2100). Se muestran todas las fechas." };
    }
    if (desde && hasta && desde > hasta) {
      return { ...NONE, error: "«Desde» es posterior a «Hasta». Se muestran todas las fechas." };
    }
    return build(desde, hasta, null, timeZone);
  }
  const shortcut = first(params, "periodo");
  if ((PERIOD_SHORTCUTS as readonly string[]).includes(shortcut ?? "")) {
    const s = shortcut as PeriodShortcut;
    const [desde, hasta] = rangeOfShortcut(s, localDay(now, timeZone));
    return build(desde, hasta, s, timeZone);
  }
  return NONE;
}

function build(desde: string | null, hasta: string | null, shortcut: PeriodShortcut | null, timeZone: string): Period {
  const from = desde ? startOfLocalDay(desde, timeZone) : null;
  const to = hasta ? startOfLocalDay(addDays(hasta, 1), timeZone) : null;
  let label: string;
  if (desde && hasta) label = desde === hasta ? formatDay(desde) : `${formatDay(desde)} al ${formatDay(hasta)}`;
  else if (desde) label = `Desde el ${formatDay(desde)}`;
  else label = `Hasta el ${formatDay(hasta!)}`;
  if (shortcut) label = `${SHORTCUT_LABEL[shortcut]} (${label})`;
  return { from, to, desde, hasta, shortcut, label, error: null };
}

/** Parámetros de URL que conservan el periodo (para paginar o cambiar otro filtro). */
export function periodParams(p: Period): { periodo?: string; desde?: string; hasta?: string } {
  if (p.shortcut) return { periodo: p.shortcut };
  return { desde: p.desde ?? undefined, hasta: p.hasta ?? undefined };
}

export function isFiltered(p: Period): boolean {
  return p.from !== null || p.to !== null;
}
