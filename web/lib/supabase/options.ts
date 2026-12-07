/**
 * Cookies de sesión: el panel no tiene cliente de Supabase en el navegador, así que el
 * JavaScript de la página nunca necesita leerlas (httpOnly). SameSite=Lax evita que otro
 * sitio las envíe en un POST.
 */
export const SESSION_COOKIE_OPTIONS = { path: "/", sameSite: "lax", httpOnly: true } as const;

/**
 * Supabase Auth no respondió (red caída o error 5xx). No es una sesión vencida: no se debe
 * mandar a la persona a /login como si hubiera salido.
 */
export function isAuthOutage(error: { name?: string; status?: number } | null | undefined): boolean {
  if (!error) return false;
  return error.name === "AuthRetryableFetchError" || (typeof error.status === "number" && error.status >= 500);
}

export const OUTAGE_MESSAGE = "No se pudo conectar con el servidor. Revisa la conexión e inténtalo de nuevo.";
