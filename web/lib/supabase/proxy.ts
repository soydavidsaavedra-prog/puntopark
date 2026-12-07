import { createServerClient } from "@supabase/ssr";
import { NextResponse, type NextRequest } from "next/server";
import { EnvError, supabaseEnv } from "@/lib/env";
import { isPublicPath } from "@/lib/routes";
import { isAuthOutage, SESSION_COOKIE_OPTIONS } from "@/lib/supabase/options";

/**
 * Renueva la sesión en cada petición y manda a /login a quien no la tenga. El rol se
 * comprueba después, en el layout del panel, leyendo `public.profile` con RLS.
 */
export async function updateSession(request: NextRequest, extraRequestHeaders: Record<string, string> = {}): Promise<NextResponse> {
  // Las cabeceras extra (la CSP con su nonce) llegan a Next junto con las cookies renovadas.
  const next = () => {
    const headers = new Headers(request.headers);
    Object.entries(extraRequestHeaders).forEach(([k, v]) => headers.set(k, v));
    return NextResponse.next({ request: { headers } });
  };
  let response = next();
  const path = request.nextUrl.pathname;
  let env;
  try {
    env = supabaseEnv();
  } catch (e) {
    if (e instanceof EnvError) {
      // Sin configuración no hay sesión posible: /login explica qué falta.
      return isPublicPath(path) ? response : NextResponse.redirect(new URL("/login", request.url));
    }
    throw e;
  }

  const supabase = createServerClient(env.url, env.publishableKey, {
    cookieOptions: SESSION_COOKIE_OPTIONS,
    cookies: {
      getAll: () => request.cookies.getAll(),
      setAll: (list) => {
        list.forEach(({ name, value }) => request.cookies.set(name, value));
        response = next();
        list.forEach(({ name, value, options }) => response.cookies.set(name, value, options));
      },
    },
  });

  // getUser valida el token con Supabase Auth (no solo lo decodifica).
  let signedIn = false;
  let outage = false;
  try {
    const { data, error } = await supabase.auth.getUser();
    signedIn = Boolean(data.user);
    outage = isAuthOutage(error);
  } catch {
    outage = true;
  }
  const hasSessionCookie = request.cookies.getAll().some((c) => c.name.startsWith("sb-"));

  // Con Auth caído y una sesión guardada se deja pasar: la página vuelve a comprobar la
  // sesión y, si sigue caído, muestra el error de conexión en vez de expulsar a /login.
  if (!signedIn && outage && hasSessionCookie) return response;

  if (!signedIn && !isPublicPath(path)) {
    const url = new URL("/login", request.url);
    const next = path + request.nextUrl.search;
    if (path !== "/") url.searchParams.set("siguiente", next);
    if (hasSessionCookie) url.searchParams.set("motivo", "sesion");
    const redirect = NextResponse.redirect(url);
    response.cookies.getAll().forEach((c) => redirect.cookies.set(c));
    return redirect;
  }
  return response;
}
