/** Rutas que no exigen sesión. Todo lo demás pasa por el proxy y por el layout del panel. */
const PUBLIC_PATHS = ["/login", "/acceso-denegado", "/auth/salir"];

export function isPublicPath(pathname: string): boolean {
  return PUBLIC_PATHS.some((p) => pathname === p || pathname.startsWith(`${p}/`));
}

/** Destino tras iniciar sesión: solo rutas internas, nunca otra web. */
export function safeNext(value: string | null | undefined): string {
  if (!value || !value.startsWith("/") || value.startsWith("//") || value.startsWith("/\\")) return "/";
  if (isPublicPath(value.split("?")[0] ?? "")) return "/";
  return value;
}

/**
 * ¿La petición viene de otro sitio? Usa Sec-Fetch-Site (navegadores actuales) y, si no
 * está, compara Origin con el host. Sin ninguna de las dos (curl, pruebas) no se bloquea:
 * la cookie SameSite=Lax ya impide que otro sitio la envíe.
 */
export function isCrossSiteRequest(headers: Headers, host: string): boolean {
  const site = headers.get("sec-fetch-site");
  if (site) return site !== "same-origin" && site !== "none";
  const origin = headers.get("origin");
  if (!origin || origin === "null") return origin === "null";
  try {
    return new URL(origin).host !== host;
  } catch {
    return true;
  }
}
