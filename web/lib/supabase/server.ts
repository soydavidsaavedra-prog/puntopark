import { createServerClient } from "@supabase/ssr";
import { cookies } from "next/headers";
import { supabaseEnv } from "@/lib/env";
import { SESSION_COOKIE_OPTIONS } from "@/lib/supabase/options";

/**
 * Cliente de Supabase con la sesión de quien navega (cookies). Cada consulta pasa por
 * RLS con su rol: el panel no tiene ningún acceso propio. Uno nuevo por petición.
 */
export async function createClient() {
  const env = supabaseEnv();
  const store = await cookies();
  return createServerClient(env.url, env.publishableKey, {
    cookieOptions: SESSION_COOKIE_OPTIONS,
    cookies: {
      getAll: () => store.getAll(),
      setAll: (list) => {
        try {
          list.forEach(({ name, value, options }) => store.set(name, value, options));
        } catch {
          // Desde un componente de servidor no se pueden escribir cookies; el proxy renueva la sesión.
        }
      },
    },
  });
}
