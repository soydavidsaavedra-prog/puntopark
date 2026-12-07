"use client";

import Link from "next/link";
import { usePathname } from "next/navigation";

export interface NavItem {
  href: string;
  label: string;
  badge: string | null;
}

/** Navegación del panel; marca la sección actual. */
export function NavLinks({ items }: { items: NavItem[] }) {
  const path = usePathname();
  return (
    <ul className="flex gap-1 overflow-x-auto pb-1 lg:flex-col lg:overflow-visible lg:pb-0">
      {items.map((i) => {
        const active = i.href === "/" ? path === "/" : path === i.href || path.startsWith(`${i.href}/`);
        return (
          <li key={i.href} className="shrink-0">
            <Link
              href={i.href}
              aria-current={active ? "page" : undefined}
              className={`flex items-center justify-between gap-2 rounded-lg px-3 py-2 text-sm whitespace-nowrap ${
                active ? "bg-white/15 font-medium text-white" : "text-white/80 hover:bg-white/10 hover:text-white"
              }`}
            >
              {i.label}
              {i.badge && <span className="rounded-full bg-white/15 px-1.5 text-[10px] uppercase tracking-wide">{i.badge}</span>}
            </Link>
          </li>
        );
      })}
    </ul>
  );
}
