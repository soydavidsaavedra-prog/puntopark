import type { SupabaseClient } from "@supabase/supabase-js";
import { readTiers } from "@/lib/tariffForm";
import { describeError, type QueryProblem } from "@/lib/errors";
import { modeFilter, PAGE_SIZE, rangeOf, type STAY_MODE, type STAY_STATUS } from "@/lib/filters";
import type { Component, EvaluationStatus } from "@/lib/performance";

/**
 * Consultas del panel. Todas son de lectura, con la sesión de quien navega: lo que cada
 * rol ve lo decide RLS. Las columnas y relaciones salen de supabase/migrations.
 */
export interface Result<T> {
  data: T;
  problem: QueryProblem | null;
}

export interface Paged<T> {
  rows: T[];
  total: number | null;
}

const name = "display_name";

/**
 * Resultado de una consulta paginada. Pedir una página después de la última (por ejemplo
 * con un enlace antiguo) hace que PostgREST responda PGRST103: es una página vacía, no un error.
 */
function paged<T>(data: unknown, error: { code?: string; message?: string } | null, count: number | null): Result<Paged<T>> {
  if (error?.code === "PGRST103") return { data: { rows: [], total: null }, problem: null };
  return { data: { rows: (data ?? []) as T[], total: count }, problem: describeError(error) };
}

/** Periodo de una consulta: [from, to) sobre la columna [field]. */
export interface DateRange<F extends string = string> {
  field: F;
  from: Date | null;
  to: Date | null;
}

/** Aplica [from, to) a una consulta de PostgREST. */
function inRange<Q extends { gte: (c: string, v: string) => Q; lt: (c: string, v: string) => Q }>(q: Q, r: DateRange | undefined): Q {
  if (r?.from) q = q.gte(r.field, r.from.toISOString());
  if (r?.to) q = q.lt(r.field, r.to.toISOString());
  return q;
}

export type StayRow = {
  id: string; public_code: string; plate: string; status: "ACTIVE" | "CLOSED" | "VOIDED"; type: string;
  entry_at: string; exit_at: string | null; total_clp: number | null; paid_clp: number; balance_clp: number | null;
  tariff_snapshot: string; void_reason: string | null;
  entry_user: { display_name: string } | null; exit_user: { display_name: string } | null;
  entry_device: { name: string } | null;
};

export async function listStays(
  supabase: SupabaseClient,
  f: {
    page: number; plate: string; status: (typeof STAY_STATUS)[number]; mode: (typeof STAY_MODE)[number];
    range?: DateRange<"entry_at" | "exit_at">;
    /** Estadías que no se listan (p. ej. en pausa por anulación). */
    exclude?: string[];
  },
): Promise<Result<Paged<StayRow>>> {
  let q = supabase
    .from("stay")
    .select(
      `id, public_code, plate, status, type, entry_at, exit_at, total_clp, paid_clp, balance_clp, tariff_snapshot, void_reason,
       entry_user:profile!stay_entry_user_id_fkey(${name}), exit_user:profile!stay_exit_user_id_fkey(${name}),
       entry_device:device!stay_entry_device_id_fkey(name)`,
      { count: "exact" },
    )
    .order(f.range?.field ?? "entry_at", { ascending: false, nullsFirst: false });
  if (f.plate) q = q.ilike("plate", `%${f.plate}%`);
  q = inRange(q, f.range);
  if (f.status !== "todos") q = q.eq("status", f.status);
  if (f.exclude?.length) q = q.not("id", "in", `(${f.exclude.join(",")})`);
  const m = modeFilter(f.mode);
  if (m && "like" in m) q = q.like("tariff_snapshot", m.like);
  if (m && "notLike" in m) q = q.not("tariff_snapshot", "like", m.notLike);
  const [from, to] = rangeOf(f.page);
  const { data, error, count } = await q.range(from, to);
  return paged<StayRow>(data, error, count);
}

export type PaymentRow = {
  id: string; amount_clp: number; method_name: string; method_kind: string; verification: string; status: string;
  reference: string | null; paid_at: string; shift_ref: string | null; user_id: string | null;
  stay: { plate: string; public_code: string } | null; user: { display_name: string } | null; device: { name: string } | null;
};

export async function listPayments(supabase: SupabaseClient, page: number, status: string, range?: DateRange<"paid_at">): Promise<Result<Paged<PaymentRow>>> {
  let q = supabase
    .from("payment")
    .select(
      `id, amount_clp, method_name, method_kind, verification, status, reference, paid_at, shift_ref, user_id,
       stay:stay!payment_stay_id_fkey(plate, public_code), user:profile!payment_user_id_fkey(${name}),
       device:device!payment_device_id_fkey(name)`,
      { count: "exact" },
    )
    .order("paid_at", { ascending: false });
  if (status !== "todos") q = q.eq("status", status);
  q = inRange(q, range);
  const [from, to] = rangeOf(page);
  const { data, error, count } = await q.range(from, to);
  return paged<PaymentRow>(data, error, count);
}

export type VoidRow = {
  id: string; amount_clp: number; reason: string; voided_at: string; authorization_status: string;
  user: { display_name: string } | null; stay: { plate: string; public_code: string } | null;
};

export async function listVoids(supabase: SupabaseClient, page = 1, range?: DateRange<"voided_at">): Promise<Result<Paged<VoidRow>>> {
  let q = supabase
    .from("payment_void")
    .select(
      `id, amount_clp, reason, voided_at, authorization_status, user:profile!payment_void_user_id_fkey(${name}),
             stay:stay!payment_void_stay_id_fkey(plate, public_code)`,
      { count: "exact" },
    )
    .order("voided_at", { ascending: false });
  q = inRange(q, range);
  const [from, to] = rangeOf(page);
  const { data, error, count } = await q.range(from, to);
  return paged<VoidRow>(data, error, count);
}

export type CashMovementRow = {
  id: string; type: "DEPOSIT" | "WITHDRAWAL" | "ADJUSTMENT" | "EXPENSE"; amount_clp: number; reason: string; moved_at: string;
  shift_id: string; operation_id: string; user_id: string | null; submitted_by: string; user: { display_name: string } | null;
};

export async function listCashMovements(supabase: SupabaseClient, page = 1, range?: DateRange<"moved_at">): Promise<Result<Paged<CashMovementRow>>> {
  let q = supabase
    .from("cash_movement")
    .select(
      `id, type, amount_clp, reason, moved_at, shift_id, operation_id, user_id, submitted_by,
             user:profile!cash_movement_user_id_fkey(${name})`,
      { count: "exact" },
    )
    .order("moved_at", { ascending: false });
  q = inRange(q, range);
  const [from, to] = rangeOf(page);
  const { data, error, count } = await q.range(from, to);
  return paged<CashMovementRow>(data, error, count);
}

export type ShiftRow = {
  id: string; status: "OPEN" | "CLOSED"; opened_at: string; opening_float_clp: number; closed_at: string | null;
  expected_cash_clp: number | null; declared_cash_clp: number | null; difference_clp: number | null; close_note: string | null;
  opener: { display_name: string } | null; closer: { display_name: string } | null; device: { name: string } | null;
};

export async function listShifts(
  supabase: SupabaseClient,
  page: number,
  status: string,
  range?: DateRange<"opened_at" | "closed_at">,
): Promise<Result<Paged<ShiftRow>>> {
  let q = supabase
    .from("shift")
    .select(
      `id, status, opened_at, opening_float_clp, closed_at, expected_cash_clp, declared_cash_clp, difference_clp, close_note,
       opener:profile!shift_opened_by_fkey(${name}), closer:profile!shift_closed_by_fkey(${name}),
       device:device!shift_device_id_fkey(name)`,
      { count: "exact" },
    )
    .order(range?.field ?? "opened_at", { ascending: false, nullsFirst: false });
  if (status !== "todos") q = q.eq("status", status);
  q = inRange(q, range);
  const [from, to] = rangeOf(page);
  const { data, error, count } = await q.range(from, to);
  return paged<ShiftRow>(data, error, count);
}

/** Cobros vigentes por turno (referencia de texto `payment.shift_ref` = `shift.id`), leyendo todas las filas por tramos. */
export async function paymentsForShifts(supabase: SupabaseClient, shiftIds: string[]): Promise<Result<Map<string, { count: number; total: number }>>> {
  const out = new Map<string, { count: number; total: number }>();
  if (shiftIds.length === 0) return { data: out, problem: null };
  const chunk = 1000;
  for (let from = 0; from < 50_000; from += chunk) {
    const { data, error } = await supabase
      .from("payment")
      .select("id, shift_ref, amount_clp")
      .in("shift_ref", shiftIds)
      .eq("status", "CONFIRMED")
      .order("id")
      .range(from, from + chunk - 1);
    if (error) return { data: new Map(), problem: describeError(error) };
    const rows = (data ?? []) as { shift_ref: string; amount_clp: number }[];
    for (const p of rows) {
      const cur = out.get(p.shift_ref) ?? { count: 0, total: 0 };
      out.set(p.shift_ref, { count: cur.count + 1, total: cur.total + p.amount_clp });
    }
    if (rows.length < chunk) return { data: out, problem: null };
  }
  return { data: new Map(), problem: { kind: "otro", message: "Demasiados pagos para sumar por caja; no se muestra una suma incompleta." } };
}

export type AuthRequestRow = {
  id: string; request_type: string; reason: string; status: string; requested_at: string; decided_at: string | null;
  decision_note: string | null; requested_by: string;
  requester: { display_name: string } | null; decider: { display_name: string } | null;
  stay: { plate: string; public_code: string } | null; payment: { amount_clp: number; method_name: string } | null;
  /** Lo exacto que se pide (patente nueva, saldo máximo): `requestDetail` lo explica. */
  payload?: Record<string, unknown> | null;
  /** Solo con P21: cuándo la aplicó el teléfono y con qué operación. */
  applied_at?: string | null; expires_at?: string | null;
};

export interface AuthRequestFilter {
  status: string;
  type: string;
  from: Date | null;
  to: Date | null;
  page: number;
}

type AuthPageRow = {
  id: string; request_type: string; reason: string; status: string; requested_at: string; decided_at: string | null;
  decision_note: string | null; requested_by: string; requester_name: string | null; decider_name: string | null;
  payload: Record<string, unknown> | null; stay_plate: string | null; stay_public_code: string | null; payment_amount_clp: number | null; payment_method_name: string | null;
  applied_at: string | null; expires_at: string | null; total_count: number;
};

/**
 * Bandeja de solicitudes. Con P21 usa `authorization_requests_page`: estado efectivo (vencida,
 * aplicada), filtros de tipo y fecha de solicitud y paginación, todo en el servidor. Sin P21,
 * la tabla con el estado guardado (sin «Aplicada» ni «Vencida» calculadas); `effective` lo dice.
 */
export async function listAuthorizationRequests(
  supabase: SupabaseClient,
  f: AuthRequestFilter,
): Promise<Result<Paged<AuthRequestRow>> & { effective: boolean }> {
  const [offset] = rangeOf(f.page);
  const rpc = await supabase.rpc("authorization_requests_page", {
    p_status: f.status === "todos" ? null : f.status,
    p_type: f.type === "todos" ? null : f.type,
    p_from: f.from?.toISOString() ?? null,
    p_to: f.to?.toISOString() ?? null,
    p_limit: PAGE_SIZE,
    p_offset: offset,
  });
  if (!isMissingOnServer(rpc.error)) {
    const rows = (rpc.data ?? []) as AuthPageRow[];
    return {
      effective: true,
      problem: describeError(rpc.error),
      data: {
        // Una página vacía después de la última no trae el total: no se inventa.
        total: rows[0]?.total_count ?? (f.page === 1 && !rpc.error ? 0 : null),
        rows: rows.map((r) => ({
          id: r.id, request_type: r.request_type, reason: r.reason, status: r.status, requested_at: r.requested_at,
          decided_at: r.decided_at, decision_note: r.decision_note, requested_by: r.requested_by,
          requester: r.requester_name ? { display_name: r.requester_name } : null,
          decider: r.decider_name ? { display_name: r.decider_name } : null,
          stay: r.stay_plate ? { plate: r.stay_plate, public_code: r.stay_public_code ?? "" } : null,
          payment: r.payment_amount_clp !== null ? { amount_clp: r.payment_amount_clp, method_name: r.payment_method_name ?? "" } : null,
          applied_at: r.applied_at, expires_at: r.expires_at, payload: r.payload,
        })),
      },
    };
  }
  let q = supabase
    .from("authorization_request")
    .select(
      `id, request_type, reason, status, requested_at, decided_at, decision_note, requested_by, payload,
       requester:profile!authorization_request_requested_by_fkey(${name}), decider:profile!authorization_request_decided_by_fkey(${name}),
       stay:stay!authorization_request_stay_id_fkey(plate, public_code), payment:payment!authorization_request_payment_id_fkey(amount_clp, method_name)`,
      { count: "exact" },
    )
    .order("requested_at", { ascending: false });
  if (f.status !== "todos") q = q.eq("status", f.status);
  if (f.type !== "todos") q = q.eq("request_type", f.type);
  if (f.from) q = q.gte("requested_at", f.from.toISOString());
  if (f.to) q = q.lt("requested_at", f.to.toISOString());
  const [from, to] = rangeOf(f.page);
  const { data, error, count } = await q.range(from, to);
  return { ...paged<AuthRequestRow>(data, error, count), effective: false };
}

export type AuthRuleRow = { request_type: string; supervisor_may_decide: boolean; updated_at: string; updater: { display_name: string } | null };

export async function listAuthorizationRules(supabase: SupabaseClient): Promise<Result<AuthRuleRow[]>> {
  const { data, error } = await supabase
    .from("authorization_rule")
    .select(`request_type, supervisor_may_decide, updated_at, updater:profile!authorization_rule_updated_by_fkey(${name})`);
  return { data: (data ?? []) as unknown as AuthRuleRow[], problem: describeError(error) };
}

export type IncidentRow = {
  id: string; type: string; description: string; status: "OPEN" | "RESOLVED"; created_at: string; resolved_at: string | null;
  resolution: string | null; reporter: { display_name: string } | null; resolver: { display_name: string } | null;
  stay: { plate: string; public_code: string } | null;
  /** Para saber si trata de algo de quien mira (RLS puede ocultarlas: entonces no es suya). */
  operation: { submitted_by: string; actor_user_id: string | null } | null; payment: { user_id: string | null } | null;
};

export async function listIncidents(
  supabase: SupabaseClient,
  status: string,
  page = 1,
  range?: DateRange<"created_at" | "resolved_at">,
): Promise<Result<Paged<IncidentRow>>> {
  let q = supabase
    .from("incident")
    .select(
      `id, type, description, status, created_at, resolved_at, resolution,
       reporter:profile!incident_reported_by_fkey(${name}), resolver:profile!incident_resolved_by_fkey(${name}),
       stay:stay!incident_stay_id_fkey(plate, public_code),
       operation:operation!incident_operation_id_fkey(submitted_by, actor_user_id), payment:payment!incident_payment_id_fkey(user_id)`,
      { count: "exact" },
    )
    .order(range?.field ?? "created_at", { ascending: false, nullsFirst: false });
  if (status !== "todos") q = q.eq("status", status);
  q = inRange(q, range);
  const [from, to] = rangeOf(page);
  const { data, error, count } = await q.range(from, to);
  return paged<IncidentRow>(data, error, count);
}

export type AuditRow = { id: number; at: string; actor_id: string | null; db_role: string; table_name: string; row_id: string; action: string; new_row: unknown };

export async function listAudit(supabase: SupabaseClient, table: string, page: number, range?: DateRange<"at">): Promise<Result<Paged<AuditRow>>> {
  let q = supabase
    .from("audit_log")
    .select("id, at, actor_id, db_role, table_name, row_id, action, new_row", { count: "exact" })
    .order("at", { ascending: false });
  if (table !== "todas") q = q.eq("table_name", table);
  q = inRange(q, range);
  const [from, to] = rangeOf(page);
  const { data, error, count } = await q.range(from, to);
  return paged<AuditRow>(data, error, count);
}

export type OperationRow = {
  id: string; type: string; result: "ACCEPTED" | "CONFLICT" | "REJECTED"; result_note: string | null; occurred_at: string;
  received_at: string; client_seq: number | null; device: { name: string } | null; submitter: { display_name: string } | null;
};

export async function listOperations(
  supabase: SupabaseClient,
  result: string,
  page: number,
  range?: DateRange<"received_at" | "occurred_at">,
): Promise<Result<Paged<OperationRow>>> {
  let q = supabase
    .from("operation")
    .select(
      `id, type, result, result_note, occurred_at, received_at, client_seq, device:device!operation_device_id_fkey(name),
       submitter:profile!operation_submitted_by_fkey(${name})`,
      { count: "exact" },
    )
    .order(range?.field ?? "received_at", { ascending: false });
  if (result !== "todos") q = q.eq("result", result);
  q = inRange(q, range);
  const [from, to] = rangeOf(page);
  const { data, error, count } = await q.range(from, to);
  return paged<OperationRow>(data, error, count);
}

export type ProfileRow = { id: string; display_name: string; role: string; active: boolean; created_at: string };
export type DeviceRow = { id: string; name: string; registered_at: string; active: boolean; registrar: { display_name: string } | null };
export type MethodRow = { id: string; name: string; kind: string; active: boolean; sort_order: number };

export async function listProfiles(supabase: SupabaseClient): Promise<Result<ProfileRow[]>> {
  const { data, error } = await supabase.from("profile").select("id, display_name, role, active, created_at").order("display_name");
  return { data: (data ?? []) as ProfileRow[], problem: describeError(error) };
}

export async function listDevices(supabase: SupabaseClient): Promise<Result<DeviceRow[]>> {
  const { data, error } = await supabase
    .from("device")
    .select(`id, name, registered_at, active, registrar:profile!device_registered_by_fkey(${name})`)
    .order("registered_at", { ascending: false });
  return { data: (data ?? []) as unknown as DeviceRow[], problem: describeError(error) };
}

export async function listPaymentMethods(supabase: SupabaseClient): Promise<Result<MethodRow[]>> {
  const { data, error } = await supabase.from("payment_method").select("id, name, kind, active, sort_order").order("sort_order");
  return { data: (data ?? []) as MethodRow[], problem: describeError(error) };
}

export type TariffRow = {
  id: string; name: string; active: boolean;
  versions: {
    version: number; mode: string; unit_price_clp: number; unit_minutes: number; grace_minutes: number; grace_mode: string;
    valid_from: string; valid_to: string | null;
    /** Tramos (paso 4 del servidor). Vacío si no tiene o si el servidor aún no tiene la columna. */
    tiers: { up_to_minutes: number; price_clp: number }[];
  }[];
};

const TARIFF_VERSION_COLUMNS = "version, mode, unit_price_clp, unit_minutes, grace_minutes, grace_mode, valid_from, valid_to";

export async function listTariffs(supabase: SupabaseClient): Promise<Result<TariffRow[]> & { editable: boolean }> {
  const select = (cols: string) =>
    supabase.from("tariff").select(`id, name, active, versions:tariff_version!tariff_version_tariff_id_fkey(${cols})`).order("name");
  const withTiers = await select(`${TARIFF_VERSION_COLUMNS}, tiers`);
  // Sin el paso 4 (no existe la columna tiers): se muestra igual, pero no se puede editar.
  if (withTiers.error?.code === "42703") {
    const { data, error } = await select(TARIFF_VERSION_COLUMNS);
    const rows = ((data ?? []) as unknown as TariffRow[]).map((t) => ({ ...t, versions: t.versions.map((v) => ({ ...v, tiers: [] })) }));
    return { data: rows, problem: describeError(error), editable: false };
  }
  const rows = ((withTiers.data ?? []) as unknown as TariffRow[]).map((t) => ({
    ...t,
    versions: t.versions.map((v) => ({ ...v, tiers: readTiers(v.tiers) })),
  }));
  return { data: rows, problem: describeError(withTiers.error), editable: !withTiers.error };
}

/** Instantáneas de tarifa usadas en las últimas estadías visibles (para ver qué cobra la app). */
export async function recentSnapshots(supabase: SupabaseClient): Promise<Result<{ tariff_snapshot: string; entry_at: string }[]>> {
  const { data, error } = await supabase.from("stay").select("tariff_snapshot, entry_at").order("entry_at", { ascending: false }).limit(500);
  return { data: (data ?? []) as { tariff_snapshot: string; entry_at: string }[], problem: describeError(error) };
}

export type CountQuery = ReturnType<ReturnType<SupabaseClient["from"]>["select"]>;

/** Número de filas; null si no se pudo contar. */
export async function countRows(
  supabase: SupabaseClient,
  table: string,
  apply: (q: CountQuery) => CountQuery = (q) => q,
): Promise<Result<number | null>> {
  const { count, error } = await apply(supabase.from(table).select("id", { count: "exact", head: true }));
  return { data: error ? null : count, problem: describeError(error) };
}

export interface PaymentTotals {
  count: number;
  total: number;
  byKind: Record<string, number>;
}

/**
 * Suma de pagos vigentes desde [since], leyendo todas las filas por tramos de 1000 (límite
 * del servidor). Si hay más de [maxRows] no se devuelve una cifra incompleta: null.
 */
export async function paymentTotalsSince(
  supabase: SupabaseClient,
  since: Date | null,
  maxRows = 20_000,
  until: Date | null = null,
): Promise<Result<PaymentTotals | null>> {
  const out: PaymentTotals = { count: 0, total: 0, byKind: {} };
  const chunk = 1000;
  for (let from = 0; from < maxRows; from += chunk) {
    let q = supabase.from("payment").select("id, amount_clp, method_kind").eq("status", "CONFIRMED");
    if (since) q = q.gte("paid_at", since.toISOString());
    if (until) q = q.lt("paid_at", until.toISOString());
    const { data, error } = await q.order("id").range(from, from + chunk - 1);
    if (error) return { data: null, problem: describeError(error) };
    const rows = (data ?? []) as { amount_clp: number; method_kind: string }[];
    for (const p of rows) {
      out.count += 1;
      out.total += p.amount_clp;
      out.byKind[p.method_kind] = (out.byKind[p.method_kind] ?? 0) + p.amount_clp;
    }
    if (rows.length < chunk) return { data: out, problem: null };
  }
  return { data: null, problem: { kind: "otro", message: `Hay más de ${maxRows} pagos en el período; no se muestra una suma incompleta.` } };
}

export type DeviceActivity = { id: string; name: string; active: boolean; lastReceivedAt: string | null; lastOccurredAt: string | null };

/** Último envío recibido de cada teléfono (una consulta por teléfono; son pocos). */
export async function deviceActivity(supabase: SupabaseClient): Promise<Result<DeviceActivity[]>> {
  const devices = await supabase.from("device").select("id, name, active").order("name");
  if (devices.error) return { data: [], problem: describeError(devices.error) };
  const list = (devices.data ?? []) as { id: string; name: string; active: boolean }[];
  const results = await Promise.all(
    list.map((d) =>
      supabase.from("operation").select("received_at, occurred_at").eq("device_id", d.id).order("received_at", { ascending: false }).limit(1).maybeSingle(),
    ),
  );
  const failed = results.find((r) => r.error);
  // Si falla una consulta no se muestra «Nunca» por error: sin lista.
  if (failed) return { data: [], problem: describeError(failed.error) };
  return {
    data: list.map((d, i) => {
      const row = results[i]?.data as { received_at: string; occurred_at: string } | null | undefined;
      return { ...d, lastReceivedAt: row?.received_at ?? null, lastOccurredAt: row?.occurred_at ?? null };
    }),
    problem: null,
  };
}

/**
 * Tabla o función que el servidor aún no tiene (propuesta sin aplicar): PostgREST responde
 * PGRST205 (tabla) o PGRST202 (función); Postgres, 42P01 o 42883.
 */
export function isMissingOnServer(error: { code?: string | null } | null | undefined): boolean {
  return ["PGRST205", "PGRST202", "42P01", "42883"].includes(error?.code ?? "");
}

/** Lo que el panel sabe de algo que depende de una propuesta: si el servidor la tiene y sus filas. */
export interface Optional<T> {
  available: boolean;
  data: T;
  problem: QueryProblem | null;
}

export type MovementReviewRow = {
  movement_id: string; decision: "APPROVED" | "REJECTED"; note: string; reviewed_at: string; reviewer: { display_name: string } | null;
};

export interface MovementReviews {
  /** Revisión por movimiento. */
  reviews: Record<string, MovementReviewRow>;
  /** Operaciones de retiro o gasto que quedaron en revisión (con su incidencia). */
  flagged: string[];
}

const CASH_REVIEW_INCIDENTS = ["UNAUTHORIZED_CASH_WITHDRAWAL", "UNAUTHORIZED_CASH_EXPENSE"];

/** Retiros y gastos en revisión y sus decisiones (propuesta P17). */
export async function listMovementReviews(supabase: SupabaseClient, movements: CashMovementRow[]): Promise<Optional<MovementReviews>> {
  const empty = { reviews: {}, flagged: [] };
  if (movements.length === 0) return { available: true, data: empty, problem: null };
  const reviews = await supabase
    .from("cash_movement_review")
    .select(`movement_id, decision, note, reviewed_at, reviewer:profile!cash_movement_review_reviewed_by_fkey(${name})`)
    .in("movement_id", movements.map((m) => m.id));
  if (isMissingOnServer(reviews.error)) return { available: false, data: empty, problem: null };
  const incidents = await supabase
    .from("incident")
    .select("operation_id")
    .in("operation_id", movements.map((m) => m.operation_id))
    .in("type", CASH_REVIEW_INCIDENTS);
  const problem = describeError(reviews.error ?? incidents.error);
  const byMovement: Record<string, MovementReviewRow> = {};
  for (const r of (reviews.data ?? []) as unknown as MovementReviewRow[]) byMovement[r.movement_id] = r;
  const flagged = ((incidents.data ?? []) as { operation_id: string | null }[]).flatMap((i) => (i.operation_id ? [i.operation_id] : []));
  return { available: true, data: { reviews: byMovement, flagged }, problem };
}

export type ReconciliationRow = {
  payment_id: string; result: "RECEIVED" | "NOT_RECEIVED"; note: string; reconciled_at: string;
  reconciler: { display_name: string } | null;
};

/** Conciliación de los pagos electrónicos de la página (propuesta P18), por pago y en orden. */
export async function listReconciliations(supabase: SupabaseClient, paymentIds: string[]): Promise<Optional<Record<string, ReconciliationRow[]>>> {
  if (paymentIds.length === 0) return { available: true, data: {}, problem: null };
  const { data, error } = await supabase
    .from("payment_reconciliation")
    .select(`payment_id, result, note, reconciled_at, reconciler:profile!payment_reconciliation_reconciled_by_fkey(${name})`)
    .in("payment_id", paymentIds)
    .order("reconciled_at", { ascending: true });
  if (isMissingOnServer(error)) return { available: false, data: {}, problem: null };
  const byPayment: Record<string, ReconciliationRow[]> = {};
  for (const r of (data ?? []) as unknown as ReconciliationRow[]) (byPayment[r.payment_id] ??= []).push(r);
  return { available: true, data: byPayment, problem: describeError(error) };
}

export type MovementStateRow = {
  movement_id: string; shift_id: string; state: "CONFIRMED" | "PENDING_REVIEW" | "APPROVED_PENDING_EXECUTION" | "REJECTED";
  review_decision: "APPROVED" | "REJECTED" | null; review_note: string | null;
  executed_by: string | null; executed_at: string | null; execution_note: string | null;
};

/** Estado de cada movimiento de esas cajas según el servidor (propuesta P19), por movimiento. */
export async function listMovementStates(supabase: SupabaseClient, shiftIds: string[]): Promise<Optional<Record<string, MovementStateRow>>> {
  const ids = [...new Set(shiftIds)].slice(0, 200);
  if (ids.length === 0) return { available: true, data: {}, problem: null };
  const { data, error } = await supabase.rpc("cash_movement_states", { p_shift_ids: ids });
  if (isMissingOnServer(error)) return { available: false, data: {}, problem: null };
  const byMovement: Record<string, MovementStateRow> = {};
  for (const r of (data ?? []) as MovementStateRow[]) byMovement[r.movement_id] = r;
  return { available: true, data: byMovement, problem: describeError(error) };
}

export type ShiftCashSummaryRow = {
  shift_id: string; closed_at: string | null; cash_sales_clp: number; deposits_clp: number; adjustments_clp: number;
  withdrawals_confirmed_clp: number; expenses_confirmed_clp: number;
  pending_review_clp: number; approved_pending_execution_clp: number; rejected_clp: number;
  expected_confirmed_clp: number; declared_cash_clp: number | null; difference_vs_confirmed_clp: number | null;
  /** Efectivo confirmado cuando el servidor recibió el cierre; null si la caja sigue abierta. */
  expected_confirmed_at_close_clp: number | null;
  /** Revisiones y ejecuciones que llegaron después del cierre. */
  changes_after_close: number;
};

/** Arqueo del servidor por caja (propuesta P19): efectivo confirmado y, aparte, lo que no lo está. */
export async function shiftCashSummary(supabase: SupabaseClient, shiftIds: string[]): Promise<Optional<Record<string, ShiftCashSummaryRow>>> {
  if (shiftIds.length === 0) return { available: true, data: {}, problem: null };
  const { data, error } = await supabase.rpc("shift_cash_summary", { p_shift_ids: shiftIds.slice(0, 200) });
  if (isMissingOnServer(error)) return { available: false, data: {}, problem: null };
  const byShift: Record<string, ShiftCashSummaryRow> = {};
  for (const r of (data ?? []) as ShiftCashSummaryRow[]) byShift[r.shift_id] = r;
  return { available: true, data: byShift, problem: describeError(error) };
}

export type RetryRow = { payment_id: string; note: string; authorized_at: string; authorizer: { display_name: string } | null };

/** Nuevos intentos de cobro habilitados para esos pagos (propuesta P19), por pago. */
export async function listRetryAuthorizations(supabase: SupabaseClient, paymentIds: string[]): Promise<Optional<Record<string, RetryRow>>> {
  if (paymentIds.length === 0) return { available: true, data: {}, problem: null };
  const { data, error } = await supabase
    .from("payment_retry_authorization")
    .select(`payment_id, note, authorized_at, authorizer:profile!payment_retry_authorization_authorized_by_fkey(${name})`)
    .in("payment_id", paymentIds);
  if (isMissingOnServer(error)) return { available: false, data: {}, problem: null };
  const byPayment: Record<string, RetryRow> = {};
  for (const r of (data ?? []) as unknown as RetryRow[]) byPayment[r.payment_id] = r;
  return { available: true, data: byPayment, problem: describeError(error) };
}

export interface CloseReport {
  header: {
    shiftId: string; status: "OPEN" | "CLOSED"; deviceName: string | null; openedAt: string; openedBy: string | null;
    closedAt: string | null; closedBy: string | null; closeReceivedAt: string | null; openingFloatClp: number;
    closeNote: string | null; generatedAt: string;
  };
  vehicles: {
    entries: number; exits: number; exitsOfEarlierEntries: number; enteredStillActive: number;
    enteredExitedInOtherShift: number; voided: number; operations: Record<string, number>; pendingSyncNote: string;
  };
  breakdown: { category: string; modality: string; stayType: string; exits: number; totalClp: number; paidClp: number; balanceClp: number }[];
  paymentsByMethod: { methodName: string; methodKind: string; count: number; amountClp: number; voidedCount: number; voidedClp: number }[];
  stays: {
    stayId: string; publicCode: string; plate: string; status: "ACTIVE" | "CLOSED" | "VOIDED"; stayType: string; category: string;
    modality: string; tariffName: string | null; tariffVersion: number; entryAt: string; exitAt: string | null;
    enteredHere: boolean; exitedHere: boolean; totalClp: number | null; paidClp: number; balanceClp: number | null;
    voidReason: string | null; duplicateReason: string | null;
    payments: { paymentId: string; amountClp: number; methodName: string; methodKind: string; status: string; paidAt: string; thisShift: boolean; reconciliation: string | null }[];
  }[];
  reconciliation: {
    cashConfirmedClp: number; electronicConfirmedClp: number; electronicReceivedClp: number; electronicNotReceivedClp: number;
    electronicUnreconciledClp: number; unspecifiedClp: number; voidedPaymentsClp: number; depositsClp: number; adjustmentsClp: number;
    withdrawalsConfirmedClp: number; expensesConfirmedClp: number; pendingReviewClp: number; approvedPendingExecutionClp: number;
    rejectedClp: number; expectedCashClp: number; expectedCashAtCloseClp: number | null; changesAfterClose: number;
    declaredCashClp: number | null; differenceClp: number | null; phoneExpectedCashClp: number | null; phoneDifferenceClp: number | null;
    formula: string;
  };
  movements: { movementId: string; type: string; amountClp: number; reason: string; movedAt: string; state: string }[];
  attribution: string;
}

/** Tope de estadías del detalle en `shift_close_report`. */
export const CLOSE_REPORT_STAY_LIMIT = 500;

/** Reporte de cierre de una caja (propuesta P21). null = no existe o no es visible para quien mira. */
export async function shiftCloseReport(supabase: SupabaseClient, shiftId: string): Promise<Optional<CloseReport | null>> {
  const { data, error } = await supabase.rpc("shift_close_report", { p_shift_id: shiftId });
  if (isMissingOnServer(error)) return { available: false, data: null, problem: null };
  return { available: true, data: (data ?? null) as CloseReport | null, problem: describeError(error) };
}

/**
 * Arqueo de tarjeta de un cierre, tal como lo envió el teléfono (desde la app con arqueo de
 * tarjeta, 07-11-2026). El servidor guarda esas claves en operation.payload del cierre sin
 * validarlas; por RLS las ve el dueño y quien envió el cierre.
 * - "none": cierre sin arqueo de tarjeta (versión anterior de la app) o caja abierta.
 * - "hidden": hay cierre, pero quien mira no puede leer su envío.
 */
export type CardCount =
  | { state: "none" }
  | { state: "hidden" }
  | { state: "ok"; expectedClp: number; declaredClp: number; differenceClp: number };

export function parseCardCount(payload: unknown): CardCount {
  const p = (payload ?? {}) as Record<string, unknown>;
  const n = (v: unknown) => (typeof v === "number" && Number.isFinite(v) ? v : null);
  const expected = n(p.cardExpectedClp);
  const declared = n(p.cardDeclaredClp);
  if (expected === null || declared === null) return { state: "none" };
  return { state: "ok", expectedClp: expected, declaredClp: declared, differenceClp: declared - expected };
}

/** Lectura del arqueo de efectivo y tarjeta juntos (la misma regla que el teléfono, CardCheck). */
export function cardVerdict(cashDifference: number, cardDifference: number): string {
  const total = cashDifference + cardDifference;
  if (cashDifference === 0 && cardDifference === 0) return "Efectivo y tarjeta cuadran.";
  if (total === 0) return "Las diferencias se compensan: probable cobro registrado con el medio de pago equivocado. No falta dinero.";
  return total < 0 ? "Faltante real en el total de efectivo y tarjeta." : "Sobrante real en el total de efectivo y tarjeta.";
}

export async function shiftCardCount(supabase: SupabaseClient, shiftId: string): Promise<Result<CardCount>> {
  const shift = await supabase.from("shift").select("close_operation_id").eq("id", shiftId).maybeSingle();
  if (shift.error) return { data: { state: "none" }, problem: describeError(shift.error) };
  const opId = (shift.data as { close_operation_id: string | null } | null)?.close_operation_id;
  if (!opId) return { data: { state: "none" }, problem: null };
  const op = await supabase.from("operation").select("payload").eq("id", opId).maybeSingle();
  if (op.error) return { data: { state: "none" }, problem: describeError(op.error) };
  if (!op.data) return { data: { state: "hidden" }, problem: null };
  return { data: parseCardCount((op.data as { payload: unknown }).payload), problem: null };
}

/**
 * Solicitudes pendientes de verdad: con P21, sin las vencidas (el total de la bandeja); sin
 * P21, las que guardan ese estado.
 */
export async function countPendingRequests(supabase: SupabaseClient): Promise<Result<number | null>> {
  const rpc = await supabase.rpc("authorization_requests_page", { p_status: "PENDING_AUTHORIZATION", p_limit: 1, p_offset: 0 });
  if (isMissingOnServer(rpc.error)) return countRows(supabase, "authorization_request", (q) => q.eq("status", "PENDING_AUTHORIZATION"));
  if (rpc.error) return { data: null, problem: describeError(rpc.error) };
  const rows = (rpc.data ?? []) as { total_count: number }[];
  return { data: rows[0]?.total_count ?? 0, problem: null };
}

// ───────────────────────── Desempeño y bonos (propuesta P22) ─────────────────────────

export type PerformanceMetrics = Record<string, number | null>;

export type TeamPerformanceRow = { employee_id: string; display_name: string; role: string; active: boolean; metrics: PerformanceMetrics };

/** Una fila por persona visible para quien mira (lo decide el servidor), en [from, to). */
export async function teamPerformance(supabase: SupabaseClient, from: Date, to: Date): Promise<Optional<TeamPerformanceRow[]>> {
  const { data, error } = await supabase.rpc("team_performance", { p_from: from.toISOString(), p_to: to.toISOString() });
  if (isMissingOnServer(error)) return { available: false, data: [], problem: null };
  return { available: true, data: (data ?? []) as TeamPerformanceRow[], problem: describeError(error) };
}

export type PerformanceBucket = "day" | "week" | "month";

export interface EmployeePerformance {
  employeeId: string; employeeName: string | null; role: string | null; from: string; to: string; timezone: string;
  metrics: PerformanceMetrics;
  series: { start: string; end: string; metrics: PerformanceMetrics }[];
}

export async function employeePerformance(
  supabase: SupabaseClient, employeeId: string, from: Date, to: Date, bucket: PerformanceBucket | null,
): Promise<Optional<EmployeePerformance | null>> {
  const { data, error } = await supabase.rpc("employee_performance", {
    p_user: employeeId, p_from: from.toISOString(), p_to: to.toISOString(), p_bucket: bucket,
  });
  if (isMissingOnServer(error)) return { available: false, data: null, problem: null };
  return { available: true, data: (data ?? null) as EmployeePerformance | null, problem: describeError(error) };
}

export type BonusPlanRow = {
  id: string; name: string; eligible_roles: string[]; active: boolean; created_at: string; updated_at: string;
  updater: { display_name: string } | null;
};

export type BonusVersionRow = {
  id: string; plan_id: string; version: number; base_amount_clp: number; min_score: number; max_amount_clp: number;
  min_shifts: number; components: Component[]; note: string; created_at: string;
  creator: { display_name: string } | null;
};

/** Planes y todas sus versiones (inmutables), la más nueva primero. */
export async function listBonusPlans(supabase: SupabaseClient): Promise<Optional<{ plans: BonusPlanRow[]; versions: BonusVersionRow[] }>> {
  const empty = { plans: [], versions: [] };
  const plans = await supabase
    .from("bonus_plan")
    .select(`id, name, eligible_roles, active, created_at, updated_at, updater:profile!bonus_plan_updated_by_fkey(${name})`)
    .order("name");
  if (isMissingOnServer(plans.error)) return { available: false, data: empty, problem: null };
  if (plans.error) return { available: true, data: empty, problem: describeError(plans.error) };
  const versions = await supabase
    .from("bonus_plan_version")
    .select(`id, plan_id, version, base_amount_clp, min_score, max_amount_clp, min_shifts, components, note, created_at, creator:profile!bonus_plan_version_created_by_fkey(${name})`)
    .order("version", { ascending: false });
  return {
    available: true,
    data: { plans: (plans.data ?? []) as unknown as BonusPlanRow[], versions: (versions.data ?? []) as unknown as BonusVersionRow[] },
    problem: describeError(versions.error),
  };
}

export type BonusEvaluationRow = {
  id: string; plan_id: string; plan_version_id: string; employee_id: string; period_start: string; period_end: string;
  metrics: PerformanceMetrics;
  result: {
    eligible: boolean; notEligibleReason: string | null; score: number; minScore: number; goalAmountClp: number;
    perUnitAmountClp: number; maxAmountClp: number; capped: boolean; totalClp: number; formula: string;
    components: { kind: "GOAL" | "PER_UNIT"; metric: string; value: number; goal?: number; weight?: number; attainment?: number; amountPerUnitClp?: number; amountClp?: number }[];
  };
  estimated_clp: number; status: EvaluationStatus;
  calculated_at: string; reviewed_at: string | null; review_note: string | null; decided_at: string | null;
  decision_note: string | null; final_amount_clp: number | null;
  employee: { display_name: string; role: string } | null;
  plan: { name: string } | null;
  version: { version: number } | null;
  calculator: { display_name: string } | null;
  reviewer: { display_name: string } | null;
  decider: { display_name: string } | null;
  payment: BonusPaymentRow | BonusPaymentRow[] | null;
};

export type BonusPaymentRow = { amount_clp: number; paid_at: string; reference: string | null; note: string | null; registered_at: string };

/** El pago de una evaluación (uno a uno); PostgREST puede devolverlo como objeto o lista. */
export function paymentOf(e: Pick<BonusEvaluationRow, "payment">): BonusPaymentRow | null {
  return Array.isArray(e.payment) ? (e.payment[0] ?? null) : e.payment;
}

/** Evaluaciones visibles (RLS), filtradas por estado y por inicio del periodo evaluado en [from, to). */
export async function listBonusEvaluations(
  supabase: SupabaseClient,
  opts: { status: string; employeeId?: string | null; from: Date | null; to: Date | null; page: number },
): Promise<Optional<Paged<BonusEvaluationRow>>> {
  const [start, end] = rangeOf(opts.page);
  let q = supabase
    .from("bonus_evaluation")
    .select(
      `id, plan_id, plan_version_id, employee_id, period_start, period_end, metrics, result, estimated_clp, status, calculated_at,
       reviewed_at, review_note, decided_at, decision_note, final_amount_clp,
       employee:profile!bonus_evaluation_employee_id_fkey(${name}, role),
       plan:bonus_plan(name), version:bonus_plan_version(version),
       calculator:profile!bonus_evaluation_calculated_by_fkey(${name}),
       reviewer:profile!bonus_evaluation_reviewed_by_fkey(${name}),
       decider:profile!bonus_evaluation_decided_by_fkey(${name}),
       payment:bonus_payment(amount_clp, paid_at, reference, note, registered_at)`,
      { count: "exact" },
    )
    .order("period_start", { ascending: false })
    .order("calculated_at", { ascending: false });
  if (opts.status !== "todos") q = q.eq("status", opts.status);
  if (opts.employeeId) q = q.eq("employee_id", opts.employeeId);
  q = inRange(q, { field: "period_start", from: opts.from, to: opts.to });
  const { data, error, count } = await q.range(start, end);
  if (isMissingOnServer(error)) return { available: false, data: { rows: [], total: null }, problem: null };
  const r = paged<BonusEvaluationRow>(data, error, count);
  return { available: true, data: r.data, problem: r.problem };
}

export interface BonusPreview {
  estimate: true; periodOpen: boolean; metrics: PerformanceMetrics; result: BonusEvaluationRow["result"] & { notEligibleReason: string | null };
}

/** Estimado sin guardar nada (solo el dueño). */
export async function previewBonus(supabase: SupabaseClient, versionId: string, employeeId: string, from: Date, to: Date): Promise<Optional<BonusPreview | null>> {
  const { data, error } = await supabase.rpc("preview_bonus", {
    p_version_id: versionId, p_user: employeeId, p_from: from.toISOString(), p_to: to.toISOString(),
  });
  if (isMissingOnServer(error)) return { available: false, data: null, problem: null };
  return { available: true, data: (data ?? null) as BonusPreview | null, problem: describeError(error) };
}

// ───────────────────────── Anulaciones en pausa (paso 5) ─────────────────────────

/**
 * Estadías dentro con una anulación pedida y sin decidir (o autorizada y sin aplicar): quedan
 * en pausa, fuera de «vehículos dentro». id de estadía → hora en que se pidió. Sin el paso 5
 * en el servidor, se calcula con las solicitudes que el personal ya puede leer.
 */
export async function pausedStays(supabase: SupabaseClient): Promise<Result<Map<string, string>>> {
  const rpc = await supabase.rpc("paused_stay_ids");
  if (!rpc.error) {
    const rows = (rpc.data ?? []) as { stay_id: string; requested_at: string }[];
    return { data: new Map(rows.map((r) => [r.stay_id, r.requested_at])), problem: null };
  }
  if (!isMissingOnServer(rpc.error)) return { data: new Map(), problem: describeError(rpc.error) };
  const dayAgo = new Date(Date.now() - 24 * 3600 * 1000).toISOString();
  const { data, error } = await supabase
    .from("authorization_request")
    .select("stay_id, requested_at, status, decided_at, stay:stay!authorization_request_stay_id_fkey(status)")
    .eq("request_type", "STAY_VOID")
    .in("status", ["PENDING_AUTHORIZATION", "AUTHORIZED"]);
  if (error) return { data: new Map(), problem: describeError(error) };
  const out = new Map<string, string>();
  for (const r of (data ?? []) as unknown as {
    stay_id: string; requested_at: string; status: string; decided_at: string | null; stay: { status: string } | null;
  }[]) {
    const since = r.status === "AUTHORIZED" ? r.decided_at : r.requested_at;
    if (r.stay?.status !== "ACTIVE" || !since || since < dayAgo) continue;
    const prev = out.get(r.stay_id);
    if (!prev || r.requested_at < prev) out.set(r.stay_id, r.requested_at);
  }
  return { data: out, problem: null };
}
