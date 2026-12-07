import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import {
  boundedPeriod, describeComponent, evaluationState, METRICS, parseBonusDecision, parseBonusPayment, parseCalculation, parsePlan, parseVersion,
} from "@/lib/performance";

const ID = "11111111-1111-4111-8111-111111111111";
const PLAN = "22222222-2222-4222-8222-222222222222";

function form(fields: Record<string, string | string[]>): FormData {
  const f = new FormData();
  for (const [k, v] of Object.entries(fields)) for (const x of Array.isArray(v) ? v : [v]) f.append(k, x);
  return f;
}

const version = (extra: Record<string, string> = {}) =>
  form({
    id: ID, planId: PLAN, base: "20.000", umbral: "50", tope: "30000", turnosMin: "4", note: "Primera versión",
    uso_operations: "meta", peso_operations: "2", meta_operations: "100", tope_operations: "120",
    uso_shifts: "unidad", porUnidad_shifts: "1000", topeUnidad_shifts: "5000",
    ...extra,
  });

describe("catálogo de métricas", () => {
  it("coincide con app.performance_metric_catalog() de P22 (clave, sentido y si un plan la puede usar)", () => {
    const sql = readFileSync(resolve(__dirname, "../../supabase/migrations/20261029000200_evaluacion_y_bonos.sql"), "utf8");
    const rows = [...sql.matchAll(/\('(\w+)', '[^']*', '[^']*', '(HIGHER|LOWER|INFO)', (true|false), (true|false), '/g)].map((m) => ({
      key: m[1]!, better: m[2]!, bonusAllowed: m[3] === "true", revenue: m[4] === "true",
    }));
    expect(rows.length).toBe(23);
    expect(METRICS.map((m) => ({ key: m.key, better: m.better, bonusAllowed: m.bonusAllowed })).sort((a, b) => a.key.localeCompare(b.key))).toEqual(
      rows.map(({ key, better, bonusAllowed }) => ({ key, better, bonusAllowed })).sort((a, b) => a.key.localeCompare(b.key)),
    );
  });

  it("nada informativo se puede usar en un bono", () => {
    expect(METRICS.filter((m) => m.better === "INFO" && m.bonusAllowed)).toEqual([]);
  });

  it("el faltante de caja es informativo: se muestra, pero ningún plan lo usa", () => {
    expect(METRICS.find((m) => m.key === "cashShortageClp")).toMatchObject({ better: "INFO", bonusAllowed: false });
    const r = parseVersion(version({ uso_cashShortageClp: "meta", peso_cashShortageClp: "1", meta_cashShortageClp: "0", tolerancia_cashShortageClp: "5.000" }));
    expect(r.ok && r.value.components.some((c) => c.metric === "cashShortageClp")).toBe(false);
  });
});

describe("formularios de bonos", () => {
  it("una versión completa arma los componentes que valida el servidor", () => {
    const r = parseVersion(version());
    expect(r.ok).toBe(true);
    if (!r.ok) return;
    expect(r.value).toMatchObject({ baseAmountClp: 20000, minScore: 0.5, maxAmountClp: 30000, minShifts: 4 });
    expect(r.value.components).toEqual([
      { kind: "PER_UNIT", metric: "shifts", amountPerUnitClp: 1000, maxClp: 5000 },
      { kind: "GOAL", metric: "operations", weight: 2, goal: 100, cap: 1.2 },
    ]);
  });

  it("sin valores por defecto: cada campo vacío se rechaza", () => {
    for (const k of ["base", "umbral", "tope", "turnosMin", "note", "peso_operations", "meta_operations", "tope_operations", "porUnidad_shifts", "topeUnidad_shifts"]) {
      expect(parseVersion(version({ [k]: "" })).ok, k).toBe(false);
    }
  });

  it("límites: tope 100–200 %, umbral 0–100 %, peso > 0, monto base > 0 con metas", () => {
    expect(parseVersion(version({ tope_operations: "99" })).ok).toBe(false);
    expect(parseVersion(version({ tope_operations: "201" })).ok).toBe(false);
    expect(parseVersion(version({ tope_operations: "200" })).ok).toBe(true);
    expect(parseVersion(version({ umbral: "101" })).ok).toBe(false);
    expect(parseVersion(version({ peso_operations: "0" })).ok).toBe(false);
    expect(parseVersion(version({ base: "0" })).ok).toBe(false);
    expect(parseVersion(version({ porUnidad_shifts: "10,5" })).ok).toBe(false);
  });

  it("un plan no puede medir solo cobros y necesita al menos un componente", () => {
    const onlyRevenue = form({
      id: ID, planId: PLAN, base: "1000", umbral: "0", tope: "1000", turnosMin: "0", note: "Solo cobros",
      uso_revenueTotalClp: "meta", peso_revenueTotalClp: "1", meta_revenueTotalClp: "100000", tope_revenueTotalClp: "100",
    });
    expect(parseVersion(onlyRevenue)).toEqual({ ok: false, error: expect.stringMatching(/solo cobros/) });
    expect(parseVersion(form({ id: ID, planId: PLAN, base: "1", umbral: "0", tope: "1", turnosMin: "0", note: "Nada" })).ok).toBe(false);
  });

  it("el pago por unidad es solo para turnos, ingresos, salidas u operaciones", () => {
    expect(parseVersion(version({ uso_hoursWorked: "unidad" })).ok).toBe(false);
  });

  it("plan: nombre, al menos un rol permitido y estado explícito", () => {
    expect(parsePlan(form({ id: ID, name: "Bono mensual", roles: ["EMPLOYEE", "OWNER"], active: "true" }))).toEqual({
      ok: true, value: { id: ID, name: "Bono mensual", eligibleRoles: ["EMPLOYEE"], active: true },
    });
    expect(parsePlan(form({ id: ID, name: "Bono", roles: ["OWNER"], active: "true" })).ok).toBe(false);
    expect(parsePlan(form({ id: ID, name: "Bono", roles: ["EMPLOYEE"] })).ok).toBe(false);
  });

  it("cálculo: periodo de días completos de Santiago", () => {
    const r = parseCalculation(form({ id: ID, version: PLAN, persona: ID, desde: "2026-10-01", hasta: "2026-10-31" }));
    expect(r.ok && [r.value.from.toISOString(), r.value.to.toISOString()]).toEqual(["2026-10-01T03:00:00.000Z", "2026-11-01T03:00:00.000Z"]);
    expect(parseCalculation(form({ id: ID, version: PLAN, persona: ID, desde: "2026-10-31", hasta: "2026-10-01" })).ok).toBe(false);
  });

  it("decisión: aprobar exige escribir el monto; distinto del estimado, con nota; rechazar, con motivo", () => {
    expect(parseBonusDecision(form({ id: ID, decision: "APPROVED" }), 10500).ok).toBe(false);
    expect(parseBonusDecision(form({ id: ID, decision: "APPROVED", final: "10.500" }), 10500)).toMatchObject({ ok: true, value: { finalAmountClp: 10500 } });
    expect(parseBonusDecision(form({ id: ID, decision: "APPROVED", final: "9000" }), 10500).ok).toBe(false);
    expect(parseBonusDecision(form({ id: ID, decision: "APPROVED", final: "9000", note: "Ajuste acordado" }), 10500).ok).toBe(true);
    expect(parseBonusDecision(form({ id: ID, decision: "REJECTED" }), 10500).ok).toBe(false);
    expect(parseBonusDecision(form({ id: ID, decision: "REJECTED", note: "No cumple" }), 10500)).toMatchObject({ ok: true, value: { finalAmountClp: null } });
  });

  it("pago: fecha local y no en el futuro", () => {
    const now = new Date("2026-10-29T18:00:00Z");
    const r = parseBonusPayment(form({ id: ID, evaluationId: PLAN, fechaPago: "2026-10-29", horaPago: "09:30" }), now);
    expect(r.ok && r.value.paidAt.toISOString()).toBe("2026-10-29T12:30:00.000Z");
    expect(parseBonusPayment(form({ id: ID, evaluationId: PLAN, fechaPago: "2026-10-30" }), now).ok).toBe(false);
    expect(parseBonusPayment(form({ id: ID, evaluationId: PLAN, fechaPago: "2026-10-29", horaPago: "25:00" }), now).ok).toBe(false);
  });
});

describe("textos de bonos", () => {
  it("aprobado no es pagado", () => {
    expect(evaluationState("APPROVED", false).text).toBe("Aprobado, sin pagar");
    expect(evaluationState("APPROVED", true).text).toBe("Pagado");
    expect(evaluationState("CALCULATED", false).text).toMatch(/falta revisión/);
  });

  it("describe cada regla en palabras", () => {
    expect(describeComponent({ kind: "GOAL", metric: "operations", weight: 2, goal: 100, cap: 1.2 })).toBe("Ingresos + salidas, peso 2: meta 100, cumplimiento hasta 120 %");
    expect(describeComponent({ kind: "PER_UNIT", metric: "shifts", amountPerUnitClp: 1000, maxClp: 5000 })).toMatch(/\$1\.000 por unidad, hasta \$5\.000/);
  });
});

describe("periodo de desempeño", () => {
  const now = new Date("2026-10-29T15:00:00Z");
  it("sin fechas es este mes; necesita inicio y fin", () => {
    expect(boundedPeriod({}, now)).toMatchObject({ desde: "2026-10-01", hasta: "2026-10-29", error: null });
    expect(boundedPeriod({ desde: "2026-10-01" }, now)).toMatchObject({ desde: "2026-10-01", hasta: "2026-10-29", error: expect.stringMatching(/Desde.*Hasta/) });
    expect(boundedPeriod({ desde: "2026-09-01", hasta: "2026-09-30" }, now)).toMatchObject({ desde: "2026-09-01", error: null });
    expect(boundedPeriod({ desde: "2024-01-01", hasta: "2026-01-01" }, now).error).toMatch(/400 días/);
  });
});
