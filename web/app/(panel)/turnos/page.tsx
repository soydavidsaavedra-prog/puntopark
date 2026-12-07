import type { Metadata } from "next";
import Link from "next/link";
import { PeriodFilter } from "@/components/PeriodFilter";
import { Badge, EmptyState, FilterBar, ModuleHeader, Notice, Pagination, ProblemNotice, SelectFilter, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { oneOf, pageOf, PAGE_SIZE, withParams } from "@/lib/filters";
import { formatClp, formatDateTime } from "@/lib/format";
import { shiftStatus } from "@/lib/labels";
import { isFiltered, periodParams, readPeriod } from "@/lib/period";
import { listShifts, paymentsForShifts, shiftCashSummary, type ShiftCashSummaryRow } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";

export const metadata: Metadata = { title: "Turnos y caja" };

const SHIFT_STATUS = ["todos", "OPEN", "CLOSED"] as const;
const DATE_FIELD = ["apertura", "cierre"] as const;

export default async function Shifts({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const { module, scope } = await requireModule("turnos");
  const params = await searchParams;
  const page = pageOf(params);
  const status = oneOf(params, "estado", SHIFT_STATUS);
  const dateField = oneOf(params, "fecha", DATE_FIELD);
  const period = readPeriod(params);
  const keep = { estado: status, fecha: dateField === "apertura" ? undefined : dateField };
  const supabase = await createClient();
  const { data, problem } = await listShifts(supabase, page, status, {
    field: dateField === "cierre" ? "closed_at" : "opened_at",
    from: period.from,
    to: period.to,
  });
  const ids = data.rows.map((s) => s.id);
  const [sumResult, summary] = await Promise.all([
    // Los cobros por caja solo son completos si se ven todos los pagos (dueño).
    scope === "completo" ? paymentsForShifts(supabase, ids) : null,
    // Arqueo del servidor (P19): lo confirmado aparte de lo pendiente y lo rechazado.
    shiftCashSummary(supabase, ids),
  ]);
  // Con error no se muestra la columna: un $0 falso es peor que no tener la cifra.
  const sums = sumResult && !sumResult.problem ? sumResult.data : null;
  const server = summary.available && !summary.problem ? summary.data : null;

  return (
    <>
      <ModuleHeader module={module} scope={scope} />
      {scope === "limitado" && (
        <div className="mb-4">
          <Notice tone="warn">Estás viendo solo las cajas que tú enviaste desde tu teléfono.</Notice>
        </div>
      )}
      <FilterBar>
        <SelectFilter
          name="estado"
          label="Estado"
          value={status}
          options={[
            { value: "todos", label: "Todas" },
            { value: "OPEN", label: "Abiertas" },
            { value: "CLOSED", label: "Cerradas" },
          ]}
        />
        <SelectFilter
          name="fecha"
          label="Filtrar por"
          value={dateField}
          options={[
            { value: "apertura", label: "Fecha de apertura" },
            { value: "cierre", label: "Fecha de cierre" },
          ]}
        />
        <PeriodFilter period={period} base="/turnos" keep={keep} field={dateField === "cierre" ? "fecha de cierre" : "fecha de apertura"} />
      </FilterBar>
      {problem && <ProblemNotice problem={problem} />}
      {sumResult?.problem && <ProblemNotice problem={sumResult.problem} />}
      {summary.problem && <ProblemNotice problem={summary.problem} />}
      {!problem && data.rows.length === 0 && (
        <EmptyState>
          No hay cajas con estos filtros{isFiltered(period) ? ` en el periodo ${period.label}` : ""}.
          {dateField === "cierre" && " Las cajas abiertas no tienen fecha de cierre."}
        </EmptyState>
      )}
      {data.rows.length > 0 && (
        <Table
          head={["Teléfono", "Estado", "Apertura", "Fondo inicial", ...(sums ? ["Cobros vigentes"] : []), "Cierre", "Esperado (teléfono)", "Contado", "Diferencia (teléfono)", ...(server ? ["Efectivo confirmado", "Sin confirmar"] : [])]}
          caption="Cajas"
        >
          {data.rows.map((s) => {
            const st = shiftStatus(s.status);
            const paid = sums?.get(s.id);
            const diff = s.difference_clp;
            return (
              <tr key={s.id}>
                <Td>
                  {s.device?.name ?? "—"}
                  <Link href={`/turnos/${s.id}`} className="mt-1 block text-xs text-brand underline">
                    {s.status === "CLOSED" ? "Reporte de cierre" : "Reporte parcial"}
                  </Link>
                </Td>
                <Td>
                  <Badge tone={st.tone}>{st.text}</Badge>
                </Td>
                <Td>
                  <span className="whitespace-nowrap">{formatDateTime(s.opened_at)}</span>
                  <span className="block text-xs text-ink-soft">{s.opener?.display_name}</span>
                </Td>
                <Td className="whitespace-nowrap">{formatClp(s.opening_float_clp)}</Td>
                {sums && (
                  <Td className="whitespace-nowrap">
                    {paid ? formatClp(paid.total) : formatClp(0)}
                    <span className="block text-xs text-ink-soft">{paid?.count ?? 0} pagos</span>
                  </Td>
                )}
                <Td>
                  <span className="whitespace-nowrap">{formatDateTime(s.closed_at)}</span>
                  <span className="block text-xs text-ink-soft">{s.closer?.display_name}</span>
                  {s.close_note && <span className="block max-w-48 text-xs text-ink-soft">{s.close_note}</span>}
                </Td>
                <Td className="whitespace-nowrap">{formatClp(s.expected_cash_clp)}</Td>
                <Td className="whitespace-nowrap">{formatClp(s.declared_cash_clp)}</Td>
                <Td className={`whitespace-nowrap font-medium ${diff ? (diff < 0 ? "text-bad" : "text-warn") : ""}`}>{formatClp(diff)}</Td>
                {server && <ServerArqueo row={server[s.id]} />}
              </tr>
            );
          })}
        </Table>
      )}
      {!problem && (
        <Pagination page={page} total={data.total} pageSize={PAGE_SIZE} href={(n) => withParams("/turnos", { ...keep, ...periodParams(period), pagina: n > 1 ? n : undefined })} />
      )}
      <p className="mt-3 text-xs text-ink-soft">
        Esperado, contado y diferencia «(teléfono)» son los que calculó la app al cerrar y no cambian.
        {server &&
          " «Efectivo confirmado» lo calcula el servidor ahora: fondo, cobros en efectivo, ingresos y ajustes menos los retiros y gastos con salida confirmada. «Al cierre» es la misma cuenta cuando llegó el cierre; si después se revisó o confirmó algo, se indica. Lo que está en revisión, autorizado sin ejecutar o no aprobado se muestra aparte y no cambia el efectivo confirmado."}{" "}
        Una caja abierta en el teléfono aparece aquí cuando el teléfono la envía.
      </p>
    </>
  );
}

/** Efectivo confirmado según el servidor y, aparte, lo que no cuenta todavía (o no contará). */
function ServerArqueo({ row }: { row: ShiftCashSummaryRow | undefined }) {
  if (!row) {
    return (
      <>
        <Td>—</Td>
        <Td>—</Td>
      </>
    );
  }
  const diff = row.difference_vs_confirmed_clp;
  const open = row.pending_review_clp + row.approved_pending_execution_clp;
  return (
    <>
      <Td className="whitespace-nowrap">
        <span className="font-medium">{formatClp(row.expected_confirmed_clp)}</span>
        {diff !== null && (
          <span className={`block text-xs ${diff ? (diff < 0 ? "text-bad" : "text-warn") : "text-ink-soft"}`}>Diferencia {formatClp(diff)}</span>
        )}
        {/* El cierre histórico, aparte de lo que se revisó o ejecutó después. */}
        {row.expected_confirmed_at_close_clp !== null && (
          <span className="block text-xs text-ink-soft">Al cierre {formatClp(row.expected_confirmed_at_close_clp)}</span>
        )}
        {row.changes_after_close > 0 && (
          <span className="block text-xs text-warn">
            {row.changes_after_close === 1 ? "1 revisión o ejecución" : `${row.changes_after_close} revisiones o ejecuciones`} después del cierre
          </span>
        )}
      </Td>
      <Td className="whitespace-nowrap text-xs">
        {open === 0 && row.rejected_clp === 0 && <span className="text-ink-soft">Nada</span>}
        {row.pending_review_clp > 0 && <span className="block">En revisión {formatClp(row.pending_review_clp)}</span>}
        {row.approved_pending_execution_clp > 0 && <span className="block">Autorizado sin ejecutar {formatClp(row.approved_pending_execution_clp)}</span>}
        {row.rejected_clp > 0 && <span className="block text-bad">No aprobado {formatClp(row.rejected_clp)}</span>}
      </Td>
    </>
  );
}
