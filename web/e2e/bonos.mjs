// Prueba de punta a punta de evaluación de desempeño y bonos (propuesta P22) contra un
// Supabase LOCAL con P19–P22 y las semillas de panel.mjs y dinero.mjs. Va después de dinero.mjs.
//
//   PANEL_URL=http://127.0.0.1:3000 SUPABASE_URL=... SUPABASE_PUBLISHABLE_KEY=... E2E_PASSWORD=... node e2e/bonos.mjs
//
// Sesiones reales de Supabase Auth: el navegador recorre el panel como el dueño y la
// supervisora; las mismas cuentas (y la del empleado) llaman a la API para comprobar que el
// servidor rechaza lo que el panel no muestra.
import { randomUUID } from "node:crypto";
import { mkdir } from "node:fs/promises";
import { chromium } from "playwright";
import { createClient } from "@supabase/supabase-js";

const base = process.env.PANEL_URL ?? "http://127.0.0.1:3000";
const password = process.env.E2E_PASSWORD;
const url = process.env.SUPABASE_URL;
const key = process.env.SUPABASE_PUBLISHABLE_KEY;
if (!password || !url || !key) throw new Error("Faltan E2E_PASSWORD, SUPABASE_URL o SUPABASE_PUBLISHABLE_KEY");
const OWNER = "dueno.panel@example.com";
const SUPERVISOR = "supervisora.panel@example.com";
const EMPLOYEE = "empleado.panel@example.com";

// Un paso que falla queda registrado y la prueba sigue con los demás: así un defecto no
// esconde el resultado del resto. Al final, cualquier falla deja el proceso en rojo.
let passed = 0;
const failed = [];
const current = { page: null, errors: [] };
async function step(name, fn) {
  try {
    await fn();
    passed += 1;
    console.log(`ok ${passed} - ${name}`);
  } catch (e) {
    console.error(`FALLA: ${name}\n${e instanceof Error ? e.stack : e}`);
    if (current.page) {
      const alerts = await current.page.locator("[role=alert]").allInnerTexts().catch(() => []);
      console.error(`  página: ${current.page.url()}\n  avisos: ${alerts.join(" | ") || "ninguno"}`);
      if (process.env.E2E_SCREENSHOTS) {
        await mkdir(process.env.E2E_SCREENSHOTS, { recursive: true });
        await current.page.screenshot({ path: `${process.env.E2E_SCREENSHOTS}/bonos-falla.png`, fullPage: true }).catch(() => {});
      }
    }
    if (current.errors.length) console.error(`  errores del navegador:\n  ${current.errors.slice(-5).join("\n  ")}`);
    failed.push(name);
    // Que el paso siguiente empiece sin la sesión del navegador que quedó a medias.
    await current.page?.context().clearCookies().catch(() => {});
  }
}
function assert(cond, msg) {
  if (!cond) throw new Error(msg);
}

// ── API con sesión real ──
async function session(email) {
  const client = createClient(url, key, { auth: { persistSession: false, autoRefreshToken: false } });
  const { data, error } = await client.auth.signInWithPassword({ email, password });
  if (error) throw new Error(`No pudo iniciar sesión ${email}: ${error.message}`);
  return { client, id: data.user.id };
}
/** El código de Postgres con que el servidor rechazó la llamada, o "PERMITIDO". */
async function rpcCode(who, fn, args) {
  const { error } = await who.client.rpc(fn, args);
  return error ? error.code : "PERMITIDO";
}
async function rpcOk(who, fn, args) {
  const { data, error } = await who.client.rpc(fn, args);
  if (error) throw new Error(`${fn}: ${error.code} ${error.message}`);
  return data;
}
// ── Navegador ──
async function login(page, email) {
  await page.goto(`${base}/login`);
  await page.fill('input[name="email"]', email);
  await page.fill('input[name="password"]', password);
  await page.click('button[type="submit"]');
  await page.waitForFunction(() => !location.pathname.startsWith("/login") || document.querySelector("[role=alert]"));
  await page.waitForLoadState();
  assert(!new URL(page.url()).pathname.startsWith("/login"), `${email} no entró`);
}
async function logout(page) {
  await page.click('button:has-text("Cerrar sesión")');
  await page.waitForURL(/\/login\?motivo=salida/);
}
const row = (page, text) => page.locator("tr", { hasText: text });
/** Espera que la fila contenga el texto (el panel la vuelve a pintar tras la acción). */
async function rowHas(page, rowText, expected) {
  await row(page, rowText).filter({ hasText: expected }).first().waitFor({ timeout: 15000 });
}

/** Día local de Santiago, AAAA-MM-DD, desplazado n días. */
function santiagoDay(n = 0) {
  const d = new Date(Date.now() + n * 24 * 3600 * 1000);
  return new Intl.DateTimeFormat("en-CA", { timeZone: "America/Santiago", year: "numeric", month: "2-digit", day: "2-digit" }).format(d);
}
async function openDetails(scope, summary) {
  const d = scope.locator("details", { has: scope.page().locator(`summary:has-text("${summary}")`) }).first();
  if ((await d.getAttribute("open")) === null) await d.locator("summary").first().click();
  return d;
}
const PLAN = `PRUEBA Bono e2e ${Date.now()}`;

const emp = await session(EMPLOYEE);
const sup = await session(SUPERVISOR);
const own = await session(OWNER);
const monthStart = `${santiagoDay().slice(0, 8)}01`;

const browser = await chromium.launch();
try {
  const ctx = await browser.newContext({ locale: "es-CL" });
  const page = await ctx.newPage();
  current.page = page;
  page.on("console", (m) => m.type() === "error" && current.errors.push(m.text()));

  await step("servidor: cada rol ve solo el desempeño que le corresponde", async () => {
    const from = new Date(Date.now() - 40 * 24 * 3600 * 1000).toISOString();
    const to = new Date(Date.now() + 3600 * 1000).toISOString();
    const self = await rpcOk(emp, "employee_performance", { p_user: emp.id, p_from: from, p_to: to, p_bucket: "day" });
    assert(self.employeeName === "PRUEBA Empleado" && Array.isArray(self.series) && self.series.length >= 40, `propio: ${JSON.stringify(self).slice(0, 200)}`);
    assert((await rpcCode(emp, "employee_performance", { p_user: sup.id, p_from: from, p_to: to })) === "42501", "empleado vio a la supervisora");
    assert((await rpcCode(emp, "team_performance", { p_from: from, p_to: to })) === "42501", "empleado vio el equipo");
    const supTeam = await rpcOk(sup, "team_performance", { p_from: from, p_to: to });
    const names = supTeam.map((r) => r.display_name).sort();
    assert(JSON.stringify(names) === JSON.stringify(["PRUEBA Empleado", "PRUEBA Supervisora"]), `supervisora ve: ${names}`);
    assert((await rpcCode(sup, "employee_performance", { p_user: own.id, p_from: from, p_to: to })) === "42501", "supervisora vio al dueño");
    const ownTeam = await rpcOk(own, "team_performance", { p_from: from, p_to: to });
    const e = ownTeam.find((r) => r.employee_id === emp.id);
    assert(e && e.metrics.entries + e.metrics.exits === e.metrics.operations, `métricas: ${JSON.stringify(e)}`);
    console.log(`  métricas reales del empleado (40 días): ${JSON.stringify(e.metrics)}`);
    for (const who of [emp, sup]) {
      assert((await rpcCode(who, "save_bonus_plan", { p_id: randomUUID(), p_name: "PRUEBA intruso", p_eligible_roles: ["EMPLOYEE"], p_active: true })) === "42501", "creó un plan");
    }
  });

  await step("dueño: el panel muestra el equipo del mes y el detalle por grupos, con lo informativo aparte", async () => {
    await login(page, OWNER);
    await page.goto(`${base}/desempeno`);
    await page.getByText("Este mes", { exact: false }).first().waitFor();
    const r = row(page, "PRUEBA Empleado");
    await r.first().waitFor();
    await r.getByRole("link", { name: "PRUEBA Empleado" }).click();
    await page.waitForURL(/persona=/);
    for (const g of ["Turnos y operaciones", "Cobros por método", "Control de caja", "Informativo (no penaliza)"]) {
      await page.getByRole("heading", { name: g }).waitFor();
    }
    await page.getByText("Ningún plan de bonos puede usarlas").waitFor();
    await page.getByRole("heading", { name: /Evolución por día/ }).waitFor();
    await page.selectOption('select[name="tramo"]', "week");
    await page.getByRole("button", { name: "Filtrar" }).click();
    await page.waitForURL(/tramo=week/);
    assert(page.url().includes("persona="), "perdió la persona al cambiar el tramo");
    await page.getByRole("heading", { name: /Evolución por semana/ }).waitFor();
  });

  await step("dueño: crea un plan y publica una versión sin valores por defecto", async () => {
    await page.goto(`${base}/bonos?vista=planes`);
    const card = page.locator("section", { has: page.getByRole("heading", { name: "Nuevo plan" }) });
    await card.locator('input[name="name"]').fill(PLAN);
    await card.locator('input[name="roles"][value="EMPLOYEE"]').check();
    await card.locator('input[name="active"][value="true"]').check();
    await card.getByRole("button", { name: "Crear plan" }).click();
    const planCard = page.locator("section", { has: page.getByRole("heading", { name: PLAN }) });
    await planCard.waitFor({ timeout: 15000 });
    await planCard.getByText("Sin versiones publicadas").waitFor();
    const form = await openDetails(planCard, "Publicar una versión nueva");
    // Vacío: el panel no completa nada solo; el navegador exige cada campo.
    await form.getByRole("button", { name: "Publicar versión" }).click();
    assert((await form.locator("input:invalid, textarea:invalid").count()) >= 5, "el formulario vacío no exige los campos");
    await form.locator('input[name="base"]').fill("1000");
    await form.locator('input[name="umbral"]').fill("0");
    await form.locator('input[name="tope"]').fill("5000");
    await form.locator('input[name="turnosMin"]').fill("0");
    await form.locator('textarea[name="note"]').fill("PRUEBA versión e2e");
    // Sin ninguna métrica elegida, el servidor del panel lo rechaza.
    await form.getByRole("button", { name: "Publicar versión" }).click();
    await form.locator("[role=alert]", { hasText: "al menos una métrica" }).waitFor();
    await planCard.getByText("Sin versiones publicadas").waitFor();
    await form.locator('select[name="uso_operations"]').selectOption("meta");
    await form.locator('input[name="peso_operations"]').fill("1");
    await form.locator('input[name="meta_operations"]').fill("1");
    await form.locator('input[name="tope_operations"]').fill("100");
    await form.getByRole("button", { name: "Publicar versión" }).click();
    await planCard.getByText("Versión 1").waitFor({ timeout: 15000 });
    await planCard.getByText("Ingresos + salidas, peso 1: meta 1").waitFor();
  });

  await step("dueño: el estimado de un periodo en curso no se puede guardar; uno cerrado queda «Calculado»", async () => {
    await page.goto(`${base}/bonos?vista=calcular`);
    await page.locator('select[name="version"]').selectOption({ label: `${PLAN} · v1` });
    await page.locator('select[name="persona"]').selectOption({ label: "PRUEBA Empleado (Empleado)" });
    await page.fill('input[name="desde"]', monthStart);
    await page.fill('input[name="hasta"]', santiagoDay());
    await page.getByRole("button", { name: "Ver estimado" }).click();
    await page.getByText("El periodo aún no termina").waitFor();
    assert((await page.getByRole("button", { name: "Guardar evaluación (Calculada)" }).count()) === 0, "dejó guardar un periodo abierto");
    await page.getByText(/Puntaje .* total \$/).waitFor();

    await page.fill('input[name="desde"]', santiagoDay(-7));
    await page.fill('input[name="hasta"]', santiagoDay(-1));
    await page.getByRole("button", { name: "Ver estimado" }).click();
    await page.getByRole("button", { name: "Guardar evaluación (Calculada)" }).click();
    await page.getByText("Evaluación guardada como «Calculada»").waitFor({ timeout: 15000 });
    await page.goto(`${base}/bonos`);
    await rowHas(page, "PRUEBA Empleado", "Calculado, falta revisión");
    await logout(page);
  });

  await step("supervisora: revisa la evaluación del empleado, pero no decide ni paga", async () => {
    const ev = (await own.client.from("bonus_evaluation").select("id, estimated_clp").eq("employee_id", emp.id)).data.find(Boolean);
    assert(ev, "no hay evaluación");
    assert((await rpcCode(sup, "decide_bonus_evaluation", { p_id: ev.id, p_decision: "APPROVED", p_final_amount_clp: 1, p_note: "PRUEBA" })) === "42501", "supervisora decidió");
    await login(page, SUPERVISOR);
    await page.goto(`${base}/bonos`);
    const r = row(page, "PRUEBA Empleado").first();
    const d = await openDetails(r, "Ver");
    assert((await d.getByRole("button", { name: "Registrar decisión" }).count()) === 0, "la supervisora ve la decisión");
    await d.locator('textarea[name="note"]').fill("PRUEBA revisé turnos y cobros");
    await d.getByRole("button", { name: "Marcar revisada" }).click();
    await rowHas(page, "PRUEBA Empleado", "Revisado, falta decisión");
    await logout(page);
  });

  await step("dueño: aprueba con un monto distinto y nota; aprobado no es pagado; el pago no toca la caja", async () => {
    const movesBefore = (await own.client.from("cash_movement").select("id")).data.length;
    await login(page, OWNER);
    await page.goto(`${base}/bonos`);
    let d = await openDetails(row(page, "PRUEBA Empleado").first(), "Ver");
    await d.locator('input[name="decision"][value="APPROVED"]').check();
    await d.locator('input[name="final"]').fill("1500");
    await d.getByRole("button", { name: "Registrar decisión" }).click();
    await d.locator("[role=alert]", { hasText: "necesita una nota" }).waitFor();
    await d.locator('input[name="decision"][value="APPROVED"]').check();
    await d.locator('input[name="final"]').fill("1500");
    await d.locator('textarea[name="note"]').fill("PRUEBA ajuste acordado");
    await d.getByRole("button", { name: "Registrar decisión" }).click();
    await rowHas(page, "PRUEBA Empleado", "Aprobado, sin pagar");
    d = await openDetails(row(page, "PRUEBA Empleado").first(), "Ver");
    await d.locator('input[name="fechaPago"]').fill(santiagoDay());
    await d.locator('input[name="reference"]').fill("PRUEBA TRF-1");
    await d.getByRole("button", { name: "Registrar pago" }).click();
    await rowHas(page, "PRUEBA Empleado", "Pagado");
    const movesAfter = (await own.client.from("cash_movement").select("id")).data.length;
    assert(movesAfter === movesBefore, `el pago movió la caja: ${movesBefore} → ${movesAfter}`);
    await logout(page);
  });

  await step("auditoría e inmutabilidad: queda quién hizo cada paso y nadie reescribe lo decidido", async () => {
    const ev = (await own.client.from("bonus_evaluation").select("*").eq("employee_id", emp.id)).data[0];
    assert(ev.status === "APPROVED" && ev.final_amount_clp === 1500 && ev.reviewed_by === sup.id && ev.decided_by === own.id, JSON.stringify(ev));
    const audit = await own.client.from("audit_log").select("action, actor_id").eq("table_name", "bonus_evaluation").eq("row_id", ev.id);
    const actors = new Set(audit.data.map((a) => a.actor_id));
    assert(audit.data.length >= 3 && actors.has(own.id) && actors.has(sup.id), `auditoría: ${JSON.stringify(audit.data)}`);
    const upd = await own.client.from("bonus_evaluation").update({ final_amount_clp: 99999 }).eq("id", ev.id).select();
    assert(upd.error || upd.data.length === 0, "se pudo editar la tabla directo");
    const mine = await emp.client.from("bonus_evaluation").select("id, status");
    assert(mine.data.length === 1 && mine.data[0].status === "APPROVED", `empleado ve: ${JSON.stringify(mine.data)}`);
    assert((await rpcCode(emp, "review_bonus_evaluation", { p_id: ev.id, p_note: "PRUEBA propia" })) === "42501", "empleado revisó");
    const pay = await emp.client.from("bonus_payment").select("amount_clp");
    assert(pay.data.length === 1 && pay.data[0].amount_clp === 1500, `pago visible para el empleado: ${JSON.stringify(pay.data)}`);
  });

  console.log(`== ${passed} pasos de desempeño y bonos en verde, ${failed.length} con falla`);
  for (const f of failed) console.log(`   FALLA: ${f}`);
  if (failed.length) process.exitCode = 1;
} finally {
  await browser.close();
}
