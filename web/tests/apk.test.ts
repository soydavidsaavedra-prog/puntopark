import { readdirSync, readFileSync, statSync } from "node:fs";
import { join } from "node:path";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { ApkDownload } from "@/app/login/ApkDownload";
import { fetchLatestApk, latestAssetUrl, parseApkMetadata, parseReleasesRepo, type ApkState } from "@/lib/apk";
import { MARCA_NOMBRE_CORTO } from "@/lib/marca";

const REPO = "usuario/apk-estacionamiento";
const STABLE_URL = "https://github.com/usuario/apk-estacionamiento/releases/latest/download/app.apk";

// Ejemplo de lo que escribe el workflow de publicación (datos de prueba, no una release real).
const meta = {
  file: "app.apk",
  package: "com.estacionamiento.app",
  versionName: "1.0.0",
  versionCode: 7,
  publishedAt: "2026-11-02T15:04:05Z",
  sizeBytes: 23_456_789,
  sha256: "a".repeat(64),
  commit: "0123456789abcdef0123456789abcdef01234567",
};

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const render = (state: ApkState) => renderToStaticMarkup(createElement(ApkDownload, { state }));

describe("repositorio de releases", () => {
  it("acepta solo dueño/nombre", () => {
    expect(parseReleasesRepo(` ${REPO} `)).toBe(REPO);
    for (const bad of [undefined, "", "apk-estacionamiento", "a/b/c", "https://github.com/a/b", "a/..", "a/b?x=1", "../b"]) {
      expect(parseReleasesRepo(bad)).toBeNull();
    }
  });

  it("la URL estable es la de la última release con nombre fijo", () => {
    expect(latestAssetUrl(REPO, "app.apk")).toBe(STABLE_URL);
  });
});

describe("app.json", () => {
  it("toma los datos de una release válida", () => {
    expect(parseApkMetadata(meta, REPO)).toEqual({
      versionName: "1.0.0", versionCode: 7, publishedAt: meta.publishedAt, sizeBytes: 23_456_789, sha256: meta.sha256, downloadUrl: STABLE_URL,
    });
  });

  it("rechaza datos dudosos en vez de mostrarlos", () => {
    for (const patch of [
      { file: "app-debug.apk" }, { package: "otra.app" }, { versionName: "0.5.0-prueba" }, { versionCode: 0 },
      { versionCode: "7" }, { publishedAt: "ayer" }, { sizeBytes: -1 }, { sha256: "xyz" }, { sha256: "A".repeat(64) },
    ]) {
      expect(parseApkMetadata({ ...meta, ...patch }, REPO), JSON.stringify(patch)).toBeNull();
    }
    expect(parseApkMetadata(null, REPO)).toBeNull();
    expect(parseApkMetadata("texto", REPO)).toBeNull();
  });
});

describe("consulta de la última versión", () => {
  it("sin repositorio configurado no consulta nada", async () => {
    const f = vi.fn();
    expect(await fetchLatestApk(undefined, f)).toEqual({ kind: "none" });
    expect(await fetchLatestApk("no es un repo", f)).toEqual({ kind: "none" });
    expect(f).not.toHaveBeenCalled();
  });

  it("lee app.json de la última release, sin token y con caché corta", async () => {
    const f = vi.fn(async () => json(meta));
    const state = await fetchLatestApk(REPO, f);
    expect(state).toMatchObject({ kind: "available", release: { versionName: "1.0.0", downloadUrl: STABLE_URL } });
    const [url, init] = f.mock.calls[0] as unknown as [string, RequestInit & { next: { revalidate: number } }];
    expect(url).toBe("https://github.com/usuario/apk-estacionamiento/releases/latest/download/app.json");
    expect(init.headers).toBeUndefined();
    expect(init.next.revalidate).toBeLessThanOrEqual(300);
  });

  it("sin releases (404) dice que no hay versión", async () => {
    expect(await fetchLatestApk(REPO, async () => new Response("Not Found", { status: 404 }))).toEqual({ kind: "none" });
  });

  it("errores, JSON inválido o tiempo agotado no inventan datos", async () => {
    expect(await fetchLatestApk(REPO, async () => new Response("", { status: 503 }))).toEqual({ kind: "error" });
    expect(await fetchLatestApk(REPO, async () => new Response("<html>", { status: 200 }))).toEqual({ kind: "error" });
    expect(await fetchLatestApk(REPO, async () => json({ ...meta, sha256: "" }))).toEqual({ kind: "error" });
    expect(await fetchLatestApk(REPO, async () => { throw new DOMException("timeout", "TimeoutError"); })).toEqual({ kind: "error" });
  });

  it("una release nueva cambia versión y fecha sin tocar el enlace", async () => {
    let current = meta;
    const f = async () => json(current);
    const before = await fetchLatestApk(REPO, f);
    current = { ...meta, versionName: "1.1.0", versionCode: 8, publishedAt: "2026-12-01T12:00:00Z" };
    const after = await fetchLatestApk(REPO, f);
    if (before.kind !== "available" || after.kind !== "available") throw new Error("debía haber versión");
    expect(after.release.versionName).toBe("1.1.0");
    expect(after.release.publishedAt).toBe("2026-12-01T12:00:00Z");
    expect(after.release.downloadUrl).toBe(before.release.downloadUrl);
    expect(render(after)).toContain("Versión 1.1.0");
    expect(render(after)).toContain("01-12-2026");
  });
});

describe("sección de descarga en el inicio de sesión", () => {
  it("con versión: botón al enlace estable, versión, fecha, tamaño y SHA-256", () => {
    const html = render({ kind: "available", release: parseApkMetadata(meta, REPO)! });
    expect(html).toContain(MARCA_NOMBRE_CORTO);
    expect(html).toContain("Descargar APK para Android");
    expect(html).toContain(`href="${STABLE_URL}"`);
    expect(html).toContain("Versión 1.0.0");
    expect(html).toContain("02-11-2026");
    expect(html).toContain("22,4 MB");
    expect(html).toContain(meta.sha256);
    expect(html).toContain("La instalación es manual");
  });

  it("sin versión publicada: aviso y ningún botón ni enlace", () => {
    const html = render({ kind: "none" });
    expect(html).toContain("Todavía no hay una versión estable publicada");
    expect(html).not.toContain("<a ");
    expect(html).not.toContain("Descargar APK");
  });

  it("si falla la consulta: aviso y ningún dato ni botón", () => {
    const html = render({ kind: "error" });
    expect(html).toContain("No se pudo consultar la versión publicada");
    expect(html).not.toContain("<a ");
    expect(html).not.toMatch(/Versión \d/);
  });
});

describe("sin secretos en el código de la descarga", () => {
  it("no usa tokens de GitHub ni claves de servicio", () => {
    const files = ["lib/apk.ts", "app/login/ApkDownload.tsx", "app/login/page.tsx"];
    for (const f of files) {
      const src = readFileSync(join(__dirname, "..", f), "utf8");
      expect(src, f).not.toMatch(/GITHUB_TOKEN|GH_TOKEN|APK_RELEASES_TOKEN|ghp_|github_pat_|Authorization|service_role|sb_secret_|NEXT_PUBLIC_/);
    }
  });

  it("el bundle del navegador, si existe, no lleva tokens ni el nombre del secreto", () => {
    const dir = join(__dirname, "..", ".next", "static");
    let exists = false;
    try { exists = statSync(dir).isDirectory(); } catch { /* sin build: lo cubre la CI */ }
    if (!exists) return;
    const walk = (d: string): string[] => readdirSync(d).flatMap((n) => (statSync(join(d, n)).isDirectory() ? walk(join(d, n)) : [join(d, n)]));
    for (const f of walk(dir).filter((x) => x.endsWith(".js"))) {
      expect(readFileSync(f, "utf8"), f).not.toMatch(/APK_RELEASES_TOKEN|ghp_[A-Za-z0-9]{20}|github_pat_[A-Za-z0-9_]{20}/);
    }
  });
});
