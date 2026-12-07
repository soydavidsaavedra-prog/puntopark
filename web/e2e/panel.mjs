// Prueba de punta a punta del panel contra un Supabase LOCAL con la semilla e2e/seed.sql.
// Recorre el panel en un navegador real: acceso, roles, consultas y las dos acciones.
//
//   PANEL_URL=http://127.0.0.1:3000 E2E_PASSWORD=... node e2e/panel.mjs
//
// Contra un despliegue de Vercel con Deployment Protection, E2E_VERCEL_BYPASS lleva el
// secreto de «Protection Bypass for Automation» (nunca se escribe en el repositorio).
//
// Con E2E_CSP=enforce (y el panel arrancado con PANEL_CSP=enforce) además exige que
// el panel envíe la Content-Security-Policy y que el navegador no bloquee nada.
//
// Usa la biblioteca `playwright` instalada fuera del proyecto (en CI con npm --no-save).
import { mkdir } from "node:fs/promises";
import { chromium } from "playwright";

const base = process.env.PANEL_URL ?? "http://127.0.0.1:3000";
const password = process.env.E2E_PASSWORD;
if (!password) throw new Error("Falta E2E_PASSWORD");
const OWNER = "dueno.panel@example.com";
const SUPERVISOR = "supervisora.panel@example.com";
const expectCsp = process.env.E2E_CSP === "enforce";
const EMPLOYEE = "empleado.panel@example.com";

let passed = 0;
// Para diagnosticar una falla: la página activa y lo que bloqueó la CSP.
const current = { page: null, cspViolations: [], errors: [] };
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
        await current.page.screenshot({ path: `${process.env.E2E_SCREENSHOTS}/falla.png`, fullPage: true }).catch(() => {});
      }
    }
    if (current.errors.length) console.error(`  errores del navegador:\n  ${current.errors.slice(-5).join("\n  ")}`);
    if (current.cspViolations.length) console.error(`  bloqueos de la CSP:\n  ${current.cspViolations.join("\n  ")}`);
    throw e;
  }
}
function assert(cond, msg) {
  if (!cond) throw new Error(msg);
}
const path = (page) => new URL(page.url()).pathname;

async function login(page, email, pass = password, next = "") {
  await page.goto(`${base}/login${next ? `?siguiente=${encodeURIComponent(next)}` : ""}`);
  await page.fill('input[name="email"]', email);
  await page.fill('input[name="password"]', pass);
  await page.click('button[type="submit"]');
  // Entró (salió de /login) o el formulario muestra un error.
  await page.waitForFunction(() => !location.pathname.startsWith("/login") || document.querySelector("[role=alert]"));
  await page.waitForLoadState();
}
async function logout(page) {
  await page.click('button:has-text("Cerrar sesión")');
  await page.waitForURL(/\/login\?motivo=salida/);
}

const browser = await chromium.launch();
try {
  const bypass = process.env.E2E_VERCEL_BYPASS;
  const ctx = await browser.newContext({
    locale: "es-CL",
    ...(bypass ? { extraHTTPHeaders: { "x-vercel-protection-bypass": bypass, "x-vercel-set-bypass-cookie": "true" } } : {}),
  });
  const page = await ctx.newPage();
  // Todo bloqueo de la CSP queda en la consola; se revisa al final.
  const cspViolations = current.cspViolations;
  current.page = page;
  await ctx.addInitScript(() =>
    document.addEventListener("securitypolicyviolation", (e) =>
      console.error(`CSP bloqueó ${e.violatedDirective}: ${e.blockedURI || "en línea"} en ${location.pathname}`),
    ),
  );
  page.on("console", (m) => {
    if (/^CSP bloqueó|Content Security Policy/.test(m.text())) cspViolations.push(m.text());
    else if (m.type() === "error") current.errors.push(m.text());
  });

  await step("sin sesión, el panel manda a /login", async () => {
    await page.goto(`${base}/estadias`);
    assert(path(page) === "/login", `quedó en ${page.url()}`);
  });

  await step("sin versión estable publicada, el inicio de sesión lo dice y no ofrece descarga", async () => {
    // La CI no configura APK_RELEASES_REPO: no debe aparecer un botón a un archivo inexistente.
    await page.getByText("Todavía no hay una versión estable publicada de la app.").waitFor();
    assert((await page.getByTestId("apk-descarga").count()) === 0, "no debía haber botón de descarga");
  });

  await step("contraseña equivocada muestra un error claro", async () => {
    await login(page, OWNER, "incorrecta-PRUEBA");
    await page.getByText("Correo o contraseña incorrectos.").waitFor();
    assert(path(page) === "/login", "no debía entrar");
  });

  await step("un empleado entra a Auth pero el panel le niega el acceso", async () => {
    await login(page, EMPLOYEE);
    await page.waitForURL(/\/acceso-denegado\?motivo=rol_sin_panel/);
    await page.getByText("Los empleados trabajan desde la app del teléfono.", { exact: false }).waitFor();
    await page.click('button:has-text("Cerrar sesión")');
    await page.waitForURL(/\/login/);
  });

  await step("supervisora: resumen con las cifras del día (P14) y sin envíos de teléfonos", async () => {
    await login(page, SUPERVISOR);
    assert(path(page) === "/", `quedó en ${page.url()}`);
    const kpi = page.locator("a", { hasText: "Vehículos dentro" });
    await kpi.waitFor();
    assert((await kpi.innerText()).includes("1"), `esperaba 1 vehículo dentro: ${await kpi.innerText()}`);
    const cobros = page.locator("section", { hasText: "Cobros vigentes: Hoy" });
    await cobros.waitFor();
    assert((await cobros.innerText()).includes("$900"), `esperaba $900: ${await cobros.innerText()}`);
    await page.getByText("Solo el dueño:", { exact: false }).first().waitFor();
    assert((await page.getByText("PRUEBA Teléfono E2E").count()) === 0, "la supervisora no debe ver los teléfonos");
    assert((await page.locator('nav[aria-label="Módulos"] a', { hasText: "Auditoría" }).count()) === 0, "Auditoría no debe aparecer en su menú");
  });

  await step("supervisora: escribir la dirección de Auditoría no sirve", async () => {
    await page.goto(`${base}/auditoria`);
    await page.waitForURL(/\/acceso-denegado\?motivo=modulo/);
  });

  await step("supervisora: estadías completas (P14), búsqueda y modalidad", async () => {
    await page.goto(`${base}/estadias?patente=prbe2e&modalidad=TRUCK`);
    await page.getByRole("cell", { name: /PRBE2E/ }).waitFor();
    assert((await page.getByText("Vista limitada por tu rol").count()) === 0, "la vista ya no es limitada");
    await page.getByRole("cell", { name: /PRBE2E/ }).waitFor();
    await page.getByText("Camión · $1.500 cada 30 min", { exact: false }).waitFor();
    await page.goto(`${base}/estadias?patente=PRBE2E&modalidad=GENERAL`);
    await page.getByText("No hay estadías con estos filtros.").waitFor();
  });

  await step("supervisora: sin regla no puede decidir la solicitud", async () => {
    await page.goto(`${base}/autorizaciones`);
    await page.getByText("PRUEBA entró por error").waitFor();
    await page.getByText("Este tipo lo decide solo el dueño.").waitFor();
    assert((await page.getByRole("button", { name: "Autorizar" }).count()) === 0, "no debía ofrecer Autorizar");
  });

  await step("supervisora: resuelve la incidencia con confirmación", async () => {
    await page.goto(`${base}/incidencias`);
    await page.getByText("PRUEBA incidencia para el panel").waitFor();
    await page.getByRole("button", { name: "Resolver" }).click();
    const dialog = page.locator("dialog[open]");
    await dialog.locator("textarea").fill("x");
    await dialog.getByRole("button", { name: "Marcar resuelta" }).click();
    await dialog.getByText("al menos 3 caracteres", { exact: false }).waitFor();
    await dialog.locator("textarea").fill("PRUEBA revisado en el panel");
    await dialog.getByRole("button", { name: "Marcar resuelta" }).click();
    await page.getByText("Incidencia resuelta.").waitFor();
    await page.goto(`${base}/incidencias?estado=RESOLVED`);
    await page.getByText("PRUEBA revisado en el panel").waitFor();
    await logout(page);
  });

  await step("dueño: vuelve a la página pedida tras iniciar sesión", async () => {
    await login(page, OWNER, password, "/auditoria?vista=envios");
    assert(path(page) === "/auditoria", `quedó en ${page.url()}`);
    await page.getByRole("cell", { name: /^Entrada/ }).first().waitFor();
  });

  await step("dueño: resumen con cobros de hoy calculados por el servidor", async () => {
    await page.goto(`${base}/`);
    await page.getByText("Cobros vigentes: Hoy", { exact: false }).waitFor();
    const card = page.locator("section", { hasText: "Cobros vigentes: Hoy" });
    assert((await card.innerText()).includes("$900"), `esperaba $900: ${await card.innerText()}`);
    await page.getByText("PRUEBA Teléfono E2E").waitFor();
  });

  await step("dueño: pagos y auditoría de cambios", async () => {
    await page.goto(`${base}/pagos`);
    await page.getByRole("cell", { name: /PRBF2E/ }).waitFor();
    await page.goto(`${base}/auditoria`);
    await page.getByRole("cell", { name: "Estadías", exact: true }).first().waitFor();
  });

  await step("dueño: rechaza la solicitud con confirmación", async () => {
    await page.goto(`${base}/autorizaciones`);
    await page.getByRole("button", { name: "Rechazar" }).click();
    const dialog = page.locator("dialog[open]");
    await dialog.locator("textarea").fill("PRUEBA no corresponde");
    await dialog.getByRole("button", { name: "Rechazar" }).click();
    await page.getByText("Solicitud rechazada.").waitFor();
    await page.goto(`${base}/autorizaciones?estado=REJECTED`);
    await page.getByText("PRUEBA no corresponde").waitFor();
  });

  await step("dueño: filtros por fecha en el servidor (hoy, ayer, rango) que se conservan al paginar", async () => {
    await page.goto(`${base}/estadias?patente=PRBE2E&periodo=hoy`);
    await page.getByRole("cell", { name: /PRBE2E/ }).waitFor();
    await page.getByText("Periodo:", { exact: false }).first().waitFor();
    await page.goto(`${base}/estadias?patente=PRBE2E&periodo=ayer`);
    await page.getByText("No hay estadías con estos filtros en el periodo Ayer", { exact: false }).waitFor();
    await page.goto(`${base}/estadias?patente=PRBE2E&desde=2020-01-01&hasta=2020-01-02`);
    await page.getByText("01/01/2020 al 02/01/2020", { exact: false }).first().waitFor();
    assert((await page.getByRole("cell", { name: /PRBE2E/ }).count()) === 0, "una estadía de hoy no cae en 2020");
    const hoy = page.locator('a[href*="periodo=hoy"]').first();
    assert((await hoy.getAttribute("href")).includes("patente=PRBE2E"), "el atajo debía conservar la patente");
    await page.goto(`${base}/autorizaciones?estado=cualquiera&periodo=hoy`);
    await page.getByText("PRUEBA no corresponde").waitFor();
    await page.goto(`${base}/estadias?desde=2026-02-31`);
    await page.getByText("Alguna fecha no es válida", { exact: false }).waitFor();
  });

  await step("dueño: cambia quién decide «Anular estadía» y queda a su nombre (P21)", async () => {
    await page.goto(`${base}/configuracion`);
    const r = page.locator("tr", { hasText: "Anular estadía" });
    await r.getByText("Solo el dueño", { exact: true }).waitFor();
    await r.getByRole("button", { name: "Permitir a la supervisora" }).click();
    await page.locator("dialog[open]").getByRole("button", { name: "Guardar" }).click();
    await r.getByText("Dueño o supervisora").waitFor({ timeout: 15000 });
    await r.getByText("PRUEBA", { exact: false }).first().waitFor();
    await r.getByRole("button", { name: "Solo el dueño" }).click();
    await page.locator("dialog[open]").getByRole("button", { name: "Guardar" }).click();
    await r.getByRole("button", { name: "Permitir a la supervisora" }).waitFor({ timeout: 15000 });
    // La salida con saldo no se delega: sin botón para la supervisora.
    const saldo = page.locator("tr", { hasText: "Salida con saldo" });
    await saldo.getByText("Fijo por ahora: solo el dueño").waitFor();
    assert((await saldo.getByRole("button").count()) === 0, "la salida con saldo no debía tener botón para delegarla");
  });

  await step("teléfono (390 px): ninguna página se sale de la pantalla", async () => {
    // Las tablas se desplazan dentro de su caja; la página no debe tener scroll horizontal.
    const shots = process.env.E2E_SCREENSHOTS;
    if (shots) await mkdir(shots, { recursive: true });
    await page.setViewportSize({ width: 390, height: 844 });
    for (const p of ["/", "/estadias", "/pagos", "/turnos", "/tarifas", "/autorizaciones", "/incidencias", "/auditoria", "/configuracion"]) {
      await page.goto(`${base}${p}`);
      await page.locator("h1").first().waitFor();
      const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
      assert(overflow <= 1, `${p} se sale ${overflow}px de la pantalla`);
      if (shots) await page.screenshot({ path: `${shots}/movil${p === "/" ? "-resumen" : p.replace("/", "-")}.png`, fullPage: true });
    }
    await page.setViewportSize({ width: 1280, height: 800 });
    if (shots) await page.goto(`${base}/`).then(() => page.screenshot({ path: `${shots}/escritorio-resumen.png`, fullPage: true }));
  });

  await step("una dirección que no existe muestra la página 404 en español", async () => {
    const res = await page.goto(`${base}/no-existe-PRUEBA`);
    assert(res?.status() === 404, `respondió ${res?.status()}`);
    await page.getByRole("heading", { name: "Página no encontrada" }).waitFor();
    await page.getByRole("link", { name: "Ir al resumen" }).click();
    await page.waitForURL(`${base}/`);
  });

  if (expectCsp) {
    await step("CSP: el panel la envía con nonce y el navegador no bloqueó nada", async () => {
      const res = await page.goto(`${base}/`);
      const policy = res?.headers()["content-security-policy"] ?? "";
      assert(/'nonce-[^']+'/.test(policy), `sin política con nonce: «${policy}»`);
      assert((await page.locator("script[nonce]").count()) > 0, "los scripts de Next no llevan nonce");
      assert(cspViolations.length === 0, `bloqueos de la CSP:\n${cspViolations.join("\n")}`);
    });
  }

  await step("sesión borrada: la siguiente página vuelve a /login", async () => {
    await ctx.clearCookies();
    await page.goto(`${base}/turnos`);
    assert(path(page) === "/login", `quedó en ${page.url()}`);
  });

  console.log(`== ${passed} pasos del panel en verde`);
} finally {
  await browser.close();
}
