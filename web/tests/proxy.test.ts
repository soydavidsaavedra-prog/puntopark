import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextRequest } from "next/server";

let user: object | null = null;
let authError: object | null = null;
const created: unknown[][] = [];
vi.mock("@supabase/ssr", () => ({
  createServerClient: (...args: unknown[]) => {
    created.push(args);
    return { auth: { getUser: async () => ({ data: { user }, error: authError }) } };
  },
}));

const { updateSession } = await import("@/lib/supabase/proxy");
const { proxy } = await import("@/proxy");

describe("proxy de sesión", () => {
  beforeEach(() => {
    vi.stubEnv("SUPABASE_URL", "https://prueba.supabase.co");
    vi.stubEnv("SUPABASE_PUBLISHABLE_KEY", "sb_publishable_prueba");
  });
  afterEach(() => {
    vi.unstubAllEnvs();
    user = null;
    authError = null;
  });

  it("sin sesión, una página protegida va a /login con el destino", async () => {
    const res = await updateSession(new NextRequest("http://localhost/estadias?estado=ACTIVE"));
    expect(res.status).toBe(307);
    const to = new URL(res.headers.get("location")!);
    expect(to.pathname).toBe("/login");
    expect(to.searchParams.get("siguiente")).toBe("/estadias?estado=ACTIVE");
  });

  it("con cookie de sesión vencida avisa el motivo", async () => {
    const req = new NextRequest("http://localhost/", { headers: { cookie: "sb-prueba-auth-token=viejo" } });
    const to = new URL((await updateSession(req)).headers.get("location")!);
    expect(to.searchParams.get("motivo")).toBe("sesion");
  });

  it("/login es pública", async () => {
    const res = await updateSession(new NextRequest("http://localhost/login"));
    expect(res.headers.get("location")).toBeNull();
  });

  it("con sesión pasa (el rol se revisa en el layout)", async () => {
    user = { id: "u" };
    const res = await updateSession(new NextRequest("http://localhost/pagos"));
    expect(res.headers.get("location")).toBeNull();
  });

  it("con una clave secreta configurada no deja pasar", async () => {
    vi.stubEnv("SUPABASE_PUBLISHABLE_KEY", "sb_secret_noo");
    const res = await updateSession(new NextRequest("http://localhost/pagos"));
    expect(new URL(res.headers.get("location")!).pathname).toBe("/login");
  });

  it("las cookies de sesión no son legibles desde JavaScript", async () => {
    await updateSession(new NextRequest("http://localhost/"));
    const opts = created.at(-1)?.[2] as { cookieOptions?: { httpOnly?: boolean; sameSite?: string } };
    expect(opts.cookieOptions).toMatchObject({ httpOnly: true, sameSite: "lax" });
  });

  it("con Auth caído y sesión guardada no expulsa a /login", async () => {
    authError = { name: "AuthRetryableFetchError", message: "fetch failed", status: 0 };
    const req = new NextRequest("http://localhost/pagos", { headers: { cookie: "sb-prueba-auth-token=x" } });
    expect((await updateSession(req)).headers.get("location")).toBeNull();
  });

  it("con Auth caído y sin sesión sigue pidiendo login", async () => {
    authError = { name: "AuthRetryableFetchError", message: "fetch failed", status: 0 };
    const res = await updateSession(new NextRequest("http://localhost/pagos"));
    expect(new URL(res.headers.get("location")!).pathname).toBe("/login");
  });
});

describe("Content-Security-Policy (PANEL_CSP)", () => {
  beforeEach(() => {
    vi.stubEnv("SUPABASE_URL", "https://prueba.supabase.co");
    vi.stubEnv("SUPABASE_PUBLISHABLE_KEY", "sb_publishable_prueba");
    user = { id: "u" };
  });
  afterEach(() => {
    vi.unstubAllEnvs();
    user = null;
  });

  const nonceOf = (policy: string | null) => /'nonce-([^']+)'/.exec(policy ?? "")?.[1];

  it("sin PANEL_CSP no se envía ninguna política (como hasta ahora)", async () => {
    const res = await proxy(new NextRequest("http://localhost/pagos"));
    expect(res.headers.get("content-security-policy")).toBeNull();
    expect(res.headers.get("content-security-policy-report-only")).toBeNull();
    expect(res.headers.get("x-middleware-request-content-security-policy")).toBeNull();
  });

  it("enforce: la misma política con nonce va al navegador y a Next", async () => {
    vi.stubEnv("PANEL_CSP", "enforce");
    const res = await proxy(new NextRequest("http://localhost/pagos"));
    const sent = res.headers.get("content-security-policy");
    expect(sent).toContain("frame-ancestors 'none'");
    expect(sent).toContain("connect-src 'self'");
    expect(sent).not.toContain("unsafe-inline");
    expect(sent).not.toContain("upgrade-insecure-requests");
    expect(nonceOf(sent)).toBeTruthy();
    // Next lee el nonce de la cabecera de la petición para ponerlo en sus scripts.
    expect(res.headers.get("x-middleware-request-content-security-policy")).toBe(sent);
  });

  it("enforce: cada petición lleva un nonce distinto", async () => {
    vi.stubEnv("PANEL_CSP", "enforce");
    const a = nonceOf((await proxy(new NextRequest("http://localhost/"))).headers.get("content-security-policy"));
    const b = nonceOf((await proxy(new NextRequest("http://localhost/"))).headers.get("content-security-policy"));
    expect(a).not.toBe(b);
  });

  it("report-only: solo avisa, con la cabecera de informe", async () => {
    vi.stubEnv("PANEL_CSP", "report-only");
    const res = await proxy(new NextRequest("https://panel.example.cl/pagos"));
    expect(res.headers.get("content-security-policy")).toBeNull();
    expect(res.headers.get("content-security-policy-report-only")).toContain("upgrade-insecure-requests");
  });

  it("la política también acompaña la redirección a /login", async () => {
    vi.stubEnv("PANEL_CSP", "enforce");
    user = null;
    const res = await proxy(new NextRequest("http://localhost/pagos"));
    expect(res.status).toBe(307);
    expect(res.headers.get("content-security-policy")).toContain("default-src 'self'");
  });

  it("un valor desconocido se trata como apagado", async () => {
    vi.stubEnv("PANEL_CSP", "si");
    const res = await proxy(new NextRequest("http://localhost/pagos"));
    expect(res.headers.get("content-security-policy")).toBeNull();
  });

  it("Next recibe las cookies de la petición junto con la política", async () => {
    vi.stubEnv("PANEL_CSP", "enforce");
    const res = await updateSession(new NextRequest("http://localhost/pagos", { headers: { cookie: "a=1" } }), {
      "content-security-policy": "default-src 'self'",
    });
    expect(res.headers.get("x-middleware-request-content-security-policy")).toBe("default-src 'self'");
    expect(res.headers.get("x-middleware-request-cookie")).toBe("a=1");
  });
});
