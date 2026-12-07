import type { Metadata } from "next";
import { PeriodFilter } from "@/components/PeriodFilter";
import { Badge, EmptyState, FilterBar, ModuleHeader, Pagination, ProblemNotice, SelectFilter, Table, Tabs, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { oneOf, pageOf, PAGE_SIZE, withParams } from "@/lib/filters";
import { formatDateTime } from "@/lib/format";
import { operationResult, operationType } from "@/lib/labels";
import { isFiltered, periodParams, readPeriod } from "@/lib/period";
import { listAudit, listOperations, listProfiles } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";

export const metadata: Metadata = { title: "Auditoría" };

const VIEWS = ["cambios", "envios"] as const;
const TABLES = [
  "todas", "stay", "payment", "payment_void", "shift", "cash_movement", "authorization_request", "authorization_rule",
  "incident", "profile", "device", "tariff", "tariff_version", "payment_method", "special_ticket_issue", "special_ticket_use",
] as const;
const RESULTS = ["todos", "ACCEPTED", "CONFLICT", "REJECTED"] as const;
const OP_DATE = ["recibido", "hecho"] as const;

const TABLE_LABEL: Record<string, string> = {
  todas: "Todas", stay: "Estadías", payment: "Pagos", payment_void: "Anulaciones de pagos", shift: "Cajas", cash_movement: "Movimientos de caja",
  authorization_request: "Solicitudes", authorization_rule: "Reglas de autorización", incident: "Incidencias", profile: "Equipo", device: "Teléfonos",
  tariff: "Tarifas", tariff_version: "Versiones de tarifa", payment_method: "Métodos de pago", special_ticket_issue: "Tickets especiales",
  special_ticket_use: "Usos de tickets especiales",
};

export default async function Audit({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const { module, scope } = await requireModule("auditoria");
  const params = await searchParams;
  const view = oneOf(params, "vista", VIEWS);
  const page = pageOf(params);
  const period = readPeriod(params);
  const supabase = await createClient();
  const tabs = [
    { key: "cambios", label: "Cambios en el servidor", href: "/auditoria" },
    { key: "envios", label: "Envíos de los teléfonos", href: "/auditoria?vista=envios" },
  ];

  if (view === "envios") {
    const result = oneOf(params, "resultado", RESULTS);
    const opDate = oneOf(params, "fecha", OP_DATE);
    const keep = { vista: "envios", resultado: result, fecha: opDate === "recibido" ? undefined : opDate };
    const { data, problem } = await listOperations(supabase, result, page, {
      field: opDate === "hecho" ? "occurred_at" : "received_at",
      from: period.from,
      to: period.to,
    });
    return (
      <>
        <ModuleHeader module={module} scope={scope} />
        <Tabs items={tabs} current={view} />
        <FilterBar>
          <input type="hidden" name="vista" value="envios" />
          <SelectFilter
            name="resultado"
            label="Resultado"
            value={result}
            options={RESULTS.map((r) => ({ value: r, label: r === "todos" ? "Todos" : operationResult(r).text }))}
          />
          <SelectFilter
            name="fecha"
            label="Filtrar por"
            value={opDate}
            options={[
              { value: "recibido", label: "Fecha de recepción" },
              { value: "hecho", label: "Fecha en el teléfono" },
            ]}
          />
          <PeriodFilter period={period} base="/auditoria" keep={keep} field={opDate === "hecho" ? "fecha en el teléfono" : "fecha de recepción"} />
        </FilterBar>
        {problem && <ProblemNotice problem={problem} />}
        {!problem && data.rows.length === 0 && (
          <EmptyState>No hay envíos con estos filtros{isFiltered(period) ? ` en el periodo ${period.label}` : ""}.</EmptyState>
        )}
        {data.rows.length > 0 && (
          <Table head={["Recibido", "Hecho en el teléfono", "Operación", "Teléfono", "Envió", "Resultado"]} caption="Envíos">
            {data.rows.map((o) => {
              const r = operationResult(o.result);
              return (
                <tr key={o.id}>
                  <Td className="whitespace-nowrap">{formatDateTime(o.received_at)}</Td>
                  <Td className="whitespace-nowrap">{formatDateTime(o.occurred_at)}</Td>
                  <Td>
                    {operationType(o.type)}
                    {o.client_seq !== null && <span className="block text-xs text-ink-soft">n.º {o.client_seq}</span>}
                  </Td>
                  <Td>{o.device?.name ?? "—"}</Td>
                  <Td>{o.submitter?.display_name ?? "—"}</Td>
                  <Td>
                    <Badge tone={r.tone}>{r.text}</Badge>
                    {o.result_note && <span className="mt-1 block max-w-64 text-xs text-ink-soft">{o.result_note}</span>}
                  </Td>
                </tr>
              );
            })}
          </Table>
        )}
        {!problem && (
          <Pagination
            page={page}
            total={data.total}
            pageSize={PAGE_SIZE}
            href={(n) => withParams("/auditoria", { ...keep, ...periodParams(period), pagina: n > 1 ? n : undefined })}
          />
        )}
      </>
    );
  }

  const table = oneOf(params, "tabla", TABLES);
  const [{ data, problem }, profiles] = await Promise.all([
    listAudit(supabase, table, page, { field: "at", from: period.from, to: period.to }),
    listProfiles(supabase),
  ]);
  const names = new Map(profiles.data.map((p) => [p.id, p.display_name]));
  return (
    <>
      <ModuleHeader module={module} scope={scope} />
      <Tabs items={tabs} current={view} />
      <FilterBar>
        <SelectFilter name="tabla" label="Tabla" value={table} options={TABLES.map((t) => ({ value: t, label: TABLE_LABEL[t] ?? t }))} />
        <PeriodFilter period={period} base="/auditoria" keep={{ tabla: table }} field="fecha del cambio" />
      </FilterBar>
      {problem && <ProblemNotice problem={problem} />}
      {!problem && data.rows.length === 0 && (
        <EmptyState>No hay cambios registrados con estos filtros{isFiltered(period) ? ` en el periodo ${period.label}` : ""}.</EmptyState>
      )}
      {data.rows.length > 0 && (
        <Table head={["Fecha", "Tabla", "Acción", "Registro", "Quién", "Detalle"]} caption="Auditoría">
          {data.rows.map((a) => (
            <tr key={a.id}>
              <Td className="whitespace-nowrap">{formatDateTime(a.at)}</Td>
              <Td>{TABLE_LABEL[a.table_name] ?? a.table_name}</Td>
              <Td>{a.action === "INSERT" ? "Alta" : "Cambio"}</Td>
              <Td className="font-mono text-xs">{a.row_id}</Td>
              <Td className="text-xs">
                {a.actor_id ? (names.get(a.actor_id) ?? <span className="font-mono">{a.actor_id.slice(0, 8)}</span>) : "Sistema"}
                <span className="block text-ink-soft">{a.db_role}</span>
              </Td>
              <Td>
                <details>
                  <summary className="cursor-pointer text-xs text-brand">Ver datos</summary>
                  <pre className="mt-1 max-h-64 max-w-md overflow-auto rounded bg-surface-alt p-2 text-[11px]">{JSON.stringify(a.new_row, null, 2)}</pre>
                </details>
              </Td>
            </tr>
          ))}
        </Table>
      )}
      {!problem && (
        <Pagination page={page} total={data.total} pageSize={PAGE_SIZE} href={(n) => withParams("/auditoria", { tabla: table, ...periodParams(period), pagina: n > 1 ? n : undefined })} />
      )}
    </>
  );
}
