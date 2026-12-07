import type { Metadata } from "next";
import Link from "next/link";
import { PeriodFilter } from "@/components/PeriodFilter";
import { Badge, Card, EmptyState, FilterBar, ModuleHeader, Notice, ProblemNotice, SelectFilter, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { oneOf, withParams } from "@/lib/filters";
import { formatDateTime } from "@/lib/format";
import { periodParams, localDay, formatDay } from "@/lib/period";
import { boundedPeriod, formatMetric, GROUP_LABEL, METRICS, type MetricGroup } from "@/lib/performance";
import { ROLE_LABEL, type Role } from "@/lib/roles";
import { employeePerformance, teamPerformance, type PerformanceMetrics } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";

export const metadata: Metadata = { title: "Evaluación de empleados" };

const BUCKET = ["day", "week", "month"] as const;
const BUCKET_LABEL: Record<(typeof BUCKET)[number], string> = { day: "Por día", week: "Por semana", month: "Por mes" };
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** Columnas del equipo: productividad, cobros por método y caja; lo informativo va aparte. */
const TEAM_COLUMNS = ["shifts", "hoursWorked", "entries", "exits", "operationsPerShift", "revenueCashClp", "revenueElectronicClp", "revenueTotalClp", "cashShortageClp"];
const TEAM_INFO = ["entriesVoided", "syncProblems", "incidentsLinked"];
const SERIES_COLUMNS = ["shifts", "hoursWorked", "entries", "exits", "operations", "revenueCashClp", "revenueElectronicClp", "revenueTotalClp", "cashShortageClp"];

function label(key: string): string {
  return METRICS.find((m) => m.key === key)?.label ?? key;
}

function roleLabel(role: string | null | undefined): string {
  return role && role in ROLE_LABEL ? ROLE_LABEL[role as Role] : (role ?? "—");
}

/** Barra simple para comparar tramos (sin estilos en línea: la CSP los bloquea); el número va al lado. */
function Bar({ value, max }: { value: number; max: number }) {
  return <progress aria-hidden value={value} max={max > 0 ? max : 1} className="ml-2 h-2 w-16 align-middle accent-brand" />;
}

function MetricGroupCard({ group, metrics }: { group: MetricGroup; metrics: PerformanceMetrics }) {
  const defs = METRICS.filter((m) => m.group === group);
  return (
    <Card title={GROUP_LABEL[group]}>
      <dl className="space-y-2 text-sm">
        {defs.map((m) => (
          <div key={m.key} className="flex items-baseline justify-between gap-3 border-b border-line-soft pb-1 last:border-0">
            <dt>
              {m.label}
              <span className="block text-xs text-ink-soft">{m.source}</span>
            </dt>
            <dd className="font-semibold tabular-nums">{formatMetric(m.key, metrics[m.key])}</dd>
          </div>
        ))}
      </dl>
      {group === "informativo" && (
        <p className="mt-3 text-xs text-ink-soft">
          Se muestran para entender el periodo, no para penalizar: pueden ser fallas técnicas, anulaciones pedidas por la propia persona o problemas ajenos. Ningún plan de bonos puede usarlas.
        </p>
      )}
    </Card>
  );
}

export default async function Performance({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const { module, scope, userId } = await requireModule("desempeno");
  const params = await searchParams;
  const period = boundedPeriod(params);
  const raw = typeof params.persona === "string" ? params.persona : "";
  const person = UUID.test(raw) ? raw : null;
  const bucket = oneOf(params, "tramo", BUCKET);
  const keep = { persona: person ?? undefined, tramo: bucket === "day" ? undefined : bucket };
  const supabase = await createClient();

  const [team, detail] = await Promise.all([
    teamPerformance(supabase, period.from, period.to),
    person ? employeePerformance(supabase, person, period.from, period.to, bucket) : null,
  ]);
  const available = team.available && (detail?.available ?? true);
  const lastDay = localDay(new Date(period.to.getTime() - 1));

  return (
    <>
      <ModuleHeader module={module} scope={scope} />
      {!available && (
        <Notice tone="warn">
          El servidor todavía no tiene la evaluación de desempeño (falta aplicar la propuesta P22). No se muestran cifras inventadas.
        </Notice>
      )}
      <FilterBar>
        {person && <input type="hidden" name="persona" value={person} />}
        <SelectFilter name="tramo" label="Evolución" value={bucket} options={BUCKET.map((b) => ({ value: b, label: BUCKET_LABEL[b] }))} />
        <PeriodFilter period={period} base="/desempeno" keep={keep} field="fecha de cada evento (apertura, entrada, salida, pago)" />
      </FilterBar>
      <p className="mb-4 text-xs text-ink-soft">
        Del {formatDay(localDay(period.from))} al {formatDay(lastDay)}, hora de Santiago. Los ingresos brutos no son el único indicador: se muestran también turnos, operaciones, cobros por método y caja.
      </p>

      {team.problem && <ProblemNotice problem={team.problem} />}
      {available && !team.problem && team.data.length === 0 && <EmptyState>No hay personas visibles para tu rol.</EmptyState>}
      {team.data.length > 0 && (
        <Table head={["Persona", ...TEAM_COLUMNS.map(label), "Informativo"]} caption="Desempeño del equipo en el periodo">
          {team.data.map((r) => (
            <tr key={r.employee_id} className={r.employee_id === person ? "bg-surface-alt" : undefined}>
              <Td>
                <Link href={withParams("/desempeno", { ...keep, persona: r.employee_id, ...periodParams(period) })} className="font-medium text-brand underline">
                  {r.display_name}
                </Link>
                <span className="block text-xs text-ink-soft">
                  {roleLabel(r.role)}
                  {!r.active && " · inactiva"}
                  {r.employee_id === userId && " · tú"}
                </span>
              </Td>
              {TEAM_COLUMNS.map((k) => (
                <Td key={k} className="whitespace-nowrap tabular-nums">
                  {formatMetric(k, r.metrics[k])}
                </Td>
              ))}
              <Td className="text-xs text-ink-soft">
                {TEAM_INFO.map((k) => `${label(k)}: ${formatMetric(k, r.metrics[k])}`).join(" · ")}
              </Td>
            </tr>
          ))}
        </Table>
      )}

      {detail?.problem && <ProblemNotice problem={detail.problem} />}
      {detail?.data && (
        <section className="mt-6 space-y-4" aria-labelledby="detalle">
          <div className="flex flex-wrap items-center gap-2">
            <h2 id="detalle" className="text-lg font-semibold text-brand-dark">
              {detail.data.employeeName ?? "Persona"}
            </h2>
            <Badge tone="info">{roleLabel(detail.data.role)}</Badge>
            <Link href={withParams("/desempeno", { tramo: keep.tramo, ...periodParams(period) })} className="text-sm text-brand underline">
              Cerrar detalle
            </Link>
          </div>
          <div className="grid gap-4 lg:grid-cols-2">
            {(["productividad", "cobros", "caja", "informativo"] as const).map((g) => (
              <MetricGroupCard key={g} group={g} metrics={detail.data!.metrics} />
            ))}
          </div>
          <h3 className="text-base font-semibold text-brand-dark">Evolución {BUCKET_LABEL[bucket].toLowerCase()}</h3>
          {detail.data.series.length === 0 ? (
            <EmptyState>Sin tramos en el periodo.</EmptyState>
          ) : (
            <Table head={["Desde", ...SERIES_COLUMNS.map(label)]} caption={`Evolución ${BUCKET_LABEL[bucket].toLowerCase()}`}>
              {detail.data.series.map((s) => {
                return (
                  <tr key={s.start}>
                    <Td className="whitespace-nowrap">{formatDateTime(s.start)}</Td>
                    {SERIES_COLUMNS.map((k) => {
                      const max = Math.max(...detail.data!.series.map((x) => Number(x.metrics[k] ?? 0)));
                      return (
                        <Td key={k} className="whitespace-nowrap tabular-nums">
                          {formatMetric(k, s.metrics[k])}
                          {(k === "operations" || k === "revenueTotalClp") && <Bar value={Number(s.metrics[k] ?? 0)} max={max} />}
                        </Td>
                      );
                    })}
                  </tr>
                );
              })}
            </Table>
          )}
        </section>
      )}
    </>
  );
}
