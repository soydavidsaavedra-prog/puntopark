import Image from "next/image";
import { NavLinks } from "@/components/NavLinks";
import { requireStaff } from "@/lib/auth";
import { visibleModules } from "@/lib/modules";
import { MARCA_NOMBRE } from "@/lib/marca";
import { ROLE_LABEL } from "@/lib/roles";

// Datos de operación: siempre frescos, con la sesión de quien navega.
export const dynamic = "force-dynamic";

export default async function PanelLayout({ children }: { children: React.ReactNode }) {
  const staff = await requireStaff();
  const items = visibleModules(staff.role).map((m) => ({
    href: m.href,
    label: m.label,
    badge: null,
  }));
  return (
    <div className="lg:flex">
      <aside className="bg-brand-dark px-3 pt-3 text-white lg:sticky lg:top-0 lg:flex lg:h-dvh lg:w-64 lg:shrink-0 lg:flex-col lg:py-4">
        <div className="mb-3 flex items-center gap-2 px-2">
          <Image src="/isologo.png" alt="" width={32} height={32} className="rounded bg-white p-0.5" />
          <span className="font-semibold tracking-wide">{MARCA_NOMBRE}</span>
        </div>
        <nav aria-label="Módulos" className="lg:flex-1 lg:overflow-y-auto">
          <NavLinks items={items} />
        </nav>
        <div className="flex items-center justify-between gap-2 border-t border-white/10 px-2 py-3 text-sm lg:block lg:space-y-2">
          <div className="min-w-0">
            <p className="truncate font-medium">{staff.profile.display_name}</p>
            <p className="text-xs text-white/70">{ROLE_LABEL[staff.role]}</p>
            <a href="/cuenta" className="text-xs text-white/80 underline hover:text-white">Mi cuenta</a>
          </div>
          <form action="/auth/salir" method="post">
            <button className="rounded-lg border border-white/30 px-3 py-1.5 text-xs hover:bg-white/10">Cerrar sesión</button>
          </form>
        </div>
      </aside>
      <main className="min-w-0 flex-1 px-4 py-6 sm:px-6 lg:px-8">{children}</main>
    </div>
  );
}
