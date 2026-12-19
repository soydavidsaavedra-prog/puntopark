import type { Metadata } from "next";
import { PeriodFilter } from "@/components/PeriodFilter";
import { Badge, EmptyState, FilterBar, ModuleHeader, Notice, Pagination, ProblemNotice, SelectFilter, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { oneOf, pageOf, PAGE_SIZE, plateQuery, STAY_MODE, STAY_STATUS, withParams } from "@/lib/filters";
import { formatClp, formatDateTime, formatDuration } from "@/lib/format";
import { stayStatus, stayType } from "@/lib/labels";
import { isFiltered, periodParams, readPeriod } from "@/lib/period";
import { listStays, pausedStays } from "@/lib/queries";
import { describeSnapshot, parseSnapshot, quickModeLabel } from "@/lib/snapshot";
import { createClient } from "@/lib/supabase/server";

export const metadata: Metadata = { title: "Vehículos y estadías" };

type Search = Promise<Record<string, string | string[] | undefined>>;

const STATUS_OPTIONS = [
  { value: "todos", label: "Todos" },
  { value: "ACTIVE", label: "Dentro" },
  { value: "CLOSED", label: "Salió" },
  { value: "VOIDED", label: "Anulada" },
];
const DATE_FIELD = ["entrada", "salida"] as const;
const MODE_OPTIONS = [
  { value: "todas", label: "Todas" },
  { value: "GENERAL", label: "General" },
  { value: "TRUCK", label: "Camiones" },
  { value: "DAILY", label: "Ticket diario" },
  { value: "SIN", label: "Sin modalidad" },
];

export default async function Stays({ searchParams }: { searchParams: Search }) {
  const { module, scope } = await requireModule("estadias");
  const params = await searchParams;
  const dateField = oneOf(params, "fecha", DATE_FIELD);
  const period = readPeriod(params);
  const filters = {
    page: pageOf(params), plate: plateQuery(params), status: oneOf(params, "estado", STAY_STATUS), mode: oneOf(params, "modalidad", STAY_MODE),
    range: { field: dateField === "salida" ? ("exit_at" as const) : ("entry_at" as const), from: period.from, to: period.to },
  };
  const supabase = await createClient();
  // Con la anulación pedida, el vehículo queda en pausa: fuera de «Dentro» y con el tiempo detenido.
  const paused = (await pausedStays(supabase)).data;
  const { data, problem } = await listStays(supabase, { ...filters, exclude: filters.status === "ACTIVE" ? [...paused.keys()] : [] });
  const now = new Date();
  const keep = { patente: filters.plate, estado: filters.status, modalidad: filters.mode, fecha: dateField === "entrada" ? undefined : dateField };
  const href = (page: number) => withParams("/estadias", { ...keep, ...periodParams(period), pagina: page > 1 ? page : undefined });

  return (
    <>
      <ModuleHeader module={module} scope={scope} />
      {scope === "limitado" && (
        <div className="mb-4">
          <Notice tone="warn">
            Ves los vehículos que están dentro y las estadías ligadas a una solicitud de autorización. Las estadías cerradas por otras personas no aparecen: esta
            lista no es el historial completo del negocio.
          </Notice>
        </div>
      )}
      <FilterBar>
        <label className="flex flex-col gap-1 text-xs font-medium text-ink-soft">
          Patente
          <input
            name="patente"
            defaultValue={filters.plate}
            maxLength={12}
            placeholder="ABCD12"
            autoCapitalize="characters"
            className="w-36 rounded-lg border border-line px-2 py-2 text-sm uppercase text-ink"
          />
        </label>
        <SelectFilter name="estado" label="Estado" value={filters.status} options={STATUS_OPTIONS} />
        <SelectFilter name="modalidad" label="Modalidad" value={filters.mode} options={MODE_OPTIONS} />
        <SelectFilter
          name="fecha"
          label="Filtrar por"
          value={dateField}
          options={[
            { value: "entrada", label: "Fecha de entrada" },
            { value: "salida", label: "Fecha de salida" },
          ]}
        />
        <PeriodFilter period={period} base="/estadias" keep={keep} field={dateField === "salida" ? "fecha de salida" : "fecha de entrada"} />
      </FilterBar>

      {problem && <ProblemNotice problem={problem} />}
      {!problem && data.rows.length === 0 && (
        <EmptyState>
          No hay estadías con estos filtros{isFiltered(period) ? ` en el periodo ${period.label}` : ""}.
          {dateField === "salida" && " Los vehículos que siguen dentro no tienen fecha de salida."}
        </EmptyState>
      )}
      {data.rows.length > 0 && (
        <Table head={["Patente", "Estado", "Entrada", "Salida", "Tiempo", "Tarifa aplicada", "Total", "Pagado", "Saldo", "Registró"]} caption="Estadías">
          {data.rows.map((s) => {
            const snap = parseSnapshot(s.tariff_snapshot);
            const st = stayStatus(s.status);
            const pausedAt = s.status === "ACTIVE" ? paused.get(s.id) : undefined;
            return (
              <tr key={s.id}>
                <Td>
                  <span className="font-mono font-semibold">{s.plate}</span>
                  <span className="block text-xs text-ink-soft">{s.public_code}</span>
                  {s.type !== "NORMAL" && <span className="block text-xs text-ink-soft">{stayType(s.type).text}</span>}
                </Td>
                <Td>
                  {pausedAt ? <Badge tone="warn">En pausa: anulación pedida</Badge> : <Badge tone={st.tone}>{st.text}</Badge>}
                  {s.void_reason && <span className="mt-1 block max-w-48 text-xs text-ink-soft">{s.void_reason}</span>}
                </Td>
                <Td className="whitespace-nowrap">{formatDateTime(s.entry_at)}</Td>
                <Td className="whitespace-nowrap">{formatDateTime(s.exit_at)}</Td>
                <Td className="whitespace-nowrap">
                  {s.status === "VOIDED" ? "—" : formatDuration(s.entry_at, s.exit_at ?? pausedAt ?? null, now)}
                  {pausedAt && <span className="block text-xs text-ink-soft">Detenido desde {formatDateTime(pausedAt)}</span>}
                </Td>
                <Td>
                  {snap ? (
                    <>
                      <span className="block">{snap.name}</span>
                      <span className="block text-xs text-ink-soft">
                        {quickModeLabel(snap.quickMode)} · {describeSnapshot(snap, formatClp)}
                      </span>
                    </>
                  ) : (
                    <span className="text-xs text-ink-soft">Formato de tarifa no reconocido</span>
                  )}
                </Td>
                <Td className="whitespace-nowrap">{s.status === "ACTIVE" ? <span className="text-xs text-ink-soft">Se calcula en la app al salir</span> : formatClp(s.total_clp)}</Td>
                <Td className="whitespace-nowrap">{formatClp(s.paid_clp)}</Td>
                <Td className="whitespace-nowrap">{formatClp(s.balance_clp)}</Td>
                <Td>
                  {s.entry_user?.display_name ?? "—"}
                  <span className="block text-xs text-ink-soft">{s.entry_device?.name ?? ""}</span>
                </Td>
              </tr>
            );
          })}
        </Table>
      )}
      {!problem && <Pagination page={filters.page} total={data.total} pageSize={PAGE_SIZE} href={href} />}
    </>
  );
}
