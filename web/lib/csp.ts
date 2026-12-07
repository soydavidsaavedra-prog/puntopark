/**
 * Content-Security-Policy del panel, apagada por defecto. Se enciende con la variable
 * de servidor PANEL_CSP:
 *   - sin definir u "off": no se envía (comportamiento de siempre);
 *   - "report-only": el navegador solo avisa en la consola, no bloquea (para staging);
 *   - "enforce": bloquea lo que no cumpla.
 *
 * Cómo funciona: el proxy genera un nonce por petición y lo pone en la cabecera de la
 * petición; Next lo lee y se lo pone a sus scripts y estilos (por eso el panel tiene
 * que renderizarse en cada petición, y lo hace: todas las páginas leen la sesión).
 * El navegador nunca habla con Supabase (todo va por el servidor de Next), así que
 * connect-src se queda en 'self'.
 */
export type CspMode = "off" | "report-only" | "enforce";

export function cspMode(value: string | undefined): CspMode {
  const v = value?.trim().toLowerCase();
  return v === "report-only" || v === "enforce" ? v : "off";
}

export function newNonce(): string {
  return btoa(crypto.randomUUID());
}

/** sha256 de `color:transparent` (comprobado en tests/lib.test.ts). */
export const NEXT_IMAGE_STYLE_HASH = "sha256-zlqnbDt84zf1iSefLU/ImC54isoprH/MRiVZGskwexk=";

export function buildCsp(nonce: string, opts: { dev: boolean; https: boolean }): string {
  return [
    "default-src 'self'",
    // 'strict-dynamic': los scripts con nonce pueden cargar los trozos de Next; nada más.
    // En desarrollo React necesita eval para reconstruir errores; en producción no.
    `script-src 'self' 'nonce-${nonce}' 'strict-dynamic'${opts.dev ? " 'unsafe-eval'" : ""}`,
    `style-src 'self' ${opts.dev ? "'unsafe-inline'" : `'nonce-${nonce}'`}`,
    // next/image escribe style="color:transparent" en cada <img>: se permite solo ese
    // atributo exacto por su hash, no estilos en línea en general.
    `style-src-attr ${opts.dev ? "'unsafe-inline'" : `'unsafe-hashes' '${NEXT_IMAGE_STYLE_HASH}'`}`,
    "img-src 'self' data: blob:",
    "font-src 'self'",
    "connect-src 'self'",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
    "frame-ancestors 'none'",
    // Solo detrás de https: en http://localhost forzaría https y rompería la carga.
    ...(opts.https ? ["upgrade-insecure-requests"] : []),
  ].join("; ");
}

export const CSP_HEADER: Record<Exclude<CspMode, "off">, string> = {
  "report-only": "Content-Security-Policy-Report-Only",
  enforce: "Content-Security-Policy",
};
