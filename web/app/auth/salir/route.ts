import { NextResponse, type NextRequest } from "next/server";
import { createClient } from "@/lib/supabase/server";
import { isCrossSiteRequest } from "@/lib/routes";

/** Cierra la sesión. Solo POST y solo desde el propio panel: otro sitio no puede cerrarla. */
export async function POST(request: NextRequest) {
  // El host con que llegó la petición: con `next start`, nextUrl trae el del servidor.
  if (isCrossSiteRequest(request.headers, request.headers.get("host") ?? request.nextUrl.host)) {
    return new NextResponse("Solicitud rechazada: origen distinto del panel.", { status: 403 });
  }
  try {
    const supabase = await createClient();
    await supabase.auth.signOut();
  } catch {
    // Sin configuración o sin red igual se vuelve al acceso; las cookies se limpian abajo.
  }
  // Redirección relativa: el navegador la resuelve contra el origen del panel. Con una
  // absoluta desde request.url, `next start` mandaba a localhost (otro origen, que la CSP
  // bloquea en form-action).
  const response = new NextResponse(null, { status: 303, headers: { Location: "/login?motivo=salida" } });
  for (const c of request.cookies.getAll()) if (c.name.startsWith("sb-")) response.cookies.delete(c.name);
  return response;
}
