import Link from "next/link";
import type { QueryProblem } from "@/lib/errors";
import { STATUS_LABEL, type ModuleStatus, type PanelModule, type Scope } from "@/lib/modules";

type Tone = "ok" | "warn" | "bad" | "info" | "neutral";

const TONE: Record<Tone, string> = {
  ok: "bg-ok-bg text-ok",
  warn: "bg-warn-bg text-warn",
  bad: "bg-bad-bg text-bad",
  info: "bg-brand-tint text-brand",
  neutral: "bg-surface-alt text-ink-soft",
};

export function Badge({ tone = "neutral", children }: { tone?: Tone; children: React.ReactNode }) {
  return <span className={`inline-flex items-center rounded-full px-2 py-0.5 text-xs font-medium whitespace-nowrap ${TONE[tone]}`}>{children}</span>;
}

const MODULE_TONE: Record<ModuleStatus, Tone> = { real: "ok", parcial: "warn", pendiente: "neutral" };

export function ModuleStatusBadge({ status }: { status: ModuleStatus }) {
  return <Badge tone={MODULE_TONE[status]}>{STATUS_LABEL[status]}</Badge>;
}

/** Cabecera de cada módulo: qué es y qué alcance tiene el rol actual (sin etiqueta de estado). */
export function ModuleHeader({ module, scope, children }: { module: PanelModule; scope: Scope; children?: React.ReactNode }) {
  return (
    <header className="mb-5 space-y-2">
      <div className="flex flex-wrap items-center gap-2">
        <h1 className="text-xl font-semibold text-brand-dark sm:text-2xl">{module.label}</h1>
        {scope === "limitado" && <Badge tone="info">Vista limitada por tu rol</Badge>}
      </div>
      <p className="max-w-3xl text-sm text-ink-soft">{module.note}</p>
      {children}
    </header>
  );
}

export function Card({ title, children, className = "" }: { title?: string; children: React.ReactNode; className?: string }) {
  return (
    <section className={`rounded-xl border border-line-soft bg-white p-4 shadow-sm ${className}`}>
      {title && <h2 className="mb-3 text-sm font-semibold text-brand-dark">{title}</h2>}
      {children}
    </section>
  );
}

export function EmptyState({ children }: { children: React.ReactNode }) {
  return <p className="rounded-lg border border-dashed border-line bg-white px-4 py-6 text-center text-sm text-ink-soft">{children}</p>;
}

const PROBLEM_TITLE: Record<QueryProblem["kind"], string> = {
  sesion: "Sesión vencida",
  permiso: "Sin permiso",
  conexion: "Sin conexión con el servidor",
  otro: "No se pudieron cargar los datos",
};

/** Error de una consulta. No se muestran cifras parciales en su lugar. */
export function ProblemNotice({ problem }: { problem: QueryProblem }) {
  return (
    <div role="alert" className="rounded-lg border border-bad/30 bg-bad-bg px-4 py-3 text-sm text-bad">
      <p className="font-semibold">{PROBLEM_TITLE[problem.kind]}</p>
      <p>{problem.message}</p>
      {problem.kind === "sesion" && (
        <Link className="mt-1 inline-block font-medium underline" href="/login?motivo=sesion">
          Iniciar sesión
        </Link>
      )}
    </div>
  );
}

export function Notice({ tone = "info", children }: { tone?: Tone; children: React.ReactNode }) {
  return <div className={`rounded-lg px-4 py-3 text-sm ${TONE[tone]}`}>{children}</div>;
}

/** Tabla con desplazamiento horizontal en pantallas angostas. */
export function Table({ head, children, caption }: { head: string[]; children: React.ReactNode; caption?: string }) {
  return (
    <div className="overflow-x-auto rounded-xl border border-line-soft bg-white shadow-sm">
      <table className="min-w-full text-left text-sm">
        {caption && <caption className="sr-only">{caption}</caption>}
        <thead className="bg-surface-alt text-xs uppercase tracking-wide text-ink-soft">
          <tr>
            {head.map((h) => (
              <th key={h} scope="col" className="px-3 py-2 font-medium whitespace-nowrap">
                {h}
              </th>
            ))}
          </tr>
        </thead>
        <tbody className="divide-y divide-line-soft">{children}</tbody>
      </table>
    </div>
  );
}

export function Td({ children, className = "" }: { children: React.ReactNode; className?: string }) {
  return <td className={`px-3 py-2 align-top ${className}`}>{children}</td>;
}

/** Paginación por enlaces (funciona sin JavaScript). */
export function Pagination({ page, total, pageSize, href }: { page: number; total: number | null; pageSize: number; href: (page: number) => string }) {
  const pages = total === null ? null : Math.max(1, Math.ceil(total / pageSize));
  const hasNext = pages === null ? false : page < pages;
  const link = "rounded-lg border border-line bg-white px-3 py-1.5 text-sm hover:bg-surface-alt";
  return (
    <nav aria-label="Paginación" className="mt-3 flex flex-wrap items-center justify-between gap-2 text-sm text-ink-soft">
      <span>
        {total === null ? "Total no disponible" : `${total} ${total === 1 ? "registro" : "registros"}`}
        {pages !== null && pages > 1 && ` · página ${page} de ${pages}`}
      </span>
      <span className="flex gap-2">
        {page > 1 && (
          <Link className={link} href={href(page - 1)}>
            Anterior
          </Link>
        )}
        {hasNext && (
          <Link className={link} href={href(page + 1)}>
            Siguiente
          </Link>
        )}
      </span>
    </nav>
  );
}

/** Filtros por GET: la URL guarda el estado y el servidor valida cada valor. */
export function FilterBar({ children }: { children: React.ReactNode }) {
  return (
    <form method="get" className="mb-4 flex flex-wrap items-end gap-3 rounded-xl border border-line-soft bg-white p-3 shadow-sm">
      {children}
      <button type="submit" className="rounded-lg bg-brand px-4 py-2 text-sm font-medium text-white hover:bg-brand-dark">
        Filtrar
      </button>
    </form>
  );
}

export function SelectFilter({ name, label, value, options }: { name: string; label: string; value: string; options: { value: string; label: string }[] }) {
  return (
    <label className="flex flex-col gap-1 text-xs font-medium text-ink-soft">
      {label}
      <select name={name} defaultValue={value} className="rounded-lg border border-line bg-white px-2 py-2 text-sm text-ink">
        {options.map((o) => (
          <option key={o.value} value={o.value}>
            {o.label}
          </option>
        ))}
      </select>
    </label>
  );
}

export function Tabs({ items, current }: { items: { key: string; label: string; href: string }[]; current: string }) {
  return (
    <nav aria-label="Secciones" className="mb-4 flex flex-wrap gap-2">
      {items.map((t) => (
        <Link
          key={t.key}
          href={t.href}
          aria-current={t.key === current ? "page" : undefined}
          className={`rounded-full px-3 py-1.5 text-sm ${t.key === current ? "bg-brand text-white" : "border border-line bg-white text-ink-soft hover:bg-surface-alt"}`}
        >
          {t.label}
        </Link>
      ))}
    </nav>
  );
}
