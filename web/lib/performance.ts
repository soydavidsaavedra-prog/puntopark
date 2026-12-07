import type { Parsed } from "./decisions";
import { formatClp } from "./format";
import { addDays, parseDay, readPeriod, startOfLocalDay, type Period } from "./period";

/**
 * Evaluación de desempeño y bonos (propuesta P22). El catálogo repite el de
 * `app.performance_metric_catalog()`: qué mide cada métrica, si más es mejor y si un plan la
 * puede usar. Las informativas (INFO) no se pueden penalizar: pueden ser fallas técnicas,
 * anulaciones pedidas por la propia persona o problemas ajenos.
 */
export type Better = "HIGHER" | "LOWER" | "INFO";
export type MetricGroup = "productividad" | "cobros" | "caja" | "informativo";

export interface MetricDef {
  key: string;
  label: string;
  unit: "turnos" | "horas" | "vehículos" | "operaciones" | "CLP" | "solicitudes" | "incidencias";
  better: Better;
  bonusAllowed: boolean;
  group: MetricGroup;
  /** De qué evento sale y por qué fecha se cuenta. */
  source: string;
}

export const METRICS: readonly MetricDef[] = [
  { key: "shifts", label: "Turnos abiertos", unit: "turnos", better: "HIGHER", bonusAllowed: true, group: "productividad", source: "Cajas que abrió, por fecha de apertura" },
  { key: "hoursWorked", label: "Horas de turno", unit: "horas", better: "HIGHER", bonusAllowed: true, group: "productividad", source: "Cajas cerradas: cierre − apertura" },
  { key: "entries", label: "Ingresos registrados", unit: "vehículos", better: "HIGHER", bonusAllowed: true, group: "productividad", source: "Estadías que ingresó, por fecha de entrada, sin anuladas" },
  { key: "exits", label: "Salidas procesadas", unit: "vehículos", better: "HIGHER", bonusAllowed: true, group: "productividad", source: "Estadías que cerró, por fecha de salida" },
  { key: "operations", label: "Ingresos + salidas", unit: "operaciones", better: "HIGHER", bonusAllowed: true, group: "productividad", source: "Ingresos + salidas" },
  { key: "operationsPerShift", label: "Operaciones por turno", unit: "operaciones", better: "HIGHER", bonusAllowed: true, group: "productividad", source: "Operaciones / turnos" },
  { key: "revenueCashClp", label: "Cobros en efectivo", unit: "CLP", better: "HIGHER", bonusAllowed: true, group: "cobros", source: "Cobros vigentes que hizo, por fecha de pago" },
  { key: "revenueElectronicClp", label: "Cobros electrónicos", unit: "CLP", better: "HIGHER", bonusAllowed: true, group: "cobros", source: "Cobros vigentes que hizo, por fecha de pago" },
  { key: "revenueTotalClp", label: "Cobros vigentes", unit: "CLP", better: "HIGHER", bonusAllowed: true, group: "cobros", source: "Cobros vigentes que hizo, por fecha de pago" },
  { key: "revenueUnspecifiedClp", label: "Cobros sin clasificar", unit: "CLP", better: "INFO", bonusAllowed: false, group: "cobros", source: "Cobros sin método conocido" },
  { key: "electronicReceivedClp", label: "Electrónicos recibidos", unit: "CLP", better: "INFO", bonusAllowed: false, group: "cobros", source: "Conciliación: recibido" },
  { key: "electronicNotReceivedClp", label: "Electrónicos no recibidos", unit: "CLP", better: "INFO", bonusAllowed: false, group: "cobros", source: "Conciliación: no recibido" },
  { key: "electronicUnreconciledClp", label: "Electrónicos sin conciliar", unit: "CLP", better: "INFO", bonusAllowed: false, group: "cobros", source: "Sin conciliación todavía" },
  { key: "cashShortageClp", label: "Faltante de caja al cierre", unit: "CLP", better: "INFO", bonusAllowed: false, group: "caja", source: "Cajas que abrió y cerraron en el periodo: esperado por el servidor − declarado" },
  { key: "cashOverageClp", label: "Sobrante de caja al cierre", unit: "CLP", better: "INFO", bonusAllowed: false, group: "caja", source: "Cajas que abrió y cerraron en el periodo" },
  { key: "shiftsStillOpen", label: "Turnos sin cerrar", unit: "turnos", better: "INFO", bonusAllowed: false, group: "informativo", source: "Cajas que abrió y siguen abiertas" },
  { key: "entriesVoided", label: "Ingresos luego anulados", unit: "vehículos", better: "INFO", bonusAllowed: false, group: "informativo", source: "Estadías que registró y se anularon" },
  { key: "voidedPaymentsClp", label: "Cobros anulados", unit: "CLP", better: "INFO", bonusAllowed: false, group: "informativo", source: "Cobros suyos anulados" },
  { key: "stayVoids", label: "Anulaciones de estadía hechas", unit: "operaciones", better: "INFO", bonusAllowed: false, group: "informativo", source: "Anulaciones aceptadas que envió" },
  { key: "authorizationRequests", label: "Autorizaciones pedidas", unit: "solicitudes", better: "INFO", bonusAllowed: false, group: "informativo", source: "Solicitudes que pidió" },
  { key: "unauthorizedActions", label: "Acciones sin autorización pedida", unit: "operaciones", better: "INFO", bonusAllowed: false, group: "informativo", source: "Envíos marcados «requería autorización»" },
  { key: "syncProblems", label: "Envíos con conflicto o rechazo", unit: "operaciones", better: "INFO", bonusAllowed: false, group: "informativo", source: "Envíos del teléfono con conflicto o rechazo (pueden ser fallas técnicas)" },
  { key: "incidentsLinked", label: "Incidencias ligadas a sus envíos", unit: "incidencias", better: "INFO", bonusAllowed: false, group: "informativo", source: "Incidencias de sus envíos (pueden ser ajenas)" },
];

export const GROUP_LABEL: Record<MetricGroup, string> = {
  productividad: "Turnos y operaciones",
  cobros: "Cobros por método",
  caja: "Control de caja",
  informativo: "Informativo (no penaliza)",
};

/** Métricas que un plan puede usar como meta. */
export const GOAL_METRICS = METRICS.filter((m) => m.bonusAllowed);
/** Métricas que un plan puede pagar por unidad. */
export const PER_UNIT_METRICS = ["shifts", "entries", "exits", "operations"] as const;

export function metricDef(key: string): MetricDef | undefined {
  return METRICS.find((m) => m.key === key);
}

export type Metrics = Record<string, number | null | undefined>;

export function formatMetric(key: string, value: number | null | undefined): string {
  if (value === null || value === undefined) return "—";
  const def = metricDef(key);
  if (def?.unit === "CLP") return formatClp(value);
  if (def?.unit === "horas" || key === "operationsPerShift") return value.toLocaleString("es-CL", { maximumFractionDigits: 1 });
  return value.toLocaleString("es-CL");
}

// ───────────────────────── Formularios ─────────────────────────

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const ROLES = ["EMPLOYEE", "SUPERVISOR"] as const;

function text(form: FormData, key: string): string {
  const v = form.get(key);
  return typeof v === "string" ? v.trim() : "";
}

function uuid(form: FormData, key: string): string | null {
  const v = text(form, key);
  return UUID.test(v) ? v : null;
}

/** Número exigido (sin valor por defecto). Acepta «1.500» o «1500» para pesos. */
function num(form: FormData, key: string, opts: { integer?: boolean; clp?: boolean } = {}): number | null {
  let v = text(form, key);
  if (v === "") return null;
  if (opts.clp) v = v.replace(/\./g, "");
  v = v.replace(",", ".");
  if (!/^-?\d+(\.\d+)?$/.test(v)) return null;
  const n = Number(v);
  if (!Number.isFinite(n)) return null;
  if ((opts.integer || opts.clp) && !Number.isInteger(n)) return null;
  return n;
}

export interface PlanInput {
  id: string;
  name: string;
  eligibleRoles: string[];
  active: boolean;
}

export function parsePlan(form: FormData): Parsed<PlanInput> {
  const id = uuid(form, "id");
  if (!id) return { ok: false, error: "Falta el identificador del plan; recarga la página." };
  const name = text(form, "name");
  if (name.length < 3 || name.length > 80) return { ok: false, error: "El nombre del plan tiene de 3 a 80 caracteres." };
  const eligibleRoles = form.getAll("roles").filter((r): r is string => typeof r === "string" && (ROLES as readonly string[]).includes(r));
  if (eligibleRoles.length === 0) return { ok: false, error: "Elige al menos un rol que participa." };
  const active = text(form, "active");
  if (active !== "true" && active !== "false") return { ok: false, error: "Indica si el plan está activo." };
  return { ok: true, value: { id, name, eligibleRoles: [...new Set(eligibleRoles)], active: active === "true" } };
}

export type Component =
  | { kind: "GOAL"; metric: string; weight: number; goal: number; cap: number }
  | { kind: "GOAL"; metric: string; weight: number; goal: number; tolerance: number }
  | { kind: "PER_UNIT"; metric: string; amountPerUnitClp: number; maxClp: number };

export interface VersionInput {
  id: string;
  planId: string;
  baseAmountClp: number;
  minScore: number;
  maxAmountClp: number;
  minShifts: number;
  components: Component[];
  note: string;
}

/**
 * Versión de un plan desde el formulario: una fila por métrica permitida con su uso
 * (`uso_<métrica>` = no | meta | unidad) y sus campos. Todo se exige; no hay valores por
 * defecto. El servidor vuelve a validar con `app.bonus_components_error`.
 */
export function parseVersion(form: FormData): Parsed<VersionInput> {
  const id = uuid(form, "id");
  const planId = uuid(form, "planId");
  if (!id || !planId) return { ok: false, error: "Falta el plan o el identificador de la versión; recarga la página." };
  const components: Component[] = [];
  for (const m of GOAL_METRICS) {
    const use = text(form, `uso_${m.key}`);
    if (use === "" || use === "no") continue;
    if (use === "meta") {
      const weight = num(form, `peso_${m.key}`);
      const goal = num(form, `meta_${m.key}`, { clp: m.unit === "CLP" });
      if (weight === null || weight <= 0) return { ok: false, error: `${m.label}: el peso debe ser mayor que 0.` };
      if (m.better === "LOWER") {
        const tolerance = num(form, `tolerancia_${m.key}`, { clp: true });
        if (goal === null || goal < 0) return { ok: false, error: `${m.label}: indica el máximo aceptado (0 o más).` };
        if (tolerance === null || tolerance <= 0) return { ok: false, error: `${m.label}: indica la tolerancia (mayor que 0).` };
        components.push({ kind: "GOAL", metric: m.key, weight, goal, tolerance });
      } else {
        const capPct = num(form, `tope_${m.key}`);
        if (goal === null || goal <= 0) return { ok: false, error: `${m.label}: la meta debe ser mayor que 0.` };
        if (capPct === null || capPct < 100 || capPct > 200) return { ok: false, error: `${m.label}: el tope de cumplimiento va de 100 % a 200 %.` };
        components.push({ kind: "GOAL", metric: m.key, weight, goal, cap: capPct / 100 });
      }
    } else if (use === "unidad") {
      if (!(PER_UNIT_METRICS as readonly string[]).includes(m.key)) return { ok: false, error: `${m.label} no se puede pagar por unidad.` };
      const amountPerUnitClp = num(form, `porUnidad_${m.key}`, { clp: true });
      const maxClp = num(form, `topeUnidad_${m.key}`, { clp: true });
      if (amountPerUnitClp === null || amountPerUnitClp <= 0) return { ok: false, error: `${m.label}: el monto por unidad debe ser mayor que 0.` };
      if (maxClp === null || maxClp <= 0) return { ok: false, error: `${m.label}: indica el tope de este componente.` };
      components.push({ kind: "PER_UNIT", metric: m.key, amountPerUnitClp, maxClp });
    } else {
      return { ok: false, error: `${m.label}: uso desconocido.` };
    }
  }
  if (components.length === 0) return { ok: false, error: "Elige al menos una métrica como meta o por unidad." };
  const metricsUsed = components.map((c) => metricDef(c.metric)!);
  if (metricsUsed.every((d) => d.group === "cobros")) {
    return { ok: false, error: "Un plan no puede medir solo cobros: agrega una meta de turnos, operaciones o caja." };
  }
  const baseAmountClp = num(form, "base", { clp: true });
  const minScorePct = num(form, "umbral");
  const maxAmountClp = num(form, "tope", { clp: true });
  const minShifts = num(form, "turnosMin", { integer: true });
  const hasGoal = components.some((c) => c.kind === "GOAL");
  if (baseAmountClp === null || baseAmountClp < 0) return { ok: false, error: "Indica el monto base (0 o más)." };
  if (hasGoal && baseAmountClp === 0) return { ok: false, error: "Con metas, el monto base debe ser mayor que 0." };
  if (minScorePct === null || minScorePct < 0 || minScorePct > 100) return { ok: false, error: "El umbral va de 0 % a 100 %." };
  if (maxAmountClp === null || maxAmountClp <= 0) return { ok: false, error: "Indica el tope del bono (mayor que 0)." };
  if (minShifts === null || minShifts < 0) return { ok: false, error: "Indica los turnos mínimos (0 o más)." };
  const note = text(form, "note");
  if (note.length < 3 || note.length > 500) return { ok: false, error: "Explica la versión (3 a 500 caracteres)." };
  return {
    ok: true,
    value: { id, planId, baseAmountClp, minScore: Math.round(minScorePct * 100) / 10000, maxAmountClp, minShifts, components, note },
  };
}

/** Periodo cerrado [desde, hasta+1) de días de Santiago para calcular. */
export function parseEvaluationPeriod(desde: string | null | undefined, hasta: string | null | undefined): Parsed<{ from: Date; to: Date }> {
  const d = parseDay(desde);
  const h = parseDay(hasta);
  if (!d || !h) return { ok: false, error: "Elige el primer y el último día del periodo." };
  if (h < d) return { ok: false, error: "El último día no puede ser anterior al primero." };
  const from = startOfLocalDay(d);
  const to = startOfLocalDay(addDays(h, 1));
  if (to.getTime() - from.getTime() > 400 * 24 * 3600 * 1000) return { ok: false, error: "El periodo admite hasta 400 días." };
  return { ok: true, value: { from, to } };
}

export interface CalculationInput {
  id: string;
  versionId: string;
  employeeId: string;
  from: Date;
  to: Date;
}

export function parseCalculation(form: FormData): Parsed<CalculationInput> {
  const id = uuid(form, "id");
  const versionId = uuid(form, "version");
  const employeeId = uuid(form, "persona");
  if (!id || !versionId || !employeeId) return { ok: false, error: "Elige la versión del plan y la persona." };
  const period = parseEvaluationPeriod(text(form, "desde"), text(form, "hasta"));
  if (!period.ok) return period;
  return { ok: true, value: { id, versionId, employeeId, ...period.value } };
}

export function parseReview(form: FormData): Parsed<{ id: string; note: string }> {
  const id = uuid(form, "id");
  if (!id) return { ok: false, error: "Evaluación inválida." };
  const note = text(form, "note");
  if (note.length < 3 || note.length > 500) return { ok: false, error: "Escribe la revisión (3 a 500 caracteres)." };
  return { ok: true, value: { id, note } };
}

export interface DecisionInput {
  id: string;
  decision: "APPROVED" | "REJECTED";
  finalAmountClp: number | null;
  note: string;
}

/** Aprobar exige el monto final escrito por el dueño; distinto del estimado, con nota. */
export function parseBonusDecision(form: FormData, estimatedClp: number | null): Parsed<DecisionInput> {
  const id = uuid(form, "id");
  if (!id) return { ok: false, error: "Evaluación inválida." };
  const decision = text(form, "decision");
  const note = text(form, "note");
  if (note.length > 500) return { ok: false, error: "La nota admite hasta 500 caracteres." };
  if (decision === "REJECTED") {
    if (note.length < 3) return { ok: false, error: "Escribe el motivo del rechazo." };
    return { ok: true, value: { id, decision, finalAmountClp: null, note } };
  }
  if (decision !== "APPROVED") return { ok: false, error: "Elige aprobar o rechazar." };
  const finalAmountClp = num(form, "final", { clp: true });
  if (finalAmountClp === null || finalAmountClp < 0) return { ok: false, error: "Escribe el monto final a aprobar." };
  if (estimatedClp !== null && finalAmountClp !== estimatedClp && note.length < 5) {
    return { ok: false, error: "Un monto distinto del calculado necesita una nota (5 caracteres o más)." };
  }
  return { ok: true, value: { id, decision, finalAmountClp, note } };
}

export interface PaymentInput {
  id: string;
  evaluationId: string;
  paidAt: Date;
  reference: string;
  note: string;
}

/** Fecha y hora de pago (hora de Santiago), no en el futuro. */
export function parseBonusPayment(form: FormData, now: Date = new Date()): Parsed<PaymentInput> {
  const id = uuid(form, "id");
  const evaluationId = uuid(form, "evaluationId");
  if (!id || !evaluationId) return { ok: false, error: "Evaluación inválida; recarga la página." };
  const day = parseDay(text(form, "fechaPago"));
  if (!day) return { ok: false, error: "Indica el día en que se pagó." };
  const paidAt = startOfLocalDay(day);
  const time = text(form, "horaPago");
  if (time) {
    const m = /^(\d{2}):(\d{2})$/.exec(time);
    if (!m || Number(m[1]) > 23 || Number(m[2]) > 59) return { ok: false, error: "Hora inválida (HH:MM)." };
    // Se suma desde el inicio del día local: correcto salvo la hora repetida del cambio de horario.
    paidAt.setTime(paidAt.getTime() + (Number(m[1]) * 60 + Number(m[2])) * 60_000);
  }
  if (paidAt.getTime() > now.getTime() + 5 * 60_000) return { ok: false, error: "La fecha de pago no puede estar en el futuro." };
  const reference = text(form, "reference");
  const note = text(form, "note");
  if (reference.length > 120) return { ok: false, error: "La referencia admite hasta 120 caracteres." };
  if (note.length > 500) return { ok: false, error: "La nota admite hasta 500 caracteres." };
  return { ok: true, value: { id, evaluationId, paidAt, reference, note } };
}

// ───────────────────────── Textos ─────────────────────────

export type EvaluationStatus = "CALCULATED" | "REVIEWED" | "APPROVED" | "REJECTED";

/** Estado visible: un bono aprobado no está pagado hasta que hay un pago registrado. */
export function evaluationState(status: EvaluationStatus, paid: boolean): { text: string; tone: "neutral" | "info" | "warn" | "ok" | "bad" } {
  if (status === "APPROVED") return paid ? { text: "Pagado", tone: "ok" } : { text: "Aprobado, sin pagar", tone: "warn" };
  if (status === "REVIEWED") return { text: "Revisado, falta decisión", tone: "info" };
  if (status === "REJECTED") return { text: "Rechazado", tone: "bad" };
  return { text: "Calculado, falta revisión", tone: "neutral" };
}

/** Un componente en palabras, para que el dueño y quien revisa lean la regla tal cual. */
export function describeComponent(c: Component): string {
  const def = metricDef(c.metric);
  const label = def?.label ?? c.metric;
  const value = (v: number) => formatMetric(c.metric, v);
  if (c.kind === "PER_UNIT") return `${label}: ${formatClp(c.amountPerUnitClp)} por unidad, hasta ${formatClp(c.maxClp)}`;
  if ("tolerance" in c) {
    return `${label} (menos es mejor), peso ${c.weight}: 100 % hasta ${value(c.goal)}; baja a 0 % al pasarse ${value(c.tolerance)} más`;
  }
  return `${label}, peso ${c.weight}: meta ${value(c.goal)}, cumplimiento hasta ${Math.round(c.cap * 100)} %`;
}

/**
 * Periodo de desempeño: necesita inicio y fin (el servidor no acepta periodos abiertos). Sin
 * fechas, «Este mes»; con un solo extremo o fechas inválidas, se explica y se usa «Este mes».
 */
export function boundedPeriod(params: Record<string, string | string[] | undefined>, now: Date = new Date()): Period & { from: Date; to: Date } {
  const chosen = readPeriod(params, now);
  if (chosen.from && chosen.to) {
    if (chosen.to.getTime() - chosen.from.getTime() > 400 * 24 * 3600 * 1000) {
      return { ...(readPeriod({ periodo: "mes" }, now) as Period & { from: Date; to: Date }), error: "El periodo admite hasta 400 días. Se muestra este mes." };
    }
    return chosen as Period & { from: Date; to: Date };
  }
  const month = readPeriod({ periodo: "mes" }, now) as Period & { from: Date; to: Date };
  if (chosen.error) return { ...month, error: chosen.error.replace("Se muestran todas las fechas.", "Se muestra este mes.") };
  if (chosen.from || chosen.to) return { ...month, error: "Elige «Desde» y «Hasta». Se muestra este mes." };
  return month;
}
