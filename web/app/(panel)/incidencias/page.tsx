import type { Metadata } from "next";
import { ConfirmAction } from "@/components/ConfirmAction";
import { PeriodFilter } from "@/components/PeriodFilter";
import { Badge, EmptyState, FilterBar, ModuleHeader, Notice, Pagination, ProblemNotice, SelectFilter, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { mayResolve } from "@/lib/decisions";
import { oneOf, pageOf, PAGE_SIZE, withParams } from "@/lib/filters";
import { formatDateTime } from "@/lib/format";
import { incidentStatus, incidentType } from "@/lib/labels";
import { isFiltered, periodParams, readPeriod } from "@/lib/period";
import { listIncidents } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";
import { resolveIncident } from "./actions";

export const metadata: Metadata = { title: "Incidencias" };

// «cualquiera» y no «todos»: withParams quita «todos» de los enlaces y el valor por defecto es «Abiertas».
const STATUS = ["OPEN", "cualquiera", "RESOLVED"] as const;
const DATE_FIELD = ["creacion", "resolucion"] as const;

export default async function Incidents({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const staff = await requireModule("incidencias");
  const { module, scope } = staff;
  const params = await searchParams;
  const status = oneOf(params, "estado", STATUS);
  const dateField = oneOf(params, "fecha", DATE_FIELD);
  const period = readPeriod(params);
  const page = pageOf(params);
  const keep = { estado: status === "OPEN" ? undefined : status, fecha: dateField === "creacion" ? undefined : dateField };
  const supabase = await createClient();
  const { data: result, problem } = await listIncidents(supabase, status === "cualquiera" ? "todos" : status, page, {
    field: dateField === "resolucion" ? "resolved_at" : "created_at",
    from: period.from,
    to: period.to,
  });
  const data = result.rows;

  return (
    <>
      <ModuleHeader module={module} scope={scope} />
      {params.hecho === "resuelta" && (
        <div role="status" className="mb-4">
          <Notice tone="ok">Incidencia resuelta.</Notice>
        </div>
      )}
      <FilterBar>
        <SelectFilter
          name="estado"
          label="Estado"
          value={status}
          options={[
            { value: "OPEN", label: "Abiertas" },
            { value: "cualquiera", label: "Todas" },
            { value: "RESOLVED", label: "Resueltas" },
          ]}
        />
        <SelectFilter
          name="fecha"
          label="Filtrar por"
          value={dateField}
          options={[
            { value: "creacion", label: "Fecha de creación" },
            { value: "resolucion", label: "Fecha de resolución" },
          ]}
        />
        <PeriodFilter period={period} base="/incidencias" keep={keep} field={dateField === "resolucion" ? "fecha de resolución" : "fecha de creación"} />
      </FilterBar>
      {problem && <ProblemNotice problem={problem} />}
      {!problem && data.length === 0 && (
        <EmptyState>
          No hay incidencias {status === "OPEN" ? "abiertas" : "con estos filtros"}
          {isFiltered(period) ? ` en el periodo ${period.label}` : ""}.
          {dateField === "resolucion" && " Las abiertas no tienen fecha de resolución."}
        </EmptyState>
      )}
      {data.length > 0 && (
        <>
          <Table head={["Fecha", "Tipo", "Patente", "Detalle", "Origen", "Estado", "Acción"]} caption="Incidencias">
            {data.map((i) => {
              const st = incidentStatus(i.status);
              const can = mayResolve(staff.role, staff.userId, i);
              return (
                <tr key={i.id}>
                  <Td className="whitespace-nowrap">{formatDateTime(i.created_at)}</Td>
                  <Td>{incidentType(i.type)}</Td>
                  <Td className="font-mono font-semibold">{i.stay?.plate ?? "—"}</Td>
                  <Td className="max-w-72">{i.description}</Td>
                  <Td>{i.reporter?.display_name ?? "Servidor"}</Td>
                  <Td>
                    <Badge tone={st.tone}>{st.text}</Badge>
                    {i.resolver && (
                      <span className="mt-1 block text-xs text-ink-soft">
                        {i.resolver.display_name}, {formatDateTime(i.resolved_at)}
                      </span>
                    )}
                    {i.resolution && <span className="block max-w-48 text-xs text-ink-soft">{i.resolution}</span>}
                  </Td>
                  <Td>
                    {i.status === "OPEN" && !can.ok ? (
                      <span className="block max-w-40 text-xs text-ink-soft">{can.reason}</span>
                    ) : i.status === "OPEN" ? (
                      <ConfirmAction
                        action={resolveIncident}
                        fields={{ id: i.id }}
                        trigger="Resolver"
                        title={`Resolver: ${incidentType(i.type)}`}
                        description="Marca la incidencia como resuelta con tu nombre. No cambia estadías, pagos ni cajas, no aprueba retiros ni gastos y no permite cobrar de nuevo."
                        confirm="Marcar resuelta"
                        note={{ label: "Cómo se resolvió", required: true, maxLength: 1000 }}
                      />
                    ) : (
                      <span className="text-xs text-ink-soft">—</span>
                    )}
                  </Td>
                </tr>
              );
            })}
          </Table>
        </>
      )}
      {!problem && (
        <Pagination
          page={page}
          total={result.total}
          pageSize={PAGE_SIZE}
          href={(n) => withParams("/incidencias", { ...keep, ...periodParams(period), pagina: n > 1 ? n : undefined })}
        />
      )}
    </>
  );
}
