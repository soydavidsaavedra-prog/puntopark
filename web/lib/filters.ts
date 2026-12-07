/** Lectura segura de los filtros de la URL (searchParams) para las consultas del panel. */
export const PAGE_SIZE = 50;

type Params = Record<string, string | string[] | undefined>;

function first(params: Params, key: string): string | undefined {
  const v = params[key];
  return Array.isArray(v) ? v[0] : v;
}

/** Página desde 1; cualquier valor raro vuelve a 1. */
export function pageOf(params: Params): number {
  const n = Number(first(params, "pagina"));
  return Number.isInteger(n) && n >= 1 && n <= 10_000 ? n : 1;
}

export function rangeOf(page: number, size: number = PAGE_SIZE): [number, number] {
  return [(page - 1) * size, page * size - 1];
}

/** Patente normalizada como la guarda la app: mayúsculas, solo letras y números. */
export function plateQuery(params: Params): string {
  return (first(params, "patente") ?? "").toUpperCase().replace(/[^A-Z0-9]/g, "").slice(0, 12);
}

/** Valor permitido de una lista cerrada; si no, el primero (que debe ser «todos»). */
export function oneOf<T extends string>(params: Params, key: string, allowed: readonly T[]): T {
  const v = first(params, key);
  return (allowed as readonly string[]).includes(v ?? "") ? (v as T) : (allowed[0] as T);
}

export const STAY_STATUS = ["todos", "ACTIVE", "CLOSED", "VOIDED"] as const;
export const STAY_MODE = ["todas", "GENERAL", "TRUCK", "DAILY", "SIN"] as const;

/**
 * Filtro de modalidad sobre `tariff_snapshot`: la app añade `;qm=<MODO>` al final solo si la
 * tarifa tiene modalidad. Devuelve el patrón LIKE o, para «SIN», la marca de exclusión.
 */
export function modeFilter(mode: (typeof STAY_MODE)[number]): { like: string } | { notLike: string } | null {
  if (mode === "todas") return null;
  if (mode === "SIN") return { notLike: "%;qm=%" };
  return { like: `%;qm=${mode}%` };
}

export function withParams(base: string, params: Record<string, string | number | undefined>): string {
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== "" && v !== "todos" && v !== "todas") q.set(k, String(v));
  }
  const s = q.toString();
  return s ? `${base}?${s}` : base;
}
