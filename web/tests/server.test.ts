import { beforeEach, describe, expect, it, vi } from "vitest";
import type { SupabaseClient } from "@supabase/supabase-js";
import { NextRequest } from "next/server";
import { fakeSupabase, type FakeQuery } from "./fake-supabase";

// redirect() de Next corta la ejecución lanzando; aquí lanza con el destino para comprobarlo.
vi.mock("next/navigation", () => ({
  redirect: (url: string) => {
    throw new Error(`REDIRECT ${url}`);
  },
}));
vi.mock("next/cache", () => ({ revalidatePath: vi.fn() }));

let current: ReturnType<typeof fakeSupabase>;
vi.mock("@/lib/supabase/server", () => ({ createClient: async () => current.client }));

const OWNER = { id: "00000000-0000-4000-8000-000000000001", email: "dueno@prueba.invalid" };
const profileOf = (role: string, active = true) => (q: FakeQuery) =>
  q.table === "profile"
    ? { data: { id: OWNER.id, display_name: "PRUEBA", role, active } }
    : q.table === "authorization_request"
      ? { data: { status: "PENDING_AUTHORIZATION" } }
      : q.table === "incident"
        ? { data: { status: "OPEN" } }
        : { data: [] };

beforeEach(() => {
  vi.resetModules();
});

describe("requireStaff / requireModule", () => {
  it("sin sesión manda a /login", async () => {
    current = fakeSupabase({ user: null });
    const { requireStaff } = await import("@/lib/auth");
    await expect(requireStaff()).rejects.toThrow("REDIRECT /login?motivo=sesion");
  });

  it("un empleado no entra aunque tenga sesión", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("EMPLOYEE") });
    const { requireStaff } = await import("@/lib/auth");
    await expect(requireStaff()).rejects.toThrow("REDIRECT /acceso-denegado?motivo=rol_sin_panel");
  });

  it("una cuenta inactiva o sin perfil no entra", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER", false) });
    let { requireStaff } = await import("@/lib/auth");
    await expect(requireStaff()).rejects.toThrow("motivo=inactivo");
    vi.resetModules();
    current = fakeSupabase({ user: OWNER, respond: () => ({ data: null }) });
    ({ requireStaff } = await import("@/lib/auth"));
    await expect(requireStaff()).rejects.toThrow("motivo=sin_perfil");
  });

  it("el perfil se lee con la sesión, filtrado por el usuario autenticado", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER") });
    const { requireStaff } = await import("@/lib/auth");
    const staff = await requireStaff();
    expect(staff.role).toBe("OWNER");
    const q = current.queries.find((x) => x.table === "profile")!;
    expect(q.calls).toContainEqual(["eq", "id", OWNER.id]);
  });

  it("token vencido al leer el perfil vuelve a /login", async () => {
    current = fakeSupabase({ user: OWNER, respond: () => ({ error: { code: "PGRST303", message: "JWT expired" } }) });
    const { requireStaff } = await import("@/lib/auth");
    await expect(requireStaff()).rejects.toThrow("REDIRECT /login?motivo=sesion");
  });

  it("la supervisora no abre auditoría aunque escriba la dirección", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("SUPERVISOR") });
    const { requireModule } = await import("@/lib/auth");
    await expect(requireModule("auditoria")).rejects.toThrow("REDIRECT /acceso-denegado?motivo=modulo");
    await expect(requireModule("estadias")).resolves.toMatchObject({ scope: "completo" });
    await expect(requireModule("dashboard")).resolves.toMatchObject({ scope: "limitado" });
  });
});

describe("acciones con confirmación", () => {
  const id = "3f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5b";
  const form = (v: Record<string, string>) => {
    const f = new FormData();
    for (const [k, x] of Object.entries(v)) f.set(k, x);
    return f;
  };

  it("decidir usa decide_authorization con la sesión", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("SUPERVISOR") });
    const { decideRequest } = await import("@/app/(panel)/autorizaciones/actions");
    await expect(decideRequest({ ok: false, message: null }, form({ id, decision: "REJECTED", note: "No corresponde" }))).rejects.toThrow(
      "REDIRECT /autorizaciones?hecho=REJECTED",
    );
    expect(current.rpcCalls).toEqual([["decide_authorization", { p_request_id: id, p_decision: "REJECTED", p_note: "No corresponde" }]]);
  });

  it("si el servidor niega, se muestra su motivo y nada más cambia", async () => {
    current = fakeSupabase({
      user: OWNER,
      respond: profileOf("SUPERVISOR"),
      rpc: () => ({ error: { code: "42501", message: "Sin permiso para decidir solicitudes PAYMENT_VOID" } }),
    });
    const { decideRequest } = await import("@/app/(panel)/autorizaciones/actions");
    const r = await decideRequest({ ok: false, message: null }, form({ id, decision: "AUTHORIZED" }));
    expect(r).toEqual({ ok: false, message: "Sin permiso para decidir solicitudes PAYMENT_VOID" });
  });

  it("un empleado no puede llamar la acción directamente", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("EMPLOYEE") });
    const { resolveIncident } = await import("@/app/(panel)/incidencias/actions");
    await expect(resolveIncident({ ok: false, message: null }, form({ id, note: "Revisado" }))).rejects.toThrow("REDIRECT /acceso-denegado");
    expect(current.rpcCalls).toHaveLength(0);
  });

  it("datos inválidos no llegan al servidor", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER") });
    const { resolveIncident } = await import("@/app/(panel)/incidencias/actions");
    const r = await resolveIncident({ ok: false, message: null }, form({ id, note: "x" }));
    expect(r.ok).toBe(false);
    expect(current.rpcCalls).toHaveLength(0);
  });
});

describe("consultas críticas", () => {
  const db = (respond: (q: FakeQuery) => object) => {
    current = fakeSupabase({ user: OWNER, respond });
    return current.client as unknown as SupabaseClient;
  };

  it("estadías: patente, estado, modalidad y página", async () => {
    const { listStays } = await import("@/lib/queries");
    const sb = db(() => ({ data: [], count: 0 }));
    const r = await listStays(sb, { page: 2, plate: "ABCD12", status: "ACTIVE", mode: "TRUCK" });
    const q = current.queries[0]!;
    expect(q.table).toBe("stay");
    expect(q.calls).toContainEqual(["ilike", "plate", "%ABCD12%"]);
    expect(q.calls).toContainEqual(["eq", "status", "ACTIVE"]);
    expect(q.calls).toContainEqual(["like", "tariff_snapshot", "%;qm=TRUCK%"]);
    expect(q.calls).toContainEqual(["range", 50, 99]);
    expect(r).toEqual({ data: { rows: [], total: 0 }, problem: null });
  });

  it("estadías sin modalidad excluyen la marca qm", async () => {
    const { listStays } = await import("@/lib/queries");
    await listStays(db(() => ({ data: [] })), { page: 1, plate: "", status: "todos", mode: "SIN" });
    const calls = current.queries[0]!.calls;
    expect(calls).toContainEqual(["not", "tariff_snapshot", "like", "%;qm=%"]);
    expect(calls.some(([m]) => m === "eq" || m === "ilike")).toBe(false);
  });

  it("suma de cobros lee todos los tramos y no inventa cifras", async () => {
    const { paymentTotalsSince } = await import("@/lib/queries");
    const full = Array.from({ length: 1000 }, () => ({ amount_clp: 900, method_kind: "CASH" }));
    let n = 0;
    const r = await paymentTotalsSince(
      db(() => (n++ === 0 ? { data: full } : { data: [{ amount_clp: 4000, method_kind: "ELECTRONIC" }] })),
      new Date("2026-10-27T03:00:00Z"),
    );
    expect(r.data).toEqual({ count: 1001, total: 904_000, byKind: { CASH: 900_000, ELECTRONIC: 4000 } });
    expect(current.queries[0]!.calls).toContainEqual(["eq", "status", "CONFIRMED"]);
    expect(current.queries[0]!.calls).toContainEqual(["gte", "paid_at", "2026-10-27T03:00:00.000Z"]);
    expect(current.queries[1]!.calls).toContainEqual(["range", 1000, 1999]);
  });

  it("si falla un tramo no hay suma", async () => {
    const { paymentTotalsSince } = await import("@/lib/queries");
    const r = await paymentTotalsSince(db(() => ({ error: { code: "42501", message: "permission denied" } })), new Date());
    expect(r.data).toBeNull();
    expect(r.problem?.kind).toBe("permiso");
  });

  it("un tope de filas superado no se presenta como total", async () => {
    const { paymentTotalsSince } = await import("@/lib/queries");
    const full = Array.from({ length: 1000 }, () => ({ amount_clp: 1, method_kind: "CASH" }));
    const r = await paymentTotalsSince(db(() => ({ data: full })), new Date(), 2000);
    expect(r.data).toBeNull();
    expect(r.problem?.message).toMatch(/no se muestra una suma incompleta/);
  });

  it("conteo: null si el servidor falla", async () => {
    const { countRows } = await import("@/lib/queries");
    expect((await countRows(db(() => ({ count: 7 })), "incident", (q) => q.eq("status", "OPEN"))).data).toBe(7);
    expect(current.queries[0]!.calls).toContainEqual(["select", "id", { count: "exact", head: true }]);
    expect((await countRows(db(() => ({ error: { message: "fetch failed" } })), "incident")).data).toBeNull();
  });
});

describe("casos límite de sesión y acciones", () => {
  const id = "3f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5b";
  const form = (v: Record<string, string>) => {
    const f = new FormData();
    for (const [k, x] of Object.entries(v)) f.set(k, x);
    return f;
  };
  const statusOf = (role: string, status: string | null) => (q: FakeQuery) =>
    q.table === "profile"
      ? { data: { id: OWNER.id, display_name: "PRUEBA", role, active: true } }
      : { data: status === null ? null : { status } };

  it("Auth caído no se confunde con sesión vencida", async () => {
    current = fakeSupabase({ user: OWNER, authError: { name: "AuthRetryableFetchError", message: "fetch failed", status: 0 } });
    const { requireStaff } = await import("@/lib/auth");
    await expect(requireStaff()).rejects.toThrow("No se pudo conectar con el servidor.");
  });

  it("una acción con la sesión vencida manda a /login sin llamar al servidor", async () => {
    current = fakeSupabase({ user: null });
    const { decideRequest } = await import("@/app/(panel)/autorizaciones/actions");
    await expect(decideRequest({ ok: false, message: null }, form({ id, decision: "AUTHORIZED" }))).rejects.toThrow("REDIRECT /login?motivo=sesion");
    expect(current.rpcCalls).toHaveLength(0);
  });

  it("decidir dos veces: el servidor lo impide y se muestra su motivo", async () => {
    // Los triggers guard_authorization_request_update y guard_incident_update rechazan
    // cambiar lo ya decidido o resuelto (supabase/tests/05_panel_web.sql lo comprueba).
    current = fakeSupabase({
      user: OWNER,
      respond: statusOf("OWNER", "AUTHORIZED"),
      rpc: () => ({ error: { code: "23514", message: "La solicitud ya fue decidida o cerrada (AUTHORIZED)" } }),
    });
    const { decideRequest } = await import("@/app/(panel)/autorizaciones/actions");
    const r = await decideRequest({ ok: false, message: null }, form({ id, decision: "REJECTED" }));
    expect(r).toEqual({ ok: false, message: "La solicitud ya fue decidida o cerrada (AUTHORIZED)" });
  });

  it("resolver dos veces o algo inexistente: se muestra el motivo del servidor", async () => {
    current = fakeSupabase({
      user: OWNER,
      respond: statusOf("SUPERVISOR", "RESOLVED"),
      rpc: () => ({ error: { code: "23514", message: "La incidencia ya está resuelta" } }),
    });
    const { resolveIncident } = await import("@/app/(panel)/incidencias/actions");
    expect((await resolveIncident({ ok: false, message: null }, form({ id, note: "PRUEBA otra vez" }))).message).toBe("La incidencia ya está resuelta");
    vi.resetModules();
    current = fakeSupabase({ user: OWNER, respond: statusOf("SUPERVISOR", null), rpc: () => ({ error: { code: "P0002", message: "Incidencia inexistente" } }) });
    const again = await import("@/app/(panel)/incidencias/actions");
    expect((await again.resolveIncident({ ok: false, message: null }, form({ id, note: "PRUEBA" }))).message).toBe("Incidencia inexistente");
  });

  it("si la función del servidor falla por red se dice así", async () => {
    current = fakeSupabase({
      user: OWNER,
      respond: statusOf("OWNER", "OPEN"),
      rpc: () => ({ error: { message: "TypeError: fetch failed" } }),
    });
    const { resolveIncident } = await import("@/app/(panel)/incidencias/actions");
    const r = await resolveIncident({ ok: false, message: null }, form({ id, note: "PRUEBA revisado" }));
    expect(r.message).toMatch(/No se pudo conectar/);
  });

  it("una página después de la última es una lista vacía, no un error", async () => {
    const { listStays } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, respond: () => ({ error: { code: "PGRST103", message: "Requested range not satisfiable" } }) });
    const r = await listStays(current.client as unknown as SupabaseClient, { page: 99, plate: "", status: "todos", mode: "todas" });
    expect(r).toEqual({ data: { rows: [], total: null }, problem: null });
  });

  it("datos sin teléfono ni usuario (parcialmente sincronizados) no rompen la lista", async () => {
    const { listPayments } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, respond: () => ({ data: [{ id: "p", amount_clp: 900, stay: null, user: null, device: null }], count: 1 }) });
    const r = await listPayments(current.client as unknown as SupabaseClient, 1, "todos");
    expect(r.data.rows[0]).toMatchObject({ stay: null, user: null });
    expect(r.problem).toBeNull();
  });
});

describe("revisión de retiros y conciliación de pagos", () => {
  const id = "3f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5b";
  const target = "4f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5c";
  const form = (v: Record<string, string>) => {
    const f = new FormData();
    for (const [k, x] of Object.entries(v)) f.set(k, x);
    return f;
  };

  it("revisar usa review_cash_movement con el id del formulario (reintento idempotente)", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("SUPERVISOR"), rpc: () => ({ data: { duplicate: false } }) });
    const { reviewMovement } = await import("@/app/(panel)/pagos/actions");
    const r = await reviewMovement({ ok: false, message: null }, form({ id, movement: target, decision: "APPROVED", note: "Banco PRUEBA" }));
    expect(r).toEqual({ ok: true, message: "Aprobado." });
    expect(current.rpcCalls).toEqual([["review_cash_movement", { p_id: id, p_movement_id: target, p_decision: "APPROVED", p_note: "Banco PRUEBA" }]]);
  });

  it("conciliar usa reconcile_payment y avisa de la incidencia", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER"), rpc: () => ({ data: { duplicate: false } }) });
    const { reconcilePayment } = await import("@/app/(panel)/pagos/actions");
    const r = await reconcilePayment({ ok: false, message: null }, form({ id, payment: target, result: "NOT_RECEIVED", note: "Cartola PRUEBA" }));
    expect(r.ok).toBe(true);
    expect(r.message).toMatch(/incidencia/);
    expect(current.rpcCalls).toEqual([["reconcile_payment", { p_id: id, p_payment_id: target, p_result: "NOT_RECEIVED", p_note: "Cartola PRUEBA" }]]);
  });

  it("el motivo del servidor se muestra tal cual", async () => {
    current = fakeSupabase({
      user: OWNER,
      respond: profileOf("SUPERVISOR"),
      rpc: () => ({ error: { code: "42501", message: "Nadie revisa su propio movimiento" } }),
    });
    const { reviewMovement } = await import("@/app/(panel)/pagos/actions");
    const r = await reviewMovement({ ok: false, message: null }, form({ id, movement: target, decision: "REJECTED", note: "PRUEBA" }));
    expect(r).toEqual({ ok: false, message: "Nadie revisa su propio movimiento" });
  });

  it("si el servidor aún no tiene la función se dice así", async () => {
    current = fakeSupabase({
      user: OWNER,
      respond: profileOf("OWNER"),
      rpc: () => ({ error: { code: "PGRST202", message: "Could not find the function public.reconcile_payment" } }),
    });
    const { reconcilePayment } = await import("@/app/(panel)/pagos/actions");
    const r = await reconcilePayment({ ok: false, message: null }, form({ id, payment: target, result: "RECEIVED", note: "Cartola PRUEBA" }));
    expect(r).toEqual({ ok: false, message: "El servidor todavía no tiene esta función." });
  });

  it("un empleado no llega a llamar la función y los datos inválidos tampoco", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("EMPLOYEE") });
    const { reviewMovement } = await import("@/app/(panel)/pagos/actions");
    await expect(reviewMovement({ ok: false, message: null }, form({ id, movement: target, decision: "APPROVED", note: "PRUEBA" }))).rejects.toThrow(
      "REDIRECT /acceso-denegado",
    );
    vi.resetModules();
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER") });
    const again = await import("@/app/(panel)/pagos/actions");
    expect((await again.reconcilePayment({ ok: false, message: null }, form({ id, payment: target, result: "RECEIVED", note: "x" }))).ok).toBe(false);
    expect(current.rpcCalls).toHaveLength(0);
  });

  it("sin las tablas de P17 o P18 la lista sigue y se marca como no disponible", async () => {
    const { listMovementReviews, listReconciliations } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, respond: () => ({ error: { code: "PGRST205", message: "Could not find the table" } }) });
    const sb = current.client as unknown as SupabaseClient;
    const move = { id: target, type: "WITHDRAWAL" as const, amount_clp: 500, reason: "PRUEBA", moved_at: "", shift_id: "s", operation_id: id, user_id: null, submitted_by: id, user: null };
    expect(await listMovementReviews(sb, [move])).toEqual({ available: false, data: { reviews: {}, flagged: [] }, problem: null });
    expect(await listReconciliations(sb, [target])).toEqual({ available: false, data: {}, problem: null });
  });

  it("con P17 se ven las revisiones y los retiros en revisión", async () => {
    const { listMovementReviews } = await import("@/lib/queries");
    current = fakeSupabase({
      user: OWNER,
      respond: (q) =>
        q.table === "cash_movement_review"
          ? { data: [{ movement_id: target, decision: "APPROVED", note: "ok", reviewed_at: "", reviewer: null }] }
          : { data: [{ operation_id: id }] },
    });
    const sb = current.client as unknown as SupabaseClient;
    const move = { id: target, type: "EXPENSE" as const, amount_clp: 500, reason: "PRUEBA", moved_at: "", shift_id: "s", operation_id: id, user_id: null, submitted_by: id, user: null };
    const r = await listMovementReviews(sb, [move]);
    expect(r.available).toBe(true);
    expect(r.data.reviews[target]?.decision).toBe("APPROVED");
    expect(r.data.flagged).toEqual([id]);
    expect(current.queries[1]!.calls).toContainEqual(["in", "type", ["UNAUTHORIZED_CASH_WITHDRAWAL", "UNAUTHORIZED_CASH_EXPENSE"]]);
  });
});

describe("ejecución de retiros y arqueo del servidor (P19)", () => {
  const id = "3f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5b";
  const target = "4f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5c";
  const form = (v: Record<string, string>) => {
    const f = new FormData();
    for (const [k, x] of Object.entries(v)) f.set(k, x);
    return f;
  };

  it("confirmar la ejecución usa confirm_cash_movement_execution con el id del formulario", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("SUPERVISOR"), rpc: () => ({ data: { duplicate: true } }) });
    const { confirmExecution } = await import("@/app/(panel)/pagos/actions");
    const r = await confirmExecution({ ok: false, message: null }, form({ id, movement: target, note: "Sobre PRUEBA entregado" }));
    expect(r).toEqual({ ok: true, message: "Salida confirmada." });
    expect(current.rpcCalls).toEqual([["confirm_cash_movement_execution", { p_id: id, p_movement_id: target, p_note: "Sobre PRUEBA entregado" }]]);
  });

  it("el rechazo del servidor (no aprobado, propio) se muestra tal cual y sin nota no se llama", async () => {
    current = fakeSupabase({
      user: OWNER,
      respond: profileOf("SUPERVISOR"),
      rpc: () => ({ error: { code: "23514", message: "Un movimiento no aprobado no se ejecuta" } }),
    });
    const { confirmExecution } = await import("@/app/(panel)/pagos/actions");
    expect(await confirmExecution({ ok: false, message: null }, form({ id, movement: target, note: "Sobre PRUEBA" }))).toEqual({
      ok: false,
      message: "Un movimiento no aprobado no se ejecuta",
    });
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER") });
    expect((await confirmExecution({ ok: false, message: null }, form({ id, movement: target, note: "" }))).ok).toBe(false);
    expect(current.rpcCalls).toHaveLength(0);
  });

  it("sin P19 los estados y el arqueo del servidor quedan como no disponibles", async () => {
    const { listMovementStates, shiftCashSummary } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, rpc: () => ({ error: { code: "PGRST202", message: "Could not find the function" } }) });
    const sb = current.client as unknown as SupabaseClient;
    expect(await listMovementStates(sb, [id])).toEqual({ available: false, data: {}, problem: null });
    expect(await shiftCashSummary(sb, [id])).toEqual({ available: false, data: {}, problem: null });
  });

  it("con P19 se indexan por movimiento y por caja, sin repetir cajas", async () => {
    const { listMovementStates, shiftCashSummary } = await import("@/lib/queries");
    current = fakeSupabase({
      user: OWNER,
      rpc: (fn) =>
        fn === "cash_movement_states"
          ? { data: [{ movement_id: target, shift_id: id, state: "APPROVED_PENDING_EXECUTION", review_decision: "APPROVED", review_note: "ok" }] }
          : { data: [{ shift_id: id, expected_confirmed_clp: 9000, pending_review_clp: 500, approved_pending_execution_clp: 0, rejected_clp: 300 }] },
    });
    const sb = current.client as unknown as SupabaseClient;
    const states = await listMovementStates(sb, [id, id]);
    expect(states.data[target]?.state).toBe("APPROVED_PENDING_EXECUTION");
    const summary = await shiftCashSummary(sb, [id]);
    expect(summary.data[id]?.expected_confirmed_clp).toBe(9000);
    expect(current.rpcCalls).toEqual([
      ["cash_movement_states", { p_shift_ids: [id] }],
      ["shift_cash_summary", { p_shift_ids: [id] }],
    ]);
  });

  it("habilitar un nuevo cobro usa authorize_payment_retry con el id del formulario", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER"), rpc: () => ({ data: { duplicate: false } }) });
    const { authorizeRetry } = await import("@/app/(panel)/pagos/actions");
    const r = await authorizeRetry({ ok: false, message: null }, form({ id, payment: target, note: "Cliente PRUEBA paga en efectivo" }));
    expect(r.ok).toBe(true);
    expect(current.rpcCalls).toEqual([["authorize_payment_retry", { p_id: id, p_payment_id: target, p_note: "Cliente PRUEBA paga en efectivo" }]]);
  });

  it("sin P19 las habilitaciones quedan como no disponibles", async () => {
    const { listRetryAuthorizations } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, respond: () => ({ error: { code: "PGRST205", message: "Could not find the table" } }) });
    expect(await listRetryAuthorizations(current.client as unknown as SupabaseClient, [target])).toEqual({ available: false, data: {}, problem: null });
  });

  it("resolver una incidencia sobre algo propio devuelve el motivo del servidor", async () => {
    current = fakeSupabase({
      user: OWNER,
      respond: profileOf("SUPERVISOR"),
      rpc: () => ({ error: { code: "42501", message: "Una incidencia sobre algo tuyo la resuelve otra persona o el dueño" } }),
    });
    const { resolveIncident } = await import("@/app/(panel)/incidencias/actions");
    expect(await resolveIncident({ ok: false, message: null }, form({ id, note: "PRUEBA revisado" }))).toEqual({
      ok: false,
      message: "Una incidencia sobre algo tuyo la resuelve otra persona o el dueño",
    });
  });
});

describe("cerrar sesión", () => {
  const post = (headers: Record<string, string>) =>
    new NextRequest("http://panel.test/auth/salir", { method: "POST", headers: { cookie: "sb-x-auth-token=1", ...headers } });

  it("desde otro sitio se rechaza", async () => {
    current = fakeSupabase({ user: OWNER });
    const { POST } = await import("@/app/auth/salir/route");
    expect((await POST(post({ "sec-fetch-site": "cross-site" }))).status).toBe(403);
    expect((await POST(post({ origin: "https://otro.example" }))).status).toBe(403);
  });

  it("compara el origen con el host de la petición, no con el del servidor", async () => {
    current = fakeSupabase({ user: OWNER });
    const { POST } = await import("@/app/auth/salir/route");
    // Sin Sec-Fetch-Site (navegadores antiguos), solo Origin contra Host.
    expect((await POST(post({ host: "127.0.0.1:3000", origin: "http://127.0.0.1:3000" }))).status).toBe(303);
    expect((await POST(post({ host: "127.0.0.1:3000", origin: "http://localhost:3000" }))).status).toBe(403);
  });

  it("desde el panel cierra y borra las cookies de sesión", async () => {
    current = fakeSupabase({ user: OWNER });
    const { POST } = await import("@/app/auth/salir/route");
    const res = await POST(post({ "sec-fetch-site": "same-origin" }));
    expect(res.status).toBe(303);
    // Relativa: el navegador se queda en el origen del panel, sea cual sea el host del servidor.
    expect(res.headers.get("location")).toBe("/login?motivo=salida");
    expect(res.headers.get("set-cookie")).toMatch(/sb-x-auth-token=;/);
  });
});

describe("P21 y filtros por fecha", () => {
  const id = "3f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5b";
  const form = (v: Record<string, string>) => {
    const f = new FormData();
    for (const [k, x] of Object.entries(v)) f.set(k, x);
    return f;
  };
  const from = new Date("2026-10-01T03:00:00Z");
  const to = new Date("2026-11-01T03:00:00Z");

  it("la bandeja filtra y pagina en el servidor con el estado efectivo", async () => {
    const { listAuthorizationRequests } = await import("@/lib/queries");
    current = fakeSupabase({
      user: OWNER,
      rpc: () => ({
        data: [
          {
            id, request_type: "STAY_VOID", reason: "PRUEBA", status: "EXPIRED", requested_at: "2026-10-02T12:00:00Z", decided_at: null,
            decision_note: null, requested_by: OWNER.id, requester_name: "PRUEBA Ana", decider_name: null, stay_plate: "AB1234",
            stay_public_code: "ABCDEFGH", payment_amount_clp: null, payment_method_name: null, applied_at: null, expires_at: "2026-10-03T12:00:00Z",
            total_count: 51,
          },
        ],
      }),
    });
    const r = await listAuthorizationRequests(current.client as unknown as SupabaseClient, { status: "EXPIRED", type: "todos", from, to, page: 2 });
    expect(current.rpcCalls).toEqual([
      ["authorization_requests_page", { p_status: "EXPIRED", p_type: null, p_from: from.toISOString(), p_to: to.toISOString(), p_limit: 50, p_offset: 50 }],
    ]);
    expect(r.effective).toBe(true);
    expect(r.data.total).toBe(51);
    expect(r.data.rows[0]).toMatchObject({ status: "EXPIRED", requester: { display_name: "PRUEBA Ana" }, stay: { plate: "AB1234" }, payment: null });
  });

  it("sin P21 en el servidor usa la tabla con el mismo periodo y lo dice", async () => {
    const { listAuthorizationRequests } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, respond: () => ({ data: [], count: 0 }), rpc: () => ({ error: { code: "PGRST202", message: "not found" } }) });
    const r = await listAuthorizationRequests(current.client as unknown as SupabaseClient, { status: "PENDING_AUTHORIZATION", type: "PAYMENT_VOID", from, to, page: 1 });
    expect(r.effective).toBe(false);
    const calls = current.queries[0]!.calls;
    expect(calls).toContainEqual(["eq", "status", "PENDING_AUTHORIZATION"]);
    expect(calls).toContainEqual(["eq", "request_type", "PAYMENT_VOID"]);
    expect(calls).toContainEqual(["gte", "requested_at", from.toISOString()]);
    expect(calls).toContainEqual(["lt", "requested_at", to.toISOString()]);
    expect(calls).toContainEqual(["range", 0, 49]);
  });

  it("cada módulo filtra su propia fecha con el fin excluido", async () => {
    const q = await import("@/lib/queries");
    const sb = () => {
      current = fakeSupabase({ user: OWNER, respond: () => ({ data: [], count: 0 }) });
      return current.client as unknown as SupabaseClient;
    };
    const cases: [string, () => Promise<unknown>][] = [
      ["exit_at", () => q.listStays(sb(), { page: 1, plate: "", status: "todos", mode: "todas", range: { field: "exit_at", from, to } })],
      ["paid_at", () => q.listPayments(sb(), 1, "todos", { field: "paid_at", from, to })],
      ["voided_at", () => q.listVoids(sb(), 1, { field: "voided_at", from, to })],
      ["moved_at", () => q.listCashMovements(sb(), 1, { field: "moved_at", from, to })],
      ["closed_at", () => q.listShifts(sb(), 1, "todos", { field: "closed_at", from, to })],
      ["resolved_at", () => q.listIncidents(sb(), "todos", 1, { field: "resolved_at", from, to })],
      ["at", () => q.listAudit(sb(), "todas", 1, { field: "at", from, to })],
      ["occurred_at", () => q.listOperations(sb(), "todos", 1, { field: "occurred_at", from, to })],
    ];
    for (const [field, run] of cases) {
      await run();
      const calls = current.queries[0]!.calls;
      expect(calls, field).toContainEqual(["gte", field, from.toISOString()]);
      expect(calls, field).toContainEqual(["lt", field, to.toISOString()]);
      expect(calls.some(([m, f]) => m === "lte" && f === field), field).toBe(false);
    }
  });

  it("sin periodo no se agrega ningún filtro de fecha", async () => {
    const { listPayments } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, respond: () => ({ data: [], count: 0 }) });
    await listPayments(current.client as unknown as SupabaseClient, 1, "todos", { field: "paid_at", from: null, to: null });
    expect(current.queries[0]!.calls.some(([m]) => m === "gte" || m === "lt")).toBe(false);
  });

  it("cobros del periodo: desde incluido y hasta excluido", async () => {
    const { paymentTotalsSince } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, respond: () => ({ data: [] }) });
    await paymentTotalsSince(current.client as unknown as SupabaseClient, from, 20_000, to);
    expect(current.queries[0]!.calls).toContainEqual(["lt", "paid_at", to.toISOString()]);
  });

  it("pendientes del resumen: con P21 excluye las vencidas; sin P21 cuenta la tabla", async () => {
    const { countPendingRequests } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, rpc: () => ({ data: [{ total_count: 3 }] }) });
    expect((await countPendingRequests(current.client as unknown as SupabaseClient)).data).toBe(3);
    current = fakeSupabase({ user: OWNER, rpc: () => ({ data: [] }) });
    expect((await countPendingRequests(current.client as unknown as SupabaseClient)).data).toBe(0);
    current = fakeSupabase({ user: OWNER, respond: () => ({ count: 5 }), rpc: () => ({ error: { code: "PGRST202", message: "x" } }) });
    expect((await countPendingRequests(current.client as unknown as SupabaseClient)).data).toBe(5);
    expect(current.queries[0]!.calls).toContainEqual(["eq", "status", "PENDING_AUTHORIZATION"]);
  });

  it("reporte de cierre: sin P21 lo dice; con P21 devuelve el del servidor", async () => {
    const { shiftCloseReport } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, rpc: () => ({ error: { code: "PGRST202", message: "x" } }) });
    expect(await shiftCloseReport(current.client as unknown as SupabaseClient, id)).toEqual({ available: false, data: null, problem: null });
    current = fakeSupabase({ user: OWNER, rpc: () => ({ data: { header: { shiftId: id } } }) });
    const r = await shiftCloseReport(current.client as unknown as SupabaseClient, id);
    expect(r.data?.header.shiftId).toBe(id);
    expect(current.rpcCalls).toEqual([["shift_close_report", { p_shift_id: id }]]);
  });

  it("solo el dueño cambia reglas; el servidor recibe tipo y valor validados", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER"), rpc: () => ({ data: {} }) });
    const { setRule } = await import("@/app/(panel)/configuracion/actions");
    expect(await setRule({ ok: false, message: null }, form({ type: "PAYMENT_VOID", supervisor: "true" }))).toEqual({ ok: true, message: "Regla guardada." });
    expect(current.rpcCalls).toEqual([["set_authorization_rule", { p_type: "PAYMENT_VOID", p_supervisor_may_decide: true }]]);
    expect((await setRule({ ok: false, message: null }, form({ type: "OTRO", supervisor: "true" }))).ok).toBe(false);
    expect(current.rpcCalls).toHaveLength(1);

    vi.resetModules();
    current = fakeSupabase({ user: OWNER, respond: profileOf("SUPERVISOR") });
    const sup = await import("@/app/(panel)/configuracion/actions");
    expect((await sup.setRule({ ok: false, message: null }, form({ type: "PAYMENT_VOID", supervisor: "true" }))).ok).toBe(false);
    expect(current.rpcCalls).toHaveLength(0);
  });

  it("sin P21 cambiar una regla explica qué falta", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER"), rpc: () => ({ error: { code: "PGRST202", message: "x" } }) });
    const { setRule } = await import("@/app/(panel)/configuracion/actions");
    expect((await setRule({ ok: false, message: null }, form({ type: "STAY_VOID", supervisor: "false" }))).message).toMatch(/P21/);
  });
});

describe("P22: desempeño y bonos", () => {
  const id = "3f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5b";
  const other = "4a2d3b5c-6e7f-4a81-9b0c-1d2e3f4a5b6c";
  const form = (v: Record<string, string | string[]>) => {
    const f = new FormData();
    for (const [k, x] of Object.entries(v)) for (const y of Array.isArray(x) ? x : [x]) f.append(k, y);
    return f;
  };
  const from = new Date("2026-10-01T03:00:00Z");
  const to = new Date("2026-11-01T03:00:00Z");
  const IDLE = { ok: false, message: null };

  it("evaluaciones: estado y periodo por inicio del periodo evaluado, en el servidor y paginado", async () => {
    const { listBonusEvaluations, paymentOf } = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, respond: () => ({ data: [{ id, payment: [{ amount_clp: 10500 }] }], count: 51 }) });
    const r = await listBonusEvaluations(current.client as unknown as SupabaseClient, { status: "APPROVED", from, to, page: 2 });
    const calls = current.queries[0]!.calls;
    expect(current.queries[0]!.table).toBe("bonus_evaluation");
    expect(calls).toContainEqual(["eq", "status", "APPROVED"]);
    expect(calls).toContainEqual(["gte", "period_start", from.toISOString()]);
    expect(calls).toContainEqual(["lt", "period_start", to.toISOString()]);
    expect(calls).toContainEqual(["range", 50, 99]);
    expect(r.available).toBe(true);
    expect(r.data.total).toBe(51);
    expect(paymentOf(r.data.rows[0]!)?.amount_clp).toBe(10500);
  });

  it("sin P22 en el servidor no inventa cifras", async () => {
    const q = await import("@/lib/queries");
    current = fakeSupabase({ user: OWNER, respond: () => ({ error: { code: "PGRST205", message: "x" } }), rpc: () => ({ error: { code: "PGRST202", message: "x" } }) });
    const c = current.client as unknown as SupabaseClient;
    expect(await q.teamPerformance(c, from, to)).toEqual({ available: false, data: [], problem: null });
    expect((await q.employeePerformance(c, id, from, to, "week")).available).toBe(false);
    expect((await q.listBonusPlans(c)).available).toBe(false);
    expect((await q.listBonusEvaluations(c, { status: "todos", from: null, to: null, page: 1 })).available).toBe(false);
    expect(current.rpcCalls[1]).toEqual(["employee_performance", { p_user: id, p_from: from.toISOString(), p_to: to.toISOString(), p_bucket: "week" }]);
  });

  it("solo el dueño crea planes, publica versiones, calcula, decide y registra pagos", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("SUPERVISOR"), rpc: () => ({ data: {} }) });
    const a = await import("@/app/(panel)/bonos/actions");
    for (const fn of [a.savePlan, a.publishVersion, a.calculateEvaluation, a.decideEvaluation, a.registerPayment]) {
      expect(await fn(IDLE, form({ id }))).toEqual({ ok: false, message: "Solo el dueño puede hacer esto." });
    }
    expect(current.rpcCalls).toHaveLength(0);
    // La supervisora sí revisa (el servidor decide si es de un empleado y no la suya).
    expect(await a.reviewEvaluation(IDLE, form({ id, note: "Revisé turnos y cobros" }))).toEqual({ ok: true, message: "Evaluación revisada." });
    expect(current.rpcCalls).toEqual([["review_bonus_evaluation", { p_id: id, p_note: "Revisé turnos y cobros" }]]);
  });

  it("el dueño: plan, versión, cálculo, decisión y pago llegan validados al servidor", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER"), rpc: () => ({ data: {} }) });
    const a = await import("@/app/(panel)/bonos/actions");
    expect((await a.savePlan(IDLE, form({ id, name: "Bono mensual", roles: ["EMPLOYEE"], active: "true" }))).ok).toBe(true);
    expect(
      (await a.publishVersion(IDLE, form({
        id: other, planId: id, base: "20000", umbral: "50", tope: "30000", turnosMin: "4", note: "Primera",
        uso_operations: "meta", peso_operations: "1", meta_operations: "100", tope_operations: "100",
      }))).ok,
    ).toBe(true);
    expect((await a.calculateEvaluation(IDLE, form({ id, version: other, persona: other, desde: "2026-10-01", hasta: "2026-10-31" }))).ok).toBe(true);
    const decision = await a.decideEvaluation(IDLE, form({ id, estimado: "10500", decision: "APPROVED", final: "10500" }));
    expect(decision).toEqual({ ok: true, message: "Bono aprobado. Aún no está pagado." });
    expect((await a.decideEvaluation(IDLE, form({ id, estimado: "10500", decision: "APPROVED", final: "9000" }))).ok).toBe(false);
    expect((await a.registerPayment(IDLE, form({ id: other, evaluationId: id, fechaPago: "2026-10-02", reference: "TRF-1" }))).message).toMatch(/No se movió la caja/);
    expect(current.rpcCalls.map((c) => c[0])).toEqual([
      "save_bonus_plan", "publish_bonus_plan_version", "calculate_bonus_evaluation", "decide_bonus_evaluation", "register_bonus_payment",
    ]);
    expect(current.rpcCalls[0]![1]).toEqual({ p_id: id, p_name: "Bono mensual", p_eligible_roles: ["EMPLOYEE"], p_active: true });
    expect(current.rpcCalls[1]![1]).toMatchObject({
      p_min_score: 0.5, p_components: [{ kind: "GOAL", metric: "operations", weight: 1, goal: 100, cap: 1 }],
    });
    expect(current.rpcCalls[2]![1]).toEqual({ p_id: id, p_version_id: other, p_user: other, p_from: from.toISOString(), p_to: to.toISOString() });
    expect(current.rpcCalls[3]![1]).toEqual({ p_id: id, p_decision: "APPROVED", p_final_amount_clp: 10500, p_note: null });
    expect(current.rpcCalls[4]![1]).toMatchObject({ p_evaluation_id: id, p_paid_at: "2026-10-02T03:00:00.000Z", p_reference: "TRF-1", p_note: null });
  });

  it("los motivos del servidor se muestran tal cual y sin P22 se explica", async () => {
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER"), rpc: () => ({ error: { code: "22023", message: "El periodo aún no termina: usa la vista previa para ver el estimado" } }) });
    let a = await import("@/app/(panel)/bonos/actions");
    expect((await a.calculateEvaluation(IDLE, form({ id, version: other, persona: other, desde: "2026-10-01", hasta: "2026-10-31" }))).message).toMatch(/aún no termina/);
    vi.resetModules();
    current = fakeSupabase({ user: OWNER, respond: profileOf("OWNER"), rpc: () => ({ error: { code: "PGRST202", message: "x" } }) });
    a = await import("@/app/(panel)/bonos/actions");
    expect((await a.reviewEvaluation(IDLE, form({ id, note: "ok ok" }))).message).toMatch(/P22/);
  });
});
