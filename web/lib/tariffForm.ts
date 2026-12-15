/** Edición de tarifas y medios de pago desde el panel (solo el dueño). Valida igual que el servidor. */
import type { Parsed } from "@/lib/decisions";
import { formatClp } from "@/lib/format";

export const MAX_TIERS = 12;

export interface Tier {
  up_to_minutes: number;
  price_clp: number;
}

export interface TariffInput {
  tariffId: string | null;
  name: string;
  unitPriceClp: number;
  unitMinutes: number;
  graceMinutes: number;
  graceMode: "ALWAYS_DEDUCTED" | "FREE_WITHIN_THEN_FULL";
  tiers: Tier[];
  active: boolean;
}

export interface MethodInput {
  id: string | null;
  name: string;
  kind: "CASH" | "ELECTRONIC";
  active: boolean;
  sortOrder: number | null;
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** Entero sin signo escrito por una persona: acepta «1.500» y «$1500». null si no es un número entero. */
export function wholeNumber(raw: FormDataEntryValue | null): number | null {
  const text = String(raw ?? "").trim().replace(/^\$/, "").replace(/\./g, "").trim();
  if (!/^\d{1,9}$/.test(text)) return null;
  return Number(text);
}

/** Mismas reglas que app.tiers_error en el servidor y TariffTier en la app. */
export function tiersError(tiers: Tier[]): string | null {
  if (tiers.length > MAX_TIERS) return `Máximo ${MAX_TIERS} tramos.`;
  let prev: Tier | null = null;
  for (const t of tiers) {
    if (t.up_to_minutes <= 0) return "Cada tramo debe durar más de 0 minutos.";
    if (prev && t.up_to_minutes <= prev.up_to_minutes) return "Los tramos deben ir de menor a mayor tiempo.";
    if (prev && t.price_clp < prev.price_clp) return "Un tramo no puede costar menos que el anterior.";
    prev = t;
  }
  return null;
}

export function parseTariff(form: FormData): Parsed<TariffInput> {
  const idRaw = String(form.get("tariffId") ?? "").trim();
  if (idRaw && !UUID.test(idRaw)) return { ok: false, error: "Tarifa no válida." };
  const name = String(form.get("name") ?? "").trim();
  if (name.length < 1 || name.length > 80) return { ok: false, error: "Escribe el nombre de la tarifa (hasta 80 letras)." };
  const unitPriceClp = wholeNumber(form.get("unitPrice"));
  if (unitPriceClp === null) return { ok: false, error: "Escribe el precio por bloque en pesos, sin decimales." };
  const unitMinutes = wholeNumber(form.get("unitMinutes"));
  if (unitMinutes === null || unitMinutes < 1 || unitMinutes > 1440) return { ok: false, error: "El bloque debe durar entre 1 y 1440 minutos." };
  const graceMinutes = wholeNumber(form.get("graceMinutes"));
  if (graceMinutes === null || graceMinutes > 1440) return { ok: false, error: "La cortesía debe estar entre 0 y 1440 minutos." };
  const graceMode = String(form.get("graceMode") ?? "");
  if (graceMode !== "ALWAYS_DEDUCTED" && graceMode !== "FREE_WITHIN_THEN_FULL") return { ok: false, error: "Elige cómo funciona la cortesía." };

  const tiers: Tier[] = [];
  for (let i = 0; i < MAX_TIERS; i++) {
    const minRaw = String(form.get(`tierMinutes${i}`) ?? "").trim();
    const priceRaw = String(form.get(`tierPrice${i}`) ?? "").trim();
    if (!minRaw && !priceRaw) continue;
    const minutes = wholeNumber(minRaw);
    const price = wholeNumber(priceRaw);
    if (minutes === null || price === null) return { ok: false, error: `Tramo ${i + 1}: escribe los minutos y el precio, sin decimales.` };
    tiers.push({ up_to_minutes: minutes, price_clp: price });
  }
  const err = tiersError(tiers);
  if (err) return { ok: false, error: err };

  return {
    ok: true,
    value: { tariffId: idRaw || null, name, unitPriceClp, unitMinutes, graceMinutes, graceMode, tiers, active: form.get("active") !== "false" },
  };
}

export function parseMethod(form: FormData): Parsed<MethodInput> {
  const idRaw = String(form.get("id") ?? "").trim();
  if (idRaw && !UUID.test(idRaw)) return { ok: false, error: "Medio de pago no válido." };
  const name = String(form.get("name") ?? "").trim();
  if (name.length < 1 || name.length > 40) return { ok: false, error: "Escribe el nombre del medio de pago (hasta 40 letras)." };
  const kind = String(form.get("kind") ?? "");
  if (kind !== "CASH" && kind !== "ELECTRONIC") return { ok: false, error: "Elige si es efectivo o electrónico." };
  const orderRaw = String(form.get("sortOrder") ?? "").trim();
  const sortOrder = orderRaw ? wholeNumber(orderRaw) : null;
  if (orderRaw && sortOrder === null) return { ok: false, error: "El orden es un número entero." };
  return { ok: true, value: { id: idRaw || null, name, kind, active: form.get("active") !== "false", sortOrder } };
}

/** Lee la columna tiers tal como llega (puede faltar si el servidor no tiene el paso 4). */
export function readTiers(raw: unknown): Tier[] {
  if (!Array.isArray(raw)) return [];
  return raw
    .filter((t: unknown): t is Tier => {
      const o = t as Partial<Record<keyof Tier, unknown>> | null;
      return typeof o?.up_to_minutes === "number" && typeof o?.price_clp === "number";
    })
    .map((t) => ({ up_to_minutes: t.up_to_minutes, price_clp: t.price_clp }));
}

/** «0 a 20 min: $500 · 21 a 40 min: $800 · después, $500 cada 20 min». */
export function describeTariff(v: { unit_price_clp: number; unit_minutes: number; grace_minutes: number; tiers: Tier[] }): string {
  const parts: string[] = [];
  let from = 0;
  for (const t of v.tiers) {
    parts.push(`${from} a ${t.up_to_minutes} min: ${formatClp(t.price_clp)}`);
    from = t.up_to_minutes + 1;
  }
  const block = `${formatClp(v.unit_price_clp)} cada ${v.unit_minutes} min`;
  parts.push(v.tiers.length ? `después, ${block}` : block);
  if (v.grace_minutes > 0) parts.push(`cortesía ${v.grace_minutes} min`);
  return parts.join(" · ");
}
