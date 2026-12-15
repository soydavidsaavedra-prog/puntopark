import { describe, expect, it } from "vitest";
import { describeTariff, parseMethod, parseTariff, readTiers, tiersError, wholeNumber } from "@/lib/tariffForm";

function form(fields: Record<string, string>): FormData {
  const f = new FormData();
  for (const [k, v] of Object.entries(fields)) f.set(k, v);
  return f;
}

const base = { name: "General", unitPrice: "500", unitMinutes: "20", graceMinutes: "2", graceMode: "ALWAYS_DEDUCTED" };

describe("edición de tarifas desde el panel", () => {
  it("lee la tarifa de PUNTO PARK con sus tramos y omite las filas vacías", () => {
    const r = parseTariff(form({ ...base, tierMinutes0: "20", tierPrice0: "500", tierMinutes1: "40", tierPrice1: "$800", tierMinutes2: "60", tierPrice2: "1.500", tierMinutes3: "", tierPrice3: "" }));
    expect(r.ok).toBe(true);
    if (!r.ok) return;
    expect(r.value.tiers).toEqual([
      { up_to_minutes: 20, price_clp: 500 },
      { up_to_minutes: 40, price_clp: 800 },
      { up_to_minutes: 60, price_clp: 1500 },
    ]);
    expect(r.value.tariffId).toBeNull();
    expect(r.value.active).toBe(true);
    expect(describeTariff({ unit_price_clp: 500, unit_minutes: 20, grace_minutes: 2, tiers: r.value.tiers })).toBe(
      "0 a 20 min: $500 · 21 a 40 min: $800 · 41 a 60 min: $1.500 · después, $500 cada 20 min · cortesía 2 min",
    );
  });

  it("rechaza lo mismo que el servidor", () => {
    expect(parseTariff(form({ ...base, name: " " })).ok).toBe(false);
    expect(parseTariff(form({ ...base, unitPrice: "500,5" })).ok).toBe(false);
    expect(parseTariff(form({ ...base, unitMinutes: "0" })).ok).toBe(false);
    expect(parseTariff(form({ ...base, graceMode: "OTRO" })).ok).toBe(false);
    expect(parseTariff(form({ ...base, tariffId: "no-es-uuid" })).ok).toBe(false);
    expect(parseTariff(form({ ...base, tierMinutes0: "20" })).ok).toBe(false);
    expect(tiersError([{ up_to_minutes: 40, price_clp: 500 }, { up_to_minutes: 20, price_clp: 800 }])).toMatch(/menor a mayor/);
    expect(tiersError([{ up_to_minutes: 20, price_clp: 900 }, { up_to_minutes: 40, price_clp: 800 }])).toMatch(/menos que el anterior/);
    expect(wholeNumber("-3")).toBeNull();
  });

  it("lee los medios de pago", () => {
    const r = parseMethod(form({ name: "Transferencia", kind: "ELECTRONIC", active: "false", sortOrder: "3" }));
    expect(r).toEqual({ ok: true, value: { id: null, name: "Transferencia", kind: "ELECTRONIC", active: false, sortOrder: 3 } });
    expect(parseMethod(form({ name: "Cheque", kind: "CHEQUE" })).ok).toBe(false);
  });

  it("tolera tramos ausentes o mal formados al leer del servidor", () => {
    expect(readTiers(undefined)).toEqual([]);
    expect(readTiers([{ up_to_minutes: 20, price_clp: 500 }, { x: 1 }])).toEqual([{ up_to_minutes: 20, price_clp: 500 }]);
  });
});
