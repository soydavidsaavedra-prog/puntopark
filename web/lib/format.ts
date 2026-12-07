/** Formatos de Chile: pesos sin decimales y hora de Santiago, sin depender del servidor. */
export const TIME_ZONE = "America/Santiago";

const clp = new Intl.NumberFormat("es-CL", { style: "currency", currency: "CLP", maximumFractionDigits: 0 });

export function formatClp(value: number | null | undefined): string {
  return value === null || value === undefined ? "—" : clp.format(value);
}

const dateTime = new Intl.DateTimeFormat("es-CL", {
  timeZone: TIME_ZONE, day: "2-digit", month: "2-digit", year: "numeric", hour: "2-digit", minute: "2-digit", hour12: false,
});

export function formatDateTime(value: string | Date | null | undefined): string {
  if (!value) return "—";
  const d = typeof value === "string" ? new Date(value) : value;
  return Number.isNaN(d.getTime()) ? "—" : dateTime.format(d);
}

/** Duración entre dos instantes, en «2 h 05 min». Sin salida, hasta [now]. */
export function formatDuration(from: string, to: string | null, now: Date = new Date()): string {
  const ms = (to ? new Date(to) : now).getTime() - new Date(from).getTime();
  if (!Number.isFinite(ms) || ms < 0) return "—";
  const minutes = Math.floor(ms / 60_000);
  const h = Math.floor(minutes / 60);
  const m = minutes % 60;
  return h > 0 ? `${h} h ${String(m).padStart(2, "0")} min` : `${m} min`;
}

function localDate(date: Date, timeZone: string): string {
  return new Intl.DateTimeFormat("en-CA", { timeZone, year: "numeric", month: "2-digit", day: "2-digit" }).format(date);
}

/**
 * Primer instante del día de [now] en [timeZone]. Normalmente la medianoche, pero en Chile el
 * día del cambio a horario de verano empieza a la 01:00: se busca el primer minuto cuya fecha
 * local ya es la de hoy (la fecha local nunca retrocede, así que la búsqueda binaria vale).
 */
export function startOfDay(now: Date, timeZone: string = TIME_ZONE): Date {
  const today = localDate(now, timeZone);
  const minute = 60_000;
  let lo = Math.floor(now.getTime() / minute) - 27 * 60; // ningún día dura más de 25 h
  let hi = Math.floor(now.getTime() / minute);
  while (lo < hi) {
    const mid = Math.floor((lo + hi) / 2);
    if (localDate(new Date(mid * minute), timeZone) < today) lo = mid + 1;
    else hi = mid;
  }
  return new Date(lo * minute);
}
