import { describe, expect, it } from "vitest";
import { buildCsp, cspMode, NEXT_IMAGE_STYLE_HASH } from "@/lib/csp";
import { parseSupabaseEnv, EnvError } from "@/lib/env";
import { panelAccess, isRole } from "@/lib/roles";
import { MODULES, scopeFor, visibleModules, moduleByKey } from "@/lib/modules";
import { formatClp, formatDuration, startOfDay } from "@/lib/format";
import { describeSnapshot, parseSnapshot, quickModeLabel } from "@/lib/snapshot";
import { describeError, actionErrorText } from "@/lib/errors";
import { modeFilter, oneOf, pageOf, plateQuery, rangeOf, STAY_STATUS, withParams } from "@/lib/filters";
import { isCrossSiteRequest, isPublicPath, safeNext } from "@/lib/routes";
import { isAuthOutage } from "@/lib/supabase/options";
import { readCredentials, loginErrorText, readPasswordChange, passwordChangeErrorText } from "@/lib/login";
import {
  mayAuthorizeRetry,
  mayConfirmExecution,
  mayDecide,
  mayReconcile,
  mayResolve,
  mayReviewMovement,
  parseDecision,
  parseExecution,
  parseMovementReview,
  parseReconciliation,
  parseResolution,
  parseRetry,
  parseRule,
  requestDetail,
  showsDeadline,
} from "@/lib/decisions";
import { groupSnapshots } from "@/lib/tariffs";
import { cashMovement, incidentType, movementReview, moveState, reconciliation, stayStatus } from "@/lib/labels";
import { cardVerdict, isMissingOnServer, parseCardCount } from "@/lib/queries";

function jwt(payload: object): string {
  const b = (o: object) => Buffer.from(JSON.stringify(o)).toString("base64url");
  return `${b({ alg: "HS256" })}.${b(payload)}.firma`;
}

function form(values: Record<string, string>): FormData {
  const f = new FormData();
  for (const [k, v] of Object.entries(values)) f.set(k, v);
  return f;
}

describe("configuración", () => {
  it("acepta solo la clave publicable", () => {
    expect(parseSupabaseEnv({ url: "https://abc.supabase.co/", key: "sb_publishable_x" })).toEqual({ url: "https://abc.supabase.co", publishableKey: "sb_publishable_x" });
  });
  it("rechaza claves secretas y service_role", () => {
    expect(() => parseSupabaseEnv({ url: "https://abc.supabase.co", key: "sb_secret_x" })).toThrow(EnvError);
    expect(() => parseSupabaseEnv({ url: "https://abc.supabase.co", key: jwt({ role: "service_role" }) })).toThrow(/servicio/);
    expect(() => parseSupabaseEnv({ url: "https://abc.supabase.co", key: jwt({ role: "anon" }) })).toThrow(/publicable/);
  });
  it("exige https salvo en local", () => {
    expect(() => parseSupabaseEnv({ url: "http://abc.supabase.co", key: "sb_publishable_x" })).toThrow(/https/);
    expect(parseSupabaseEnv({ url: "http://127.0.0.1:54321", key: "sb_publishable_x" }).url).toBe("http://127.0.0.1:54321");
    expect(() => parseSupabaseEnv({ url: undefined, key: "sb_publishable_x" })).toThrow(/Falta/);
  });
});

describe("acceso por rol", () => {
  it("deja entrar a dueño y supervisora activos", () => {
    expect(panelAccess({ role: "OWNER", active: true })).toEqual({ ok: true, role: "OWNER" });
    expect(panelAccess({ role: "SUPERVISOR", active: true })).toEqual({ ok: true, role: "SUPERVISOR" });
  });
  it("niega empleados, inactivos y cuentas sin perfil", () => {
    expect(panelAccess({ role: "EMPLOYEE", active: true })).toEqual({ ok: false, reason: "rol_sin_panel" });
    expect(panelAccess({ role: "OWNER", active: false })).toEqual({ ok: false, reason: "inactivo" });
    expect(panelAccess(null)).toEqual({ ok: false, reason: "sin_perfil" });
    expect(panelAccess({ role: "ADMIN" as never, active: true })).toEqual({ ok: false, reason: "sin_perfil" });
    expect(isRole("owner")).toBe(false);
  });
  it("auditoría es solo del dueño; desde P14 la supervisora ve estadías, pagos y turnos completos", () => {
    const audit = moduleByKey("auditoria");
    expect(scopeFor(audit, "OWNER")).toBe("completo");
    expect(scopeFor(audit, "SUPERVISOR")).toBe("ninguno");
    expect(scopeFor(audit, "EMPLOYEE")).toBe("ninguno");
    expect(visibleModules("SUPERVISOR").map((m) => m.key)).not.toContain("auditoria");
    expect(visibleModules("OWNER")).toHaveLength(MODULES.length);
    expect(visibleModules("EMPLOYEE")).toHaveLength(0);
    for (const k of ["estadias", "pagos", "turnos"]) expect(scopeFor(moduleByKey(k), "SUPERVISOR")).toBe("completo");
    expect(scopeFor(moduleByKey("dashboard"), "SUPERVISOR")).toBe("limitado");
  });
  it("cada módulo declara su estado", () => {
    expect(MODULES.map((m) => m.key)).toEqual(["dashboard", "estadias", "pagos", "turnos", "tarifas", "autorizaciones", "incidencias", "desempeno", "bonos", "auditoria", "configuracion"]);
    for (const k of ["desempeno", "bonos"]) expect([moduleByKey(k).status, scopeFor(moduleByKey(k), "SUPERVISOR"), scopeFor(moduleByKey(k), "EMPLOYEE")]).toEqual(["real", "limitado", "ninguno"]);
    for (const m of MODULES) expect(["real", "parcial", "pendiente"]).toContain(m.status);
    expect(() => moduleByKey("x")).toThrow();
  });
});

describe("rutas", () => {
  it("solo /login, /acceso-denegado y la salida son públicas", () => {
    expect(isPublicPath("/auth/salir")).toBe(true);
    expect(isPublicPath("/login")).toBe(true);
    expect(isPublicPath("/acceso-denegado")).toBe(true);
    expect(isPublicPath("/")).toBe(false);
    expect(isPublicPath("/loginx")).toBe(false);
    expect(isPublicPath("/estadias")).toBe(false);
  });
  it("el destino tras entrar nunca sale del panel", () => {
    expect(safeNext("/estadias?estado=ACTIVE")).toBe("/estadias?estado=ACTIVE");
    for (const bad of ["https://evil.example", "//evil.example", "/\\evil.example", "/login", "/auth/salir", "", null, "javascript:alert(1)"]) expect(safeNext(bad)).toBe("/");
  });
});

describe("formatos", () => {
  it("pesos chilenos sin decimales", () => {
    expect(formatClp(4000).replace(/\s/g, "")).toBe("$4.000");
    expect(formatClp(null)).toBe("—");
  });
  it("duración", () => {
    expect(formatDuration("2026-10-27T10:00:00Z", "2026-10-27T12:05:00Z")).toBe("2 h 05 min");
    expect(formatDuration("2026-10-27T10:00:00Z", "2026-10-27T10:29:59Z")).toBe("29 min");
    expect(formatDuration("2026-10-27T10:00:00Z", "2026-10-27T09:00:00Z")).toBe("—");
  });
  it("medianoche de Santiago, también con cambio de hora", () => {
    // Octubre: horario de verano (UTC-3).
    expect(startOfDay(new Date("2026-10-27T15:00:00Z")).toISOString()).toBe("2026-10-27T03:00:00.000Z");
    // Julio: horario de invierno (UTC-4).
    expect(startOfDay(new Date("2026-07-15T15:00:00Z")).toISOString()).toBe("2026-07-15T04:00:00.000Z");
    // Antes de la medianoche local sigue siendo el día anterior.
    expect(startOfDay(new Date("2026-10-27T02:30:00Z")).toISOString()).toBe("2026-10-26T03:00:00.000Z");
    // Día del cambio a verano (2026-09-06): no existe la medianoche; el día empieza a la 01:00 (UTC-3).
    expect(startOfDay(new Date("2026-09-06T18:00:00Z")).toISOString()).toBe("2026-09-06T04:00:00.000Z");
    // Día del regreso a invierno (2026-04-05): la hora 23 del sábado se repite; el domingo empieza a las 04:00 UTC.
    expect(startOfDay(new Date("2026-04-05T18:00:00Z")).toISOString()).toBe("2026-04-05T04:00:00.000Z");
  });
});

describe("instantánea de tarifa", () => {
  const general = "v=1;id=t1;ver=2;name=General;mode=PER_BLOCK;price=900;unit=30;frac=30;grace=5;graceMode=FREE_WITHIN_THEN_FULL;vtName=Auto;qm=GENERAL";
  it("lee nombre, precio, gracia y modalidad", () => {
    const s = parseSnapshot(general)!;
    expect(s).toMatchObject({ name: "General", priceClp: 900, unitMinutes: 30, graceMinutes: 5, quickMode: "GENERAL", vehicleTypeName: "Auto" });
    expect(describeSnapshot(s, (n) => `$${n}`)).toBe("$900 cada 30 min");
  });
  it("decodifica espacios y acepta estadías sin modalidad", () => {
    const s = parseSnapshot("v=1;name=Ticket+diario;mode=PER_BLOCK;price=4000;unit=1440")!;
    expect(s.name).toBe("Ticket diario");
    expect(s.quickMode).toBeNull();
    expect(quickModeLabel(s.quickMode)).toBe("Sin modalidad");
    expect(describeSnapshot(s, (n) => `$${n}`)).toBe("$4000 cada 24 h");
  });
  it("muestra los tramos de la tarifa", () => {
    const s = parseSnapshot("v=1;name=General;mode=PER_BLOCK;price=500;unit=20;frac=20;tr=20%3D500%2C+40%3D800%2C+60%3D1500")!;
    expect(s.tiers).toEqual([
      { upToMinutes: 20, priceClp: 500 },
      { upToMinutes: 40, priceClp: 800 },
      { upToMinutes: 60, priceClp: 1500 },
    ]);
    expect(describeSnapshot(s, (n) => `$${n}`)).toBe("hasta 20 min $500, hasta 40 min $800, hasta 60 min $1500, luego $500 cada 20 min");
  });
  it("ignora formatos desconocidos", () => {
    expect(parseSnapshot("v=2;name=X")).toBeNull();
    expect(parseSnapshot("")).toBeNull();
    expect(parseSnapshot("basura")).toBeNull();
  });
  it("agrupa las tarifas usadas", () => {
    const g = groupSnapshots([
      { tariff_snapshot: general, entry_at: "2026-10-27T10:00:00Z" },
      { tariff_snapshot: general, entry_at: "2026-10-27T12:00:00Z" },
      { tariff_snapshot: "x", entry_at: "2026-10-27T12:00:00Z" },
    ]);
    expect(g.uses).toHaveLength(1);
    expect(g.uses[0]).toMatchObject({ count: 2, lastUsed: "2026-10-27T12:00:00Z" });
    expect(g.unreadable).toBe(1);
  });
});

describe("errores del servidor", () => {
  it("clasifica sesión, permiso y red", () => {
    expect(describeError({ code: "PGRST303", message: "JWT expired" })?.kind).toBe("sesion");
    expect(describeError({ code: "42501", message: "permission denied for table audit_log" })?.kind).toBe("permiso");
    expect(describeError({ message: "TypeError: fetch failed" })?.kind).toBe("conexion");
    expect(describeError({ code: "XX", message: "otra" })?.kind).toBe("otro");
    expect(describeError(null)).toBeNull();
  });
  it("muestra el motivo que da la función del servidor", () => {
    expect(actionErrorText({ code: "42501", message: "Nadie puede decidir su propia solicitud" }, "x")).toBe("Nadie puede decidir su propia solicitud");
    expect(actionErrorText({ code: "PGRST303", message: "JWT expired" }, "x")).toMatch(/sesión venció/);
    expect(actionErrorText(null, "x")).toBe("x");
  });
});

describe("filtros", () => {
  it("normaliza la patente como la app", () => {
    expect(plateQuery({ patente: " ab-cd 12 " })).toBe("ABCD12");
    expect(plateQuery({ patente: "%' or 1=1" })).toBe("OR11");
    expect(plateQuery({})).toBe("");
  });
  it("solo acepta valores conocidos", () => {
    expect(oneOf({ estado: "ACTIVE" }, "estado", STAY_STATUS)).toBe("ACTIVE");
    expect(oneOf({ estado: "DROP" }, "estado", STAY_STATUS)).toBe("todos");
    expect(pageOf({ pagina: "3" })).toBe(3);
    for (const p of ["0", "-1", "1.5", "abc", "99999"]) expect(pageOf({ pagina: p })).toBe(1);
    expect(rangeOf(2)).toEqual([50, 99]);
  });
  it("modalidad por la marca qm de la instantánea", () => {
    expect(modeFilter("todas")).toBeNull();
    expect(modeFilter("TRUCK")).toEqual({ like: "%;qm=TRUCK%" });
    expect(modeFilter("SIN")).toEqual({ notLike: "%;qm=%" });
    expect(withParams("/estadias", { estado: "todos", patente: "AB", pagina: undefined })).toBe("/estadias?patente=AB");
  });
});

describe("formulario de acceso", () => {
  it("valida correo y contraseña", () => {
    expect(readCredentials(form({ email: " Dueno@Ejemplo.cl ", password: "x" }))).toEqual({ ok: true, email: "dueno@ejemplo.cl", password: "x" });
    expect(readCredentials(form({ email: "no", password: "x" })).ok).toBe(false);
    expect(readCredentials(form({ email: "a@b.cl", password: "" })).ok).toBe(false);
  });
  it("no revela si el correo existe", () => {
    expect(loginErrorText({ code: "invalid_credentials", status: 400 })).toBe("Correo o contraseña incorrectos.");
    expect(loginErrorText({ status: 429 })).toMatch(/Demasiados/);
  });
});

describe("decisiones", () => {
  const id = "3f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5b";
  it("valida la decisión antes de llamar al servidor", () => {
    expect(parseDecision(form({ id, decision: "AUTHORIZED" }))).toEqual({ ok: true, value: { id, decision: "AUTHORIZED", note: null } });
    expect(parseDecision(form({ id, decision: "DELETE" })).ok).toBe(false);
    expect(parseDecision(form({ id: "1; drop", decision: "REJECTED" })).ok).toBe(false);
    expect(parseDecision(form({ id, decision: "REJECTED", note: "x".repeat(501) })).ok).toBe(false);
  });
  it("la resolución pide al menos 3 caracteres, como resolve_incident", () => {
    expect(parseResolution(form({ id, note: " ok " })).ok).toBe(false);
    expect(parseResolution(form({ id, note: "Revisado con la cámara" }))).toEqual({ ok: true, value: { id, resolution: "Revisado con la cámara" } });
  });
  it("muestra los botones según la regla del servidor", () => {
    const req = { request_type: "PAYMENT_VOID", requested_by: "otra", status: "PENDING_AUTHORIZATION" };
    expect(mayDecide("OWNER", "yo", req, new Set()).ok).toBe(true);
    expect(mayDecide("SUPERVISOR", "yo", req, new Set()).ok).toBe(false);
    expect(mayDecide("SUPERVISOR", "yo", req, new Set(["PAYMENT_VOID"])).ok).toBe(true);
    // Acceso total: el dueño decide también lo que pidió; la supervisora, no.
    expect(mayDecide("OWNER", "otra", req, new Set())).toEqual({ ok: true });
    expect(mayDecide("SUPERVISOR", "otra", req, new Set(["PAYMENT_VOID"]))).toEqual({ ok: false, reason: "Es tu propia solicitud: la decide otra persona o el dueño." });
    expect(mayDecide("OWNER", "yo", { ...req, status: "AUTHORIZED" }, new Set()).ok).toBe(false);
  });
  it("la salida con saldo la decide solo el dueño, aunque una regla diga otra cosa", () => {
    const req = { request_type: "EXIT_WITH_BALANCE", requested_by: "otra", status: "PENDING_AUTHORIZATION" };
    expect(mayDecide("SUPERVISOR", "yo", req, new Set(["EXIT_WITH_BALANCE"])).ok).toBe(false);
    expect(mayDecide("OWNER", "yo", req, new Set()).ok).toBe(true);
    const types = ["STAY_VOID", "EXIT_WITH_BALANCE"];
    expect(parseRule(form({ type: "EXIT_WITH_BALANCE", supervisor: "true" }), types).ok).toBe(false);
    expect(parseRule(form({ type: "EXIT_WITH_BALANCE", supervisor: "false" }), types).ok).toBe(true);
    expect(parseRule(form({ type: "STAY_VOID", supervisor: "true" }), types).ok).toBe(true);
  });
  it("muestra lo exacto que se pide: patente nueva o saldo máximo", () => {
    expect(requestDetail("STAY_PLATE_CORRECTION", { plateAfter: "AB1234" })).toBe("Patente nueva: AB1234");
    expect(requestDetail("EXIT_WITH_BALANCE", { maxBalanceClp: 1500 })).toMatch(/^Saldo máximo: \$\s?1\.500$/);
    expect(requestDetail("EXIT_WITH_BALANCE", { maxBalanceClp: "x" })).toBeNull();
    expect(requestDetail("STAY_VOID", {})).toBeNull();
    expect(requestDetail("STAY_VOID", null)).toBeNull();
  });
  it("muestra el vencimiento de la pendiente y de la autorizada sin usar, no de las demás", () => {
    const at = "2026-10-30T22:00:00+00:00";
    expect(showsDeadline("PENDING_AUTHORIZATION", at)).toBe(true);
    expect(showsDeadline("AUTHORIZED", at)).toBe(true);
    for (const s of ["APPLIED", "REJECTED", "EXPIRED", "CANCELLED"]) expect(showsDeadline(s, at)).toBe(false);
    expect(showsDeadline("AUTHORIZED", null)).toBe(false);
  });
});

describe("textos", () => {
  it("traduce estados y deja visibles los desconocidos", () => {
    expect(stayStatus("ACTIVE").text).toBe("Dentro");
    expect(stayStatus("NUEVO").text).toBe("NUEVO");
    expect(incidentType("SHIFT_OVERLAP")).toBe("Cajas superpuestas");
    expect(incidentType("UNAUTHORIZED_SHIFT_CLOSE")).toBe("Cierre de caja sin rol de supervisión");
    expect(incidentType("SPECIAL_TICKET_OVERUSED")).toBe("Ticket especial usado más veces de lo permitido");
  });
});

describe("origen de las peticiones", () => {
  const h = (v: Record<string, string>) => new Headers(v);
  it("rechaza otros sitios y acepta el propio", () => {
    expect(isCrossSiteRequest(h({ "sec-fetch-site": "cross-site" }), "panel.test")).toBe(true);
    expect(isCrossSiteRequest(h({ "sec-fetch-site": "same-site" }), "panel.test")).toBe(true);
    expect(isCrossSiteRequest(h({ "sec-fetch-site": "same-origin" }), "panel.test")).toBe(false);
    expect(isCrossSiteRequest(h({ origin: "https://otro.example" }), "panel.test")).toBe(true);
    expect(isCrossSiteRequest(h({ origin: "null" }), "panel.test")).toBe(true);
    expect(isCrossSiteRequest(h({ origin: "https://panel.test" }), "panel.test")).toBe(false);
    expect(isCrossSiteRequest(h({}), "panel.test")).toBe(false);
  });
  it("distingue Auth caído de sesión vencida", () => {
    expect(isAuthOutage({ name: "AuthRetryableFetchError", status: 0 })).toBe(true);
    expect(isAuthOutage({ name: "AuthApiError", status: 503 })).toBe(true);
    expect(isAuthOutage({ name: "AuthSessionMissingError", status: 400 })).toBe(false);
    expect(isAuthOutage(null)).toBe(false);
  });
});

describe("Content-Security-Policy", () => {
  it("PANEL_CSP: solo report-only y enforce encienden la política", () => {
    expect(cspMode(undefined)).toBe("off");
    expect(cspMode("")).toBe("off");
    expect(cspMode("true")).toBe("off");
    expect(cspMode(" Report-Only ")).toBe("report-only");
    expect(cspMode("enforce")).toBe("enforce");
  });

  it("el hash permitido es exactamente el estilo que escribe next/image", async () => {
    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode("color:transparent"));
    expect(NEXT_IMAGE_STYLE_HASH).toBe(`sha256-${Buffer.from(digest).toString("base64")}`);
  });

  it("producción: sin eval ni estilos en línea libres; desarrollo: lo que pide React", () => {
    const prod = buildCsp("abc", { dev: false, https: true });
    expect(prod).toContain("script-src 'self' 'nonce-abc' 'strict-dynamic';");
    expect(prod).not.toMatch(/unsafe-eval|unsafe-inline/);
    expect(prod).toContain("upgrade-insecure-requests");
    const dev = buildCsp("abc", { dev: true, https: false });
    expect(dev).toContain("'unsafe-eval'");
    expect(dev).not.toContain("upgrade-insecure-requests");
  });
});

describe("retiros, gastos y conciliación", () => {
  const id = "3f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5b";
  const other = "4f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5c";
  const me = "00000000-0000-4000-8000-000000000001";

  it("la revisión exige ids, decisión y motivo como el servidor", () => {
    expect(parseMovementReview(form({ id, movement: other, decision: "APPROVED", note: "  Banco PRUEBA " }))).toEqual({
      ok: true,
      value: { id, movement: other, decision: "APPROVED", note: "Banco PRUEBA" },
    });
    expect(parseMovementReview(form({ id, movement: other, decision: "APPROVED", note: "ok" })).ok).toBe(false);
    expect(parseMovementReview(form({ id, movement: other, decision: "AUTHORIZED", note: "Banco" })).ok).toBe(false);
    expect(parseMovementReview(form({ id: "x", movement: other, decision: "REJECTED", note: "Banco" })).ok).toBe(false);
    expect(parseMovementReview(form({ id, movement: other, decision: "REJECTED", note: "x".repeat(501) })).ok).toBe(false);
  });

  it("la conciliación exige ids, resultado y nota como el servidor", () => {
    expect(parseReconciliation(form({ id, payment: other, result: "NOT_RECEIVED", note: "Cartola PRUEBA" })).ok).toBe(true);
    expect(parseReconciliation(form({ id, payment: other, result: "VERIFIED", note: "Cartola" })).ok).toBe(false);
    expect(parseReconciliation(form({ id, payment: "x", result: "RECEIVED", note: "Cartola" })).ok).toBe(false);
    expect(parseReconciliation(form({ id, payment: other, result: "RECEIVED", note: " " })).ok).toBe(false);
  });

  it("solo se revisa lo que está en revisión, una vez, por personal y no lo propio", () => {
    const m = { user_id: other, submitted_by: other };
    expect(mayReviewMovement("SUPERVISOR", me, m, { flagged: true, reviewed: false })).toEqual({ ok: true });
    expect(mayReviewMovement("OWNER", me, m, { flagged: false, reviewed: false }).ok).toBe(false);
    expect(mayReviewMovement("OWNER", me, m, { flagged: true, reviewed: true }).ok).toBe(false);
    expect(mayReviewMovement("EMPLOYEE", me, m, { flagged: true, reviewed: false }).ok).toBe(false);
    // Acceso total: el dueño revisa también lo suyo; la supervisora, no.
    expect(mayReviewMovement("OWNER", me, { user_id: me, submitted_by: other }, { flagged: true, reviewed: false }).ok).toBe(true);
    expect(mayReviewMovement("OWNER", me, { user_id: null, submitted_by: me }, { flagged: true, reviewed: false }).ok).toBe(true);
    expect(mayReviewMovement("SUPERVISOR", me, { user_id: me, submitted_by: other }, { flagged: true, reviewed: false }).ok).toBe(false);
    expect(mayReviewMovement("SUPERVISOR", me, { user_id: null, submitted_by: me }, { flagged: true, reviewed: false }).ok).toBe(false);
  });

  it("la conciliación sigue el orden del servidor", () => {
    const p = { status: "CONFIRMED", verification: "DECLARED_UNVERIFIED", user_id: other };
    expect(mayReconcile("SUPERVISOR", me, p, [])).toEqual({ ok: true, results: ["RECEIVED", "NOT_RECEIVED"] });
    // Después de «no recibido» solo cabe «recibido»; después de «recibido», nada.
    expect(mayReconcile("OWNER", me, p, [{ result: "NOT_RECEIVED" }])).toEqual({ ok: true, results: ["RECEIVED"] });
    expect(mayReconcile("OWNER", me, p, [{ result: "NOT_RECEIVED" }, { result: "RECEIVED" }]).ok).toBe(false);
    expect(mayReconcile("OWNER", me, { ...p, verification: "CASH_RECEIVED" }, []).ok).toBe(false);
    expect(mayReconcile("OWNER", me, { ...p, status: "VOIDED" }, []).ok).toBe(false);
    // Acceso total: el dueño concilia también sus cobros; la supervisora, no.
    expect(mayReconcile("OWNER", me, { ...p, user_id: me }, []).ok).toBe(true);
    expect(mayReconcile("SUPERVISOR", me, { ...p, user_id: me }, []).ok).toBe(false);
    expect(mayReconcile("EMPLOYEE", me, p, []).ok).toBe(false);
  });

  it("textos de gasto, revisión, conciliación e incidencias nuevas", () => {
    expect(cashMovement("EXPENSE").text).toBe("Gasto");
    expect(movementReview("REJECTED").text).toBe("No aprobado");
    expect(reconciliation("NOT_RECEIVED").text).toBe("No recibido");
    expect(incidentType("UNAUTHORIZED_CASH_WITHDRAWAL")).toBe("Retiro de caja sin rol de supervisión");
    expect(incidentType("UNAUTHORIZED_CASH_EXPENSE")).toBe("Gasto de caja sin rol de supervisión");
    expect(incidentType("ELECTRONIC_PAYMENT_NOT_RECEIVED")).toBe("Pago electrónico no recibido");
  });

  it("reconoce una tabla o función que el servidor aún no tiene", () => {
    expect(isMissingOnServer({ code: "PGRST205" })).toBe(true);
    expect(isMissingOnServer({ code: "PGRST202" })).toBe(true);
    expect(isMissingOnServer({ code: "42501" })).toBe(false);
    expect(isMissingOnServer(null)).toBe(false);
  });
});

describe("aprobación, ejecución e incidencias (P19)", () => {
  const me = "3f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5b";
  const other = "4f1c2a4b-5d6e-4f70-8a9b-0c1d2e3f4a5c";

  it("confirmar la ejecución exige movimiento válido y nota de 3 a 500 caracteres", () => {
    expect(parseExecution(form({ id: me, movement: other, note: "  Sobre PRUEBA  " }))).toEqual({ ok: true, value: { id: me, movement: other, note: "Sobre PRUEBA" } });
    expect(parseExecution(form({ id: me, movement: other, note: "x" })).ok).toBe(false);
    expect(parseExecution(form({ id: me, movement: other, note: "x".repeat(501) })).ok).toBe(false);
    expect(parseExecution(form({ id: "no", movement: other, note: "Sobre PRUEBA" })).ok).toBe(false);
  });

  it("solo se ofrece confirmar lo autorizado sin ejecutar, a supervisión; lo propio solo el dueño", () => {
    const m = { user_id: other, submitted_by: other };
    expect(mayConfirmExecution("SUPERVISOR", me, m, "APPROVED_PENDING_EXECUTION")).toEqual({ ok: true });
    expect(mayConfirmExecution("OWNER", me, m, "APPROVED_PENDING_EXECUTION")).toEqual({ ok: true });
    // Pendiente, no aprobado o ya confirmado: no hay nada que ejecutar.
    for (const state of ["PENDING_REVIEW", "REJECTED", "CONFIRMED"]) expect(mayConfirmExecution("OWNER", me, m, state).ok).toBe(false);
    expect(mayConfirmExecution("EMPLOYEE", me, m, "APPROVED_PENDING_EXECUTION").ok).toBe(false);
    expect(mayConfirmExecution("SUPERVISOR", me, { user_id: null, submitted_by: me }, "APPROVED_PENDING_EXECUTION").ok).toBe(false);
    expect(mayConfirmExecution("OWNER", me, { user_id: null, submitted_by: me }, "APPROVED_PENDING_EXECUTION")).toEqual({ ok: true });
  });

  it("la supervisora no resuelve lo que trata de ella; el dueño resuelve todo", () => {
    const base = { status: "OPEN", operation: null, payment: null };
    expect(mayResolve("SUPERVISOR", me, base)).toEqual({ ok: true });
    expect(mayResolve("SUPERVISOR", me, { ...base, operation: { submitted_by: other, actor_user_id: me } }).ok).toBe(false);
    expect(mayResolve("SUPERVISOR", me, { ...base, operation: { submitted_by: me, actor_user_id: null } }).ok).toBe(false);
    expect(mayResolve("SUPERVISOR", me, { ...base, payment: { user_id: me } }).ok).toBe(false);
    expect(mayResolve("SUPERVISOR", me, { ...base, operation: { submitted_by: other, actor_user_id: other }, payment: { user_id: other } })).toEqual({ ok: true });
    expect(mayResolve("OWNER", me, { ...base, payment: { user_id: me } })).toEqual({ ok: true });
    expect(mayResolve("EMPLOYEE", me, base).ok).toBe(false);
    expect(mayResolve("OWNER", me, { ...base, status: "RESOLVED" }).ok).toBe(false);
  });

  it("textos de los estados", () => {
    expect(moveState("CONFIRMED").text).toBe("Confirmado");
    expect(moveState("PENDING_REVIEW").text).toBe("En revisión");
    expect(moveState("APPROVED_PENDING_EXECUTION").text).toBe("Autorizado, sin ejecutar");
    expect(moveState("REJECTED").text).toBe("No aprobado");
    expect(incidentType("POSSIBLE_DOUBLE_CHARGE")).toBe("Posible cobro doble");
  });

  it("nuevo intento de cobro: solo tras «no recibido», nunca si se recibió, una vez y no sobre lo propio", () => {
    const nr = [{ result: "NOT_RECEIVED" }];
    expect(parseRetry(form({ id: me, payment: other, note: " Cliente PRUEBA " }))).toEqual({ ok: true, value: { id: me, payment: other, note: "Cliente PRUEBA" } });
    expect(parseRetry(form({ id: me, payment: other, note: "x" })).ok).toBe(false);
    expect(mayAuthorizeRetry("SUPERVISOR", me, { user_id: other }, nr, false)).toEqual({ ok: true });
    expect(mayAuthorizeRetry("SUPERVISOR", me, { user_id: other }, [], false).ok).toBe(false);
    expect(mayAuthorizeRetry("OWNER", me, { user_id: other }, [...nr, { result: "RECEIVED" }], false).ok).toBe(false);
    expect(mayAuthorizeRetry("OWNER", me, { user_id: other }, nr, true).ok).toBe(false);
    expect(mayAuthorizeRetry("SUPERVISOR", me, { user_id: me }, nr, false).ok).toBe(false);
    expect(mayAuthorizeRetry("OWNER", me, { user_id: me }, nr, false)).toEqual({ ok: true });
    expect(mayAuthorizeRetry("EMPLOYEE", me, { user_id: other }, nr, false).ok).toBe(false);
  });
});

describe("cambio de contraseña", () => {
  const form = (actual: string, nueva: string, repetir = nueva) => {
    const f = new FormData();
    f.set("actual", actual);
    f.set("nueva", nueva);
    f.set("repetir", repetir);
    return f;
  };
  it("acepta una contraseña nueva válida", () => {
    expect(readPasswordChange(form("vieja-clave-1", "nueva-clave-segura"))).toEqual({ ok: true, current: "vieja-clave-1", next: "nueva-clave-segura" });
  });
  it("rechaza lo incompleto, corto, distinto o repetido", () => {
    expect(readPasswordChange(form("", "nueva-clave-segura")).ok).toBe(false);
    expect(readPasswordChange(form("vieja", "corta")).ok).toBe(false);
    expect(readPasswordChange(form("vieja", "nueva-clave-segura", "otra-clave-segura")).ok).toBe(false);
    expect(readPasswordChange(form("misma-clave-larga", "misma-clave-larga")).ok).toBe(false);
    expect(readPasswordChange(form("vieja", "ñ".repeat(40))).ok).toBe(false);
  });
  it("traduce los errores de Supabase sin detalles internos", () => {
    expect(passwordChangeErrorText({ code: "weak_password" })).toMatch(/débil/);
    expect(passwordChangeErrorText({ status: 429 })).toMatch(/Demasiados/);
    expect(passwordChangeErrorText({ message: "x" })).toBe("No se pudo cambiar la contraseña.");
  });
});

describe("arqueo de tarjeta", () => {
  it("lee las claves de tarjeta del cierre y tolera cierres sin ellas", () => {
    expect(parseCardCount({ cardExpectedClp: 5000, cardDeclaredClp: 4000, cardDifferenceClp: -1000 })).toEqual({
      state: "ok", expectedClp: 5000, declaredClp: 4000, differenceClp: -1000,
    });
    expect(parseCardCount({ expectedCashClp: 1000, declaredCashClp: 1000 })).toEqual({ state: "none" });
    expect(parseCardCount(null)).toEqual({ state: "none" });
    expect(parseCardCount({ cardExpectedClp: "5000", cardDeclaredClp: 4000 })).toEqual({ state: "none" });
  });
  it("distingue medio de pago equivocado de un faltante real", () => {
    expect(cardVerdict(0, 0)).toBe("Efectivo y tarjeta cuadran.");
    expect(cardVerdict(1000, -1000)).toContain("medio de pago equivocado");
    expect(cardVerdict(-2000, 1000)).toMatch(/^Faltante/);
    expect(cardVerdict(0, 500)).toMatch(/^Sobrante/);
  });
});
