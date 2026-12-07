// Prueba de punta a punta del dinero en el panel (P14–P19) contra un Supabase LOCAL con
// P19 aplicada y las semillas e2e/seed.sql y e2e/seed-dinero.sql. Va después de panel.mjs.
//
//   PANEL_URL=http://127.0.0.1:3000 SUPABASE_URL=... SUPABASE_PUBLISHABLE_KEY=... E2E_PASSWORD=... node e2e/dinero.mjs
//
// Dos caminos con sesiones reales de Supabase Auth (correo y contraseña, nunca un rol
// enviado por el cliente):
// - el navegador recorre el panel como lo haría la supervisora o el dueño;
// - las mismas cuentas llaman a la API con la clave publicable, para comprobar que el
//   servidor rechaza lo que el panel no muestra (ocultar un botón no basta) y para enviar
//   cobros como lo hace la app del teléfono.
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

// Ids de e2e/seed-dinero.sql.
const DEV_OPEN = "de000000-0000-4000-8000-0000000000d1";
const DEV_EMP2 = "de000000-0000-4000-8000-0000000000d2";
const SHIFT_EMP2 = "d5000000-0000-4000-8000-0000000000e2";
const SHIFT_SUP = "d5000000-0000-4000-8000-0000000000e3";
const MOVE_EMP = "d3000000-0000-4000-8000-000000000001";
const MOVE_SUP = "d3000000-0000-4000-8000-000000000003";
const STAY_NOT_RECEIVED = "d2000000-0000-4000-8000-00000000000a";
const STAY_RECEIVED = "d2000000-0000-4000-8000-00000000000b";
const PAY_NOT_RECEIVED = "d7000000-0000-4000-8000-00000000000a";
const PAY_RECEIVED = "d7000000-0000-4000-8000-00000000000b";
const PAY_SUP = "d7000000-0000-4000-8000-00000000000c";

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
        await current.page.screenshot({ path: `${process.env.E2E_SCREENSHOTS}/dinero-falla.png`, fullPage: true }).catch(() => {});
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
/** Un cobro en efectivo enviado como lo manda la app; devuelve la operación y el resultado. */
async function sendCashPayment(who, seq, stay, op = undefined) {
  const pay = op?.entityUuid ?? randomUUID();
  const operation = op ?? {
    operationId: randomUUID(),
    seq,
    type: "PAYMENT_REGISTERED",
    entityType: "PAYMENT",
    entityUuid: pay,
    stayUuid: stay,
    causationOperationId: null,
    deviceId: DEV_OPEN,
    actorUserRef: who.id,
    shiftRef: null,
    authorization: "NOT_REQUIRED",
    schemaVersion: 1,
    createdAt: Date.now(),
    payload: {
      paymentUuid: pay,
      stayUuid: stay,
      amountClp: 2000,
      methodName: "Efectivo",
      methodKind: "CASH",
      verification: "CASH_RECEIVED",
      reference: null,
      paidAt: Date.now(),
      idempotencyKey: `prueba-dinero-${pay}`,
    },
  };
  const res = await rpcOk(who, "ingest_operations", { p_device_id: DEV_OPEN, p_operations: [operation] });
  return { op: operation, res: res[0] };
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
/** Abre la confirmación del botón `trigger` en la fila, escribe la nota y confirma. */
async function confirmInRow(page, rowText, trigger, note, confirm) {
  const r = typeof rowText === "string" ? row(page, rowText) : rowText;
  await r.getByRole("button", { name: trigger, exact: true }).click();
  const dialog = page.locator("dialog[open]");
  await dialog.locator("textarea").fill(note);
  await dialog.getByRole("button", { name: confirm, exact: true }).click();
}
/** Espera que la fila contenga el texto (el panel la vuelve a pintar tras la acción). */
async function rowHas(page, rowText, expected) {
  await row(page, rowText).filter({ hasText: expected }).first().waitFor({ timeout: 15000 });
}
/** Celdas de la fila de Cajas del teléfono `device`, por el título de su columna. */
async function shiftCells(page, device) {
  await page.goto(`${base}/turnos`);
  // textContent: los títulos se ven en mayúsculas solo por CSS.
  const heads = await page.locator("table thead th").allTextContents();
  const r = row(page, device);
  await r.first().waitFor();
  assert((await r.count()) === 1, `esperaba una caja de ${device}`);
  const cells = await r.locator("td").allInnerTexts();
  return Object.fromEntries(heads.map((h, i) => [h.trim(), (cells[i] ?? "").trim()]));
}

const emp = await session(EMPLOYEE);
const sup = await session(SUPERVISOR);
const own = await session(OWNER);

const browser = await chromium.launch();
try {
  const ctx = await browser.newContext({ locale: "es-CL" });
  const page = await ctx.newPage();
  current.page = page;
  page.on("console", (m) => m.type() === "error" && current.errors.push(m.text()));

  // ─── P17/P19: retiros y gastos ───
  await step("supervisora: el retiro del empleado está en revisión y aprobarlo no lo ejecuta", async () => {
    await login(page, SUPERVISOR);
    await page.goto(`${base}/pagos?vista=movimientos`);
    await rowHas(page, "PRUEBA retiro del empleado", "En revisión");
    await confirmInRow(page, "PRUEBA retiro del empleado", "Aprobar", "PRUEBA aprobado en el panel", "Aprobar");
    await rowHas(page, "PRUEBA retiro del empleado", "Autorizado, sin ejecutar");
    await row(page, "PRUEBA retiro del empleado").getByRole("button", { name: "Confirmar ejecución" }).waitFor();
  });

  await step("supervisora: el gasto no aprobado conserva monto y motivo y no se puede ejecutar", async () => {
    await confirmInRow(page, "PRUEBA gasto del empleado", "No aprobar", "PRUEBA sin boleta", "No aprobar");
    await rowHas(page, "PRUEBA gasto del empleado", "No aprobado");
    const text = await row(page, "PRUEBA gasto del empleado").innerText();
    assert(text.includes("$800") && text.includes("Motivo: PRUEBA sin boleta"), `fila del gasto: ${text}`);
    assert((await row(page, "PRUEBA gasto del empleado").getByRole("button", { name: "Confirmar ejecución" }).count()) === 0, "un gasto no aprobado no se ejecuta");
    const { data } = await sup.client.rpc("cash_movement_states");
    const gasto = data.find((m) => m.amount_clp === 800);
    assert(gasto?.state === "REJECTED" && gasto.review_note === "PRUEBA sin boleta", `estado del gasto: ${JSON.stringify(gasto)}`);
    assert((await rpcCode(sup, "confirm_cash_movement_execution", { p_id: randomUUID(), p_movement_id: gasto.movement_id, p_note: "PRUEBA" })) === "23514",
      "el servidor debía rechazar ejecutar un gasto no aprobado");
  });

  await step("cajas: lo aprobado sin ejecutar y lo no aprobado no bajan el efectivo confirmado; la caja abierta no muestra cierre", async () => {
    const c = await shiftCells(page, "PRUEBA Caja abierta");
    assert(c["Estado"] === "Abierta", `estado: ${c["Estado"]}`);
    for (const col of ["Cierre", "Esperado (teléfono)", "Contado", "Diferencia (teléfono)"]) assert(c[col] === "—", `${col} de una caja abierta: «${c[col]}»`);
    assert(c["Efectivo confirmado"].startsWith("$10.000") && !c["Efectivo confirmado"].includes("Al cierre"), `efectivo: ${c["Efectivo confirmado"]}`);
    assert(c["Sin confirmar"].includes("Autorizado sin ejecutar $1.500") && c["Sin confirmar"].includes("No aprobado $800"), `sin confirmar: ${c["Sin confirmar"]}`);
  });

  await step("supervisora: su propio retiro espera ejecución y no puede confirmarlo (panel y servidor)", async () => {
    await page.goto(`${base}/pagos?vista=movimientos`);
    await rowHas(page, "PRUEBA retiro de la supervisora", "Autorizado, sin ejecutar");
    await rowHas(page, "PRUEBA retiro de la supervisora", "Es tu propio movimiento");
    assert((await row(page, "PRUEBA retiro de la supervisora").getByRole("button", { name: "Confirmar ejecución" }).count()) === 0, "no debía ofrecer el botón");
    assert((await rpcCode(sup, "confirm_cash_movement_execution", { p_id: randomUUID(), p_movement_id: MOVE_SUP, p_note: "PRUEBA" })) === "42501",
      "el servidor debía rechazarlo");
  });

  await step("supervisora: confirma la salida del retiro del empleado; recién ahí baja el efectivo confirmado", async () => {
    await confirmInRow(page, "PRUEBA retiro del empleado", "Confirmar ejecución", "PRUEBA comprobante 001", "Confirmar");
    await rowHas(page, "PRUEBA retiro del empleado", "Salida confirmada");
    await rowHas(page, "PRUEBA retiro del empleado", "Confirmado");
    assert((await rpcCode(sup, "confirm_cash_movement_execution", { p_id: randomUUID(), p_movement_id: MOVE_EMP, p_note: "PRUEBA otra" })) === "23514",
      "una segunda ejecución debía rechazarse");
    const c = await shiftCells(page, "PRUEBA Caja abierta");
    assert(c["Efectivo confirmado"].startsWith("$8.500"), `efectivo: ${c["Efectivo confirmado"]}`);
    assert(!c["Sin confirmar"].includes("Autorizado sin ejecutar"), `sin confirmar: ${c["Sin confirmar"]}`);
    await logout(page);
  });

  // ─── P19: el cierre histórico y lo posterior ───
  await step("dueño: confirma el retiro de la supervisora después del cierre; el panel separa el cierre de lo posterior", async () => {
    await login(page, OWNER);
    const before = await shiftCells(page, "PRUEBA Caja de la supervisora");
    assert(before["Estado"] === "Cerrada", `estado: ${before["Estado"]}`);
    await page.goto(`${base}/pagos?vista=movimientos`);
    await confirmInRow(page, "PRUEBA retiro de la supervisora", "Confirmar ejecución", "PRUEBA depositado en el banco", "Confirmar");
    await rowHas(page, "PRUEBA retiro de la supervisora", "Salida confirmada");
    const after = await shiftCells(page, "PRUEBA Caja de la supervisora");
    for (const col of ["Cierre", "Esperado (teléfono)", "Contado", "Diferencia (teléfono)"]) {
      assert(after[col] === before[col], `${col} del teléfono cambió: «${before[col]}» → «${after[col]}»`);
    }
    assert(after["Esperado (teléfono)"] === "$1.500" && after["Contado"] === "$1.500", `arqueo del teléfono: ${JSON.stringify(after)}`);
    const e = after["Efectivo confirmado"];
    assert(e.startsWith("$1.500") && e.includes("Al cierre $2.000") && e.includes("1 revisión o ejecución después del cierre"), `efectivo: ${e}`);
  });

  // ─── P18/P19: conciliación y nuevos cobros ───
  // Desde el 07-11-2026 la tarjeta se cuadra en el cierre de caja (arqueo de tarjeta) y el panel
  // ya no ofrece «Recibido / No recibido». La función del servidor sigue y sus reglas se prueban aquí.
  await step("dueño: el panel ya no ofrece conciliar pagos; el servidor sigue registrando no recibido y recibido", async () => {
    await page.goto(`${base}/pagos`);
    await row(page, "PRBN01").first().waitFor();
    for (const name of ["Recibido", "No recibido"]) {
      assert((await page.getByRole("button", { name, exact: true }).count()) === 0, `el panel no debía ofrecer «${name}»`);
    }
    await rpcOk(own, "reconcile_payment", { p_id: randomUUID(), p_payment_id: PAY_NOT_RECEIVED, p_result: "NOT_RECEIVED", p_note: "PRUEBA no aparece en la cartola" });
    await rpcOk(own, "reconcile_payment", { p_id: randomUUID(), p_payment_id: PAY_RECEIVED, p_result: "RECEIVED", p_note: "PRUEBA abono en la cartola" });
    await rpcOk(own, "reconcile_payment", { p_id: randomUUID(), p_payment_id: PAY_SUP, p_result: "NOT_RECEIVED", p_note: "PRUEBA no aparece en la cartola" });
    // Lo ya registrado se sigue mostrando, con el bloqueo de un nuevo cobro.
    await page.goto(`${base}/pagos`);
    await rowHas(page, "PRBN01", "No se cobra de nuevo al cliente");
    await rowHas(page, "PRBR01", "Recibido");
    assert((await row(page, "PRBR01").getByRole("button", { name: "Habilitar nuevo cobro" }).count()) === 0, "un pago recibido no se habilita");
    await rowHas(page, "PRBS01", "No se cobra de nuevo al cliente");
    await logout(page);
  });

  await step("teléfono del empleado: no se cobra de nuevo un pago recibido ni uno en investigación", async () => {
    const a = await sendCashPayment(emp, 20, STAY_NOT_RECEIVED);
    assert(a.res.status === "CONFLICT" && a.res.note === "cobro_con_pago_en_investigacion", `no recibido: ${JSON.stringify(a.res)}`);
    const b = await sendCashPayment(emp, 21, STAY_RECEIVED);
    assert(b.res.status === "CONFLICT" && b.res.note === "cobro_con_pago_recibido", `recibido: ${JSON.stringify(b.res)}`);
    const { data } = await own.client.from("payment").select("id").in("stay_id", [STAY_NOT_RECEIVED, STAY_RECEIVED]);
    assert(data.length === 2, `se crearon cobros bloqueados: ${data.length}`);
  });

  await step("supervisora: resuelve la incidencia del débito, pero el cobro sigue bloqueado; la suya la resuelve otra persona", async () => {
    await login(page, SUPERVISOR);
    await page.goto(`${base}/incidencias`);
    const own_ = row(page, "PRBS01").filter({ hasText: "Pago electrónico no recibido" });
    await own_.waitFor();
    assert((await own_.getByRole("button", { name: "Resolver" }).count()) === 0, "no debía poder resolver la incidencia de su propio cobro");
    const { data: incs } = await sup.client.from("incident").select("id").eq("payment_id", PAY_SUP);
    assert((await rpcCode(sup, "resolve_incident", { p_incident_id: incs[0].id, p_resolution: "PRUEBA" })) === "42501", "el servidor debía rechazarlo");
    // La estadía también tiene incidencias de posible cobro doble (los cobros bloqueados).
    await confirmInRow(page, row(page, "PRBN01").filter({ hasText: "Pago electrónico no recibido" }), "Resolver", "PRUEBA revisado con el banco", "Marcar resuelta");
    await page.waitForURL(/hecho=resuelta/);
    const again = await sendCashPayment(emp, 22, STAY_NOT_RECEIVED);
    assert(again.res.status === "CONFLICT" && again.res.note === "cobro_con_pago_en_investigacion", `tras resolver: ${JSON.stringify(again.res)}`);
  });

  await step("supervisora: no habilita un pago recibido ni su propio cobro (panel y servidor)", async () => {
    await page.goto(`${base}/pagos`);
    await row(page, "PRBS01").first().waitFor();
    assert((await row(page, "PRBS01").getByRole("button", { name: "Habilitar nuevo cobro" }).count()) === 0, "no debía ofrecerlo en su cobro");
    assert((await rpcCode(sup, "authorize_payment_retry", { p_id: randomUUID(), p_payment_id: PAY_SUP, p_note: "PRUEBA" })) === "42501", "propio");
    assert((await rpcCode(sup, "authorize_payment_retry", { p_id: randomUUID(), p_payment_id: PAY_RECEIVED, p_note: "PRUEBA" })) === "23514", "recibido");
    assert((await rpcCode(emp, "authorize_payment_retry", { p_id: randomUUID(), p_payment_id: PAY_SUP, p_note: "PRUEBA" })) === "42501", "empleado");
  });

  await step("supervisora: habilita un nuevo intento con motivo; queda registrado y no se repite", async () => {
    await confirmInRow(page, "PRBN01", "Habilitar nuevo cobro", "PRUEBA cliente paga en efectivo", "Habilitar");
    await rowHas(page, "PRBN01", "Nuevo cobro habilitado por PRUEBA Supervisora");
    assert((await row(page, "PRBN01").getByRole("button", { name: "Habilitar nuevo cobro" }).count()) === 0, "no debía ofrecerlo dos veces");
    const { data } = await own.client.from("payment_retry_authorization").select("payment_id, note, authorized_by");
    const pay = await own.client.from("payment").select("id").eq("stay_id", STAY_NOT_RECEIVED);
    const mine = data.filter((r) => r.payment_id === pay.data[0].id);
    assert(mine.length === 1 && mine[0].note === "PRUEBA cliente paga en efectivo" && mine[0].authorized_by === sup.id, `habilitación: ${JSON.stringify(mine)}`);
    const { data: audit } = await own.client.from("audit_log").select("action").eq("table_name", "payment_retry_authorization");
    assert(audit.length >= 1, "la habilitación debía quedar auditada");
    assert((await rpcCode(own, "authorize_payment_retry", { p_id: randomUUID(), p_payment_id: pay.data[0].id, p_note: "PRUEBA otra" })) === "23514",
      "una segunda habilitación debía rechazarse");
    // Reintento del mismo envío (mismo id): devuelve lo guardado, no crea otra.
    const id = randomUUID();
    const first = await rpcOk(own, "authorize_payment_retry", { p_id: id, p_payment_id: PAY_SUP, p_note: "PRUEBA dueño" });
    const second = await rpcOk(own, "authorize_payment_retry", { p_id: id, p_payment_id: PAY_SUP, p_note: "PRUEBA dueño" });
    assert(first.duplicate === false && second.duplicate === true, `idempotencia: ${JSON.stringify([first, second])}`);
    await logout(page);
  });

  await step("teléfono del empleado: un solo nuevo intento, y reenviarlo no lo duplica", async () => {
    const ok = await sendCashPayment(emp, 23, STAY_NOT_RECEIVED);
    assert(ok.res.status === "ACCEPTED", `nuevo intento: ${JSON.stringify(ok.res)}`);
    const resent = await sendCashPayment(emp, 23, STAY_NOT_RECEIVED, ok.op);
    assert(resent.res.status === "DUPLICATE", `reenvío: ${JSON.stringify(resent.res)}`);
    const third = await sendCashPayment(emp, 24, STAY_NOT_RECEIVED);
    assert(third.res.status === "CONFLICT" && third.res.note === "reintento_ya_usado", `segundo intento: ${JSON.stringify(third.res)}`);
    const { data } = await own.client.from("payment").select("id").eq("stay_id", STAY_NOT_RECEIVED);
    assert(data.length === 2, `cobros de la estadía: ${data.length}`);
  });

  // ─── P15: cierre de caja ───
  await step("teléfono del empleado: su cierre de caja no se completa aunque diga ser supervisora", async () => {
    const op = {
      operationId: randomUUID(),
      seq: 2,
      type: "SHIFT_CLOSED",
      entityType: "SHIFT",
      entityUuid: SHIFT_EMP2,
      stayUuid: null,
      causationOperationId: null,
      deviceId: DEV_EMP2,
      actorUserRef: emp.id,
      shiftRef: SHIFT_EMP2,
      authorization: "AUTHORIZED",
      schemaVersion: 1,
      createdAt: Date.now(),
      payload: { shiftUuid: SHIFT_EMP2, closedAt: Date.now(), expectedCashClp: 3000, declaredCashClp: 2900, differenceClp: -100, note: "PRUEBA faltan 100", role: "SUPERVISOR" },
    };
    const [res] = await rpcOk(emp, "ingest_operations", { p_device_id: DEV_EMP2, p_operations: [op] });
    assert(res.status === "CONFLICT" && res.note === "cierre_de_caja_sin_permiso", `cierre: ${JSON.stringify(res)}`);
  });

  await step("dueño: ve la incidencia del cierre sin permiso y el arqueo que mandó el teléfono", async () => {
    await login(page, OWNER);
    await page.goto(`${base}/incidencias`);
    await page.locator("tr", { hasText: "Cierre de caja sin rol de supervisión" }).first().waitFor();
    const c = await shiftCells(page, "PRUEBA Caja del empleado");
    console.log(`  caja cerrada por el empleado, como la muestra el panel: ${JSON.stringify(c)}`);
    assert(c["Estado"] === "Cerrada" && c["Contado"] === "$2.900" && c["Diferencia (teléfono)"].includes("100"), `arqueo: ${JSON.stringify(c)}`);
  });

  await step("dueño: reporte de cierre detallado de esa caja (P21)", async () => {
    await row(page, "PRUEBA Caja del empleado").getByRole("link", { name: "Reporte de cierre" }).click();
    await page.waitForURL(/\/turnos\/[0-9a-f-]{36}$/);
    for (const title of ["A. Cabecera", "B. Vehículos", "C. Desglose", "D. Detalle por estadía", "E. Conciliación", "F. Atribución"]) {
      await page.getByRole("heading", { name: title }).first().waitFor();
    }
    const recon = page.locator("section", { hasText: "E. Conciliación" });
    const text = await recon.innerText();
    console.log(`  conciliación del reporte: ${text.replace(/\s+/g, " ").slice(0, 400)}`);
    assert(/Efectivo contado\s*\$2\.900/.test(text), `contado: ${text}`);
    await page.locator("section", { hasText: "A. Cabecera" }).getByText("PRUEBA Caja del empleado").waitFor();
    await logout(page);
  });

  // ─── P14/P16: permisos con sesiones reales ───
  await step("empleado: solo ve lo suyo y no puede ejecutar acciones del panel", async () => {
    const pays = await emp.client.from("payment").select("user_id");
    assert(pays.data.length > 0 && pays.data.every((p) => p.user_id === emp.id), `pagos ajenos visibles: ${JSON.stringify(pays.data)}`);
    const moves = await emp.client.from("cash_movement").select("submitted_by");
    assert(moves.data.every((m) => m.submitted_by === emp.id), "movimientos ajenos visibles");
    const sum = await emp.client.rpc("shift_cash_summary", { p_shift_ids: [SHIFT_SUP] });
    assert(!sum.error && sum.data.length === 0, `arqueo ajeno: ${JSON.stringify(sum)}`);
    const audit = await emp.client.from("audit_log").select("id");
    assert(!audit.data?.length, "auditoría visible");
    assert((await rpcCode(emp, "confirm_cash_movement_execution", { p_id: randomUUID(), p_movement_id: MOVE_SUP, p_note: "PRUEBA" })) === "42501", "confirmar");
    assert((await rpcCode(emp, "reconcile_payment", { p_id: randomUUID(), p_payment_id: PAY_SUP, p_result: "RECEIVED", p_note: "PRUEBA" })) === "42501", "conciliar");
    assert((await rpcCode(emp, "review_cash_movement", { p_id: randomUUID(), p_movement_id: MOVE_SUP, p_decision: "APPROVED", p_note: "PRUEBA" })) === "42501", "revisar");
  });

  await step("empleado: declararse dueño desde el cliente no le da permisos", async () => {
    await emp.client.auth.updateUser({ data: { role: "OWNER" } });
    await emp.client.auth.refreshSession();
    const upd = await emp.client.from("profile").update({ role: "OWNER" }).eq("id", emp.id).select();
    assert(upd.error || upd.data.length === 0, `pudo cambiar su rol: ${JSON.stringify(upd.data)}`);
    const prof = await own.client.from("profile").select("role").eq("id", emp.id).single();
    assert(prof.data.role === "EMPLOYEE", `rol: ${prof.data.role}`);
    assert((await rpcCode(emp, "authorize_payment_retry", { p_id: randomUUID(), p_payment_id: PAY_SUP, p_note: "PRUEBA" })) === "42501", "habilitar");
  });

  await step("supervisora: lee todo lo financiero (P14) pero no la auditoría ni los envíos", async () => {
    for (const t of ["payment", "shift", "cash_movement", "stay"]) {
      const [a, b] = await Promise.all([sup.client.from(t).select("id"), own.client.from(t).select("id")]);
      assert(a.data.length === b.data.length, `${t}: supervisora ${a.data.length}, dueño ${b.data.length}`);
    }
    const audit = await sup.client.from("audit_log").select("id");
    const ops = await sup.client.from("operation").select("id").neq("submitted_by", sup.id);
    assert(!audit.data?.length && !ops.data?.length, "la supervisora no debía ver auditoría ni envíos ajenos");
    const own_ = await own.client.from("audit_log").select("id").limit(1);
    assert(own_.data.length === 1, "el dueño debía ver la auditoría");
  });

  await step("sin sesión: la clave publicable sola no lee ni ejecuta nada", async () => {
    const anon = { client: createClient(url, key, { auth: { persistSession: false } }) };
    for (const t of ["payment", "shift", "cash_movement", "incident", "payment_retry_authorization"]) {
      const { data } = await anon.client.from(t).select("id");
      assert(!data?.length, `${t} visible sin sesión`);
    }
    const code = await rpcCode(anon, "confirm_cash_movement_execution", { p_id: randomUUID(), p_movement_id: MOVE_SUP, p_note: "PRUEBA" });
    assert(code !== "PERMITIDO", "ejecutó sin sesión");
  });

  console.log(`== ${passed} pasos del dinero en verde, ${failed.length} con falla`);
  for (const f of failed) console.log(`   FALLA: ${f}`);
  if (failed.length) process.exitCode = 1;
} finally {
  await browser.close();
}
