import { tariffMode } from "./labels";
/**
 * Lectura de la instantánea de tarifa que la app guarda en cada estadía
 * (`TariffSnapshotCodec`: `v=1;clave=valor;...`, valores codificados en URL).
 * Solo para mostrar: el panel nunca recalcula cobros.
 */
export type QuickMode = "GENERAL" | "TRUCK" | "DAILY";

export interface TariffSnapshot {
  name: string;
  mode: string | null;
  priceClp: number | null;
  unitMinutes: number | null;
  graceMinutes: number | null;
  graceMode: string | null;
  quickMode: QuickMode | null;
  vehicleTypeName: string | null;
}

export const QUICK_MODE_LABEL: Record<QuickMode, string> = {
  GENERAL: "General",
  TRUCK: "Camión",
  DAILY: "Ticket diario",
};

/** Etiqueta de la modalidad; las estadías anteriores a las modalidades no la tienen. */
export function quickModeLabel(mode: QuickMode | null): string {
  return mode ? QUICK_MODE_LABEL[mode] : "Sin modalidad";
}

/** Modalidad del reporte de cierre: la marca rápida (qm) o, si no hay, el modo de cobro. */
export function modalityLabel(v: string): string {
  return QUICK_MODE_LABEL[v as QuickMode] ?? (v === "Sin modalidad" ? v : tariffMode(v));
}

function decode(value: string): string {
  try {
    // URLEncoder de Java codifica el espacio como «+».
    return decodeURIComponent(value.replace(/\+/g, " "));
  } catch {
    return value;
  }
}

function int(value: string | undefined): number | null {
  if (value === undefined || value === "") return null;
  const n = Number(value);
  return Number.isInteger(n) ? n : null;
}

/** null si el texto no es una instantánea v1 legible. */
export function parseSnapshot(text: string | null | undefined): TariffSnapshot | null {
  if (!text) return null;
  const map = new Map<string, string>();
  for (const part of text.split(";")) {
    const i = part.indexOf("=");
    if (i <= 0) continue;
    map.set(part.slice(0, i), decode(part.slice(i + 1)));
  }
  if (map.get("v") !== "1" || !map.has("name")) return null;
  const qm = map.get("qm");
  return {
    name: map.get("name") ?? "",
    mode: map.get("mode") || null,
    priceClp: int(map.get("price")),
    unitMinutes: int(map.get("unit")),
    graceMinutes: int(map.get("grace")),
    graceMode: map.get("graceMode") || null,
    quickMode: qm === "GENERAL" || qm === "TRUCK" || qm === "DAILY" ? qm : null,
    vehicleTypeName: map.get("vtName") || null,
  };
}

/** «$900 cada 30 min» a partir de la instantánea; solo describe, no calcula. */
export function describeSnapshot(s: TariffSnapshot, formatClp: (n: number) => string): string {
  if (s.priceClp === null) return s.name;
  if (s.mode === "PER_BLOCK" && s.unitMinutes) {
    const unit = s.unitMinutes % 1440 === 0 ? `${s.unitMinutes / 1440 === 1 ? "24 h" : `${s.unitMinutes / 60} h`}` : `${s.unitMinutes} min`;
    return `${formatClp(s.priceClp)} cada ${unit}`;
  }
  if (s.mode === "PER_MINUTE") return `${formatClp(s.priceClp)} por minuto`;
  if (s.mode === "FLAT") return `${formatClp(s.priceClp)} fijo`;
  return formatClp(s.priceClp);
}
