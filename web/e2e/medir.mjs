// Mide el panel: inicio de sesión, carga de cada vista y una acción (cambiar una regla), con
// una red lenta en el navegador. Corre contra un panel cuya conexión con Supabase pasa por
// e2e/latencia.mjs. Deja la tabla en GITHUB_STEP_SUMMARY y el detalle en MEDICION_JSON.
//
//   PANEL_URL=http://127.0.0.1:3001 E2E_PASSWORD=... node e2e/medir.mjs
import { appendFile, writeFile } from "node:fs/promises";
import { chromium } from "playwright";

const base = process.env.PANEL_URL ?? "http://127.0.0.1:3001";
const password = process.env.E2E_PASSWORD;
if (!password) throw new Error("Falta E2E_PASSWORD");
const OWNER = "dueno.panel@example.com";
const RUNS = Number(process.env.MEDIR_VECES ?? 5);
const ROUTES = ["/", "/estadias", "/pagos", "/turnos", "/incidencias", "/autorizaciones", "/configuracion", "/tarifas",
  "/auditoria", "/desempeno", "/bonos"];

const median = (xs) => {
  const s = [...xs].sort((a, b) => a - b);
  return s.length % 2 ? s[(s.length - 1) / 2] : (s[s.length / 2 - 1] + s[s.length / 2]) / 2;
};

const browser = await chromium.launch();
const context = await browser.newContext();
const page = await context.newPage();
const cdp = await context.newCDPSession(page);
// Red móvil lenta: 150 ms de ida y vuelta, 1,6 Mbps de bajada, 750 kbps de subida.
await cdp.send("Network.emulateNetworkConditions", {
  offline: false, latency: 150, downloadThroughput: (1.6 * 1024 * 1024) / 8, uploadThroughput: (750 * 1024) / 8,
});

const results = { login: [], routes: {}, action: [] };

for (let i = 0; i < RUNS; i++) {
  await context.clearCookies();
  await page.goto(`${base}/login`);
  await page.fill('input[name="email"]', OWNER);
  await page.fill('input[name="password"]', password);
  const t0 = Date.now();
  await page.click('button[type="submit"]');
  await page.waitForURL((u) => !u.pathname.startsWith("/login"));
  await page.waitForLoadState("load");
  results.login.push(Date.now() - t0);
}

for (const route of ROUTES) {
  results.routes[route] = { ttfb: [], load: [] };
  for (let i = 0; i < RUNS; i++) {
    await page.goto(`${base}${route}`, { waitUntil: "load" });
    const nav = await page.evaluate(() => {
      const n = performance.getEntriesByType("navigation")[0];
      return { ttfb: n.responseStart - n.requestStart, load: n.loadEventEnd - n.startTime };
    });
    results.routes[route].ttfb.push(nav.ttfb);
    results.routes[route].load.push(nav.load);
  }
}

// Acción: cambiar quién decide «Anular estadía» y volver a dejarla como estaba (sin UI optimista:
// cuenta hasta que la página muestra lo que confirmó el servidor).
for (let i = 0; i < RUNS; i++) {
  await page.goto(`${base}/configuracion`, { waitUntil: "load" });
  const row = page.locator("tr", { hasText: "Anular estadía" });
  for (const [trigger, expected] of [["Permitir a la supervisora", "Dueño o supervisora"], ["Solo el dueño", "Permitir a la supervisora"]]) {
    await row.getByRole("button", { name: trigger }).click();
    const t0 = Date.now();
    await page.locator("dialog[open]").getByRole("button", { name: "Guardar" }).click();
    if (expected === "Dueño o supervisora") await row.getByText(expected).waitFor({ timeout: 30000 });
    else await row.getByRole("button", { name: expected }).waitFor({ timeout: 30000 });
    results.action.push(Date.now() - t0);
  }
}
await browser.close();

const fmt = (ms) => `${Math.round(ms)} ms`;
const lines = [
  `### Desempeño del panel (mediana de ${RUNS}; red lenta en el navegador y latencia hacia Supabase)`,
  "",
  "| Medición | Respuesta del servidor | Carga completa |",
  "|---|---:|---:|",
  `| Inicio de sesión (hasta la primera vista) | | ${fmt(median(results.login))} |`,
  ...ROUTES.map((r) => `| ${r} | ${fmt(median(results.routes[r].ttfb))} | ${fmt(median(results.routes[r].load))} |`),
  `| Acción: guardar una regla (hasta ver lo confirmado) | | ${fmt(median(results.action))} |`,
  "",
];
console.log(lines.join("\n"));
if (process.env.GITHUB_STEP_SUMMARY) await appendFile(process.env.GITHUB_STEP_SUMMARY, lines.join("\n") + "\n");
if (process.env.MEDICION_JSON) await writeFile(process.env.MEDICION_JSON, JSON.stringify(results, null, 2));
