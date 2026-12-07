/**
 * Configuración del servidor del panel. Solo la URL del proyecto y la clave publicable:
 * la seguridad la ponen la sesión de cada persona y las políticas RLS de Supabase.
 */
export interface SupabaseEnv {
  url: string;
  publishableKey: string;
}

export class EnvError extends Error {}

/** Valida la configuración y se niega a usar claves de servicio o secretas. */
export function parseSupabaseEnv(raw: { url?: string; key?: string }): SupabaseEnv {
  const url = raw.url?.trim();
  const key = raw.key?.trim();
  if (!url || !key) {
    throw new EnvError("Falta SUPABASE_URL o SUPABASE_PUBLISHABLE_KEY (ver web/.env.example).");
  }
  let parsed: URL;
  try {
    parsed = new URL(url);
  } catch {
    throw new EnvError("SUPABASE_URL no es una dirección válida.");
  }
  const local = parsed.hostname === "127.0.0.1" || parsed.hostname === "localhost";
  if (parsed.protocol !== "https:" && !(local && parsed.protocol === "http:")) {
    throw new EnvError("SUPABASE_URL debe usar https (http solo para un Supabase local).");
  }
  if (key.startsWith("sb_secret_") || looksLikeServiceRoleJwt(key)) {
    throw new EnvError("La clave es de servicio o secreta. El panel solo acepta la clave publicable (sb_publishable_...).");
  }
  if (!key.startsWith("sb_publishable_")) {
    throw new EnvError("SUPABASE_PUBLISHABLE_KEY debe ser la clave publicable (sb_publishable_...).");
  }
  return { url: parsed.origin, publishableKey: key };
}

function looksLikeServiceRoleJwt(key: string): boolean {
  const parts = key.split(".");
  if (parts.length !== 3 || !parts[1]) return false;
  try {
    const payload = JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8")) as { role?: unknown };
    return payload.role === "service_role";
  } catch {
    return false;
  }
}

export function supabaseEnv(): SupabaseEnv {
  return parseSupabaseEnv({ url: process.env.SUPABASE_URL, key: process.env.SUPABASE_PUBLISHABLE_KEY });
}
