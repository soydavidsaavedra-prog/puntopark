/**
 * Descarga de la app Android desde el inicio de sesión.
 *
 * Las versiones estables se publican como GitHub Releases en un repositorio PÚBLICO que
 * solo guarda releases (el código sigue privado). Cada release lleva dos archivos con
 * nombre fijo, `app.apk` y `app.json`, así que el enlace «última versión» de
 * GitHub siempre apunta a la estable vigente sin editar nada:
 *   https://github.com/<repo>/releases/latest/download/app.apk
 * GitHub excluye de «latest» los borradores y las versiones de prueba (prerelease).
 *
 * Los datos que se muestran (versión, fecha, tamaño y SHA-256) salen de `app.json`,
 * que escribe el workflow de publicación con lo que midió de la APK firmada. Se lee desde
 * el servidor del panel, sin token y sin la API de GitHub (que limita a 60 consultas por
 * hora e IP). Si no hay repositorio configurado, no hay release o la lectura falla, no se
 * muestra botón ni datos: nada inventado y nada que descargue un archivo inexistente.
 */
export const APK_FILE = "app.apk";
export const APK_METADATA_FILE = "app.json";
export const APK_PACKAGE = "com.estacionamiento.app";
/** Segundos que el panel reutiliza los datos leídos antes de volver a consultarlos. */
export const APK_METADATA_REVALIDATE = 120;
const TIMEOUT_MS = 3000;

export interface ApkRelease {
  versionName: string;
  versionCode: number;
  publishedAt: string;
  sizeBytes: number;
  sha256: string;
  downloadUrl: string;
}

export type ApkState =
  | { kind: "available"; release: ApkRelease }
  | { kind: "none" }
  | { kind: "error" };

/** `dueño/repositorio` de GitHub; cualquier otra cosa se ignora (no se arma una URL con ella). */
export function parseReleasesRepo(value: string | undefined): string | null {
  const v = value?.trim();
  return v && /^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})\/[A-Za-z0-9._-]{1,100}$/.test(v) && !v.endsWith("/.") && !v.includes("..") ? v : null;
}

export function latestAssetUrl(repo: string, file: string): string {
  return `https://github.com/${repo}/releases/latest/download/${file}`;
}

/** Valida `app.json`. Devuelve null si falta o sobra algo dudoso: mejor nada que datos falsos. */
export function parseApkMetadata(raw: unknown, repo: string): ApkRelease | null {
  if (!raw || typeof raw !== "object") return null;
  const m = raw as Record<string, unknown>;
  const { versionName, versionCode, publishedAt, sizeBytes, sha256 } = m;
  if (m.file !== APK_FILE || m.package !== APK_PACKAGE) return null;
  if (typeof versionName !== "string" || !/^\d+\.\d+\.\d+$/.test(versionName)) return null;
  if (typeof versionCode !== "number" || !Number.isInteger(versionCode) || versionCode < 1) return null;
  if (typeof publishedAt !== "string" || !/^\d{4}-\d{2}-\d{2}T/.test(publishedAt) || Number.isNaN(Date.parse(publishedAt))) return null;
  if (typeof sizeBytes !== "number" || !Number.isInteger(sizeBytes) || sizeBytes < 1) return null;
  if (typeof sha256 !== "string" || !/^[0-9a-f]{64}$/.test(sha256)) return null;
  return { versionName, versionCode, publishedAt, sizeBytes, sha256, downloadUrl: latestAssetUrl(repo, APK_FILE) };
}

type Fetch = (input: string, init?: RequestInit & { next?: { revalidate: number } }) => Promise<Response>;

/** Lee la última versión estable publicada. Nunca lanza: los errores se vuelven un estado. */
export async function fetchLatestApk(repoSetting: string | undefined, fetchImpl: Fetch = fetch): Promise<ApkState> {
  const repo = parseReleasesRepo(repoSetting);
  if (!repo) return { kind: "none" };
  try {
    const res = await fetchImpl(latestAssetUrl(repo, APK_METADATA_FILE), {
      redirect: "follow",
      signal: AbortSignal.timeout(TIMEOUT_MS),
      next: { revalidate: APK_METADATA_REVALIDATE },
    });
    // 404: el repositorio todavía no tiene una release estable con estos archivos.
    if (res.status === 404) return { kind: "none" };
    if (!res.ok) return { kind: "error" };
    const release = parseApkMetadata(await res.json(), repo);
    return release ? { kind: "available", release } : { kind: "error" };
  } catch {
    return { kind: "error" };
  }
}

export function formatBytes(bytes: number): string {
  const mb = bytes / (1024 * 1024);
  return `${new Intl.NumberFormat("es-CL", { maximumFractionDigits: 1, minimumFractionDigits: 1 }).format(mb)} MB`;
}
