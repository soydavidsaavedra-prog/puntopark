import type { NextRequest } from "next/server";
import { buildCsp, CSP_HEADER, cspMode, newNonce } from "@/lib/csp";
import { updateSession } from "@/lib/supabase/proxy";

export async function proxy(request: NextRequest) {
  const mode = cspMode(process.env.PANEL_CSP);
  if (mode === "off") return updateSession(request);

  const header = CSP_HEADER[mode];
  const policy = buildCsp(newNonce(), {
    dev: process.env.NODE_ENV === "development",
    https: request.nextUrl.protocol === "https:" || request.headers.get("x-forwarded-proto") === "https",
  });
  const response = await updateSession(request, { [header]: policy });
  response.headers.set(header, policy);
  return response;
}

export const config = {
  // Todo menos archivos estáticos e imágenes.
  matcher: ["/((?!_next/static|_next/image|favicon.ico|.*\\.(?:png|svg|ico|jpg|jpeg|webp)$).*)"],
};
