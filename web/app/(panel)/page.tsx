import type { Metadata } from "next";
import Link from "next/link";
import { PeriodFilter } from "@/components/PeriodFilter";
import { Badge, Card, FilterBar, ModuleHeader, ProblemNotice, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { formatClp, formatDateTime } from "@/lib/format";
import { isFiltered, readPeriod } from "@/lib/period";
import { methodKind } from "@/lib/labels";
import { countPendingRequests, countRows, deviceActivity, paymentTotalsSince, pausedStays, type CountQuery, type Result } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";

export const metadata: Metadata = { title: "Resumen" };

function Kpi({ label, result, href, hint }: { label: string; result: Result<number | null>; href?: string; hint?: string }) {
  const value = result.problem || result.data === null ? "No disponible" : String(result.data);
  const body = (
    <div className="rounded-xl border border-line-soft bg-white p-4 shadow-sm">
      <p className="text-xs font-medium uppercase tracking-wide text-ink-soft">{label}</p>
      <p className={`mt-1 font-semibold text-brand-dark ${result.problem ? "text-base" : "text-3xl"}`}>{value}</p>
      {result.problem && <p className="mt-1 text-xs text-bad">{result.problem.message}</p>}
      {hint && !result.problem && <p className="mt-1 text-xs text-ink-soft">{hint}</p>}
    </div>
  );
  return href ? (
    <Link href={href} className="block rounded-xl focus-visible:outline-2 focus-visible:outline-brand">
      {body}
    </Link>
  ) : (
    body
  );
}

function OwnerOnly({ label }: { label: string }) {
  return (
    <div className="rounded-xl border border-dashed border-line bg-white p-4">
      <p className="text-xs font-medium uppercase tracking-wide text-ink-soft">{label}</p>
      <p className="mt-1 text-sm text-ink-soft">Solo el dueño: los envíos de los teléfonos y la auditoría son suyos (RLS).</p>
    </div>
  );
}

export default async function Dashboard({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const { role, module, scope } = await requireModule("dashboard");
  const params = await searchParams;
  const supabase = await createClient();
  const now = new Date();
  // Sin fechas elegidas, el resumen es de hoy (hora de Santiago).
  const chosen = readPeriod(params, now);
  const period = isFiltered(chosen) ? chosen : { ...readPeriod({ periodo: "hoy" }, now), error: chosen.error };
  const inPeriod = (field: string) => (q: CountQuery) => {
    let r = q;
    if (period.from) r = r.gte(field, period.from.toISOString());
    if (period.to) r = r.lt(field, period.to.toISOString());
    return r;
  };
  const weekAgo = new Date(now.getTime() - 7 * 24 * 3600 * 1000);
  const isOwner = role === "OWNER";

  // Las consultas no dependen unas de otras: van juntas (una espera en vez de tres).
  const [[activeAll, pendingRequests, openIncidents, paused], day, owner] = await Promise.all([
    // Estas tres cifras son completas para ambos roles: RLS deja ver todas las estadías dentro,
    // todas las solicitudes y todas las incidencias al personal.
    Promise.all([
      countRows(supabase, "stay", (q) => q.eq("status", "ACTIVE")),
      countPendingRequests(supabase),
      countRows(supabase, "incident", (q) => q.eq("status", "OPEN")),
      pausedStays(supabase),
    ]),
    // Desde P14 la supervisora lee todas las estadías, cobros y cajas: estas cifras son completas para ambos.
    Promise.all([
      countRows(supabase, "stay", inPeriod("entry_at")),
      countRows(supabase, "stay", (q) => inPeriod("exit_at")(q).eq("status", "CLOSED")),
      countRows(supabase, "shift", (q) => q.eq("status", "OPEN")),
      paymentTotalsSince(supabase, period.from, 20_000, period.to),
    ]),
    // Los envíos (`operation`) siguen siendo solo del dueño.
    isOwner
      ? Promise.all([
          countRows(supabase, "operation", (q) => q.in("result", ["CONFLICT", "REJECTED"]).gte("received_at", weekAgo.toISOString())),
          deviceActivity(supabase),
        ])
      : null,
  ]);

  // Con la anulación pedida el vehículo queda en pausa: no cuenta como dentro.
  const pausedCount = paused.problem ? 0 : paused.data.size;
  const active = activeAll.data === null ? activeAll : { ...activeAll, data: Math.max(0, activeAll.data - pausedCount) };

  return (
    <>
      <ModuleHeader module={module} scope={scope}>
        <p className="text-sm text-ink-soft">
          Datos sincronizados al servidor, consultados el {formatDateTime(now)} (hora de Chile).{" "}
          <Link href="/" className="font-medium text-brand underline">
            Actualizar
          </Link>
          . Lo que un teléfono no ha enviado todavía no aparece aquí.
        </p>
      </ModuleHeader>

      <div className="grid gap-3 sm:grid-cols-3">
        <Kpi
          label="Vehículos dentro"
          result={active}
          href="/estadias?estado=ACTIVE"
          hint={pausedCount > 0 ? `${pausedCount} más en pausa por anulación pedida (no cuentan).` : undefined}
        />
        <Kpi label="Solicitudes pendientes" result={pendingRequests} href="/autorizaciones" />
        <Kpi label="Incidencias abiertas" result={openIncidents} href="/incidencias" />
      </div>

      <h2 className="mt-8 mb-3 text-sm font-semibold text-brand-dark">Operación del periodo</h2>
      <FilterBar>
        <PeriodFilter period={period} base="/" keep={{}} field="fecha de entrada, salida o pago" />
      </FilterBar>
      <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        <Kpi label="Entradas" result={day[0]} hint="Por fecha de entrada." />
        <Kpi label="Salidas" result={day[1]} hint="Por fecha de salida." />
        <Kpi label="Cajas abiertas ahora" result={day[2]} href="/turnos?estado=OPEN" />
        {owner ? (
          <Kpi label="Envíos con conflicto o rechazo (7 días)" result={owner[0]} href="/auditoria?vista=envios&resultado=CONFLICT" />
        ) : (
          <OwnerOnly label="Envíos con conflicto o rechazo" />
        )}
      </div>
      <Card title={`Cobros vigentes: ${period.label}`} className="mt-3">
        {day[3].problem || !day[3].data ? (
          <ProblemNotice problem={day[3].problem ?? { kind: "otro", message: "Sin datos." }} />
        ) : (
          <div className="flex flex-wrap items-end gap-x-8 gap-y-2">
            <div>
              <p className="text-3xl font-semibold text-brand-dark">{formatClp(day[3].data.total)}</p>
              <p className="text-xs text-ink-soft">
                {day[3].data.count} {day[3].data.count === 1 ? "pago" : "pagos"} por hora de pago; los anulados no suman.
              </p>
            </div>
            {Object.entries(day[3].data.byKind).map(([kind, total]) => (
              <div key={kind}>
                <p className="text-lg font-medium">{formatClp(total)}</p>
                <p className="text-xs text-ink-soft">{methodKind(kind).text}</p>
              </div>
            ))}
          </div>
        )}
      </Card>
      {owner && (
        <>
          <h2 className="mt-8 mb-3 text-sm font-semibold text-brand-dark">Teléfonos</h2>
          {owner[1].problem && <ProblemNotice problem={owner[1].problem} />}
          {owner[1].data.length > 0 && (
            <Table head={["Teléfono", "Estado", "Último envío recibido", "Hecho en el teléfono"]} caption="Último envío de cada teléfono">
              {owner[1].data.map((d) => (
                <tr key={d.id}>
                  <Td>{d.name}</Td>
                  <Td>{d.active ? <Badge tone="ok">Activo</Badge> : <Badge>Inactivo</Badge>}</Td>
                  <Td>{d.lastReceivedAt ? formatDateTime(d.lastReceivedAt) : "Nunca"}</Td>
                  <Td>{formatDateTime(d.lastOccurredAt)}</Td>
                </tr>
              ))}
            </Table>
          )}
        </>
      )}
    </>
  );
}
