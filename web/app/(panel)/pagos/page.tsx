import type { Metadata } from "next";
import { PeriodFilter } from "@/components/PeriodFilter";
import { randomUUID } from "node:crypto";
import { ConfirmAction } from "@/components/ConfirmAction";
import { Badge, EmptyState, FilterBar, ModuleHeader, Notice, Pagination, ProblemNotice, SelectFilter, Table, Tabs, Td } from "@/components/ui";
import { requireModule, type Staff } from "@/lib/auth";
import { mayAuthorizeRetry, mayConfirmExecution, mayReviewMovement } from "@/lib/decisions";
import { oneOf, pageOf, PAGE_SIZE, withParams } from "@/lib/filters";
import { isFiltered, periodParams, readPeriod, type Period } from "@/lib/period";
import { formatClp, formatDateTime } from "@/lib/format";
import { authorizationStatus, cashMovement, methodKind, movementReview, moveState, paymentStatus, reconciliation, verification } from "@/lib/labels";
import {
  listCashMovements,
  listMovementReviews,
  listMovementStates,
  listPayments,
  listReconciliations,
  listRetryAuthorizations,
  listVoids,
  type CashMovementRow,
  type MovementReviewRow,
  type MovementStateRow,
  type PaymentRow,
  type ReconciliationRow,
  type RetryRow,
} from "@/lib/queries";
import { authorizeRetry, confirmExecution, reviewMovement } from "./actions";
import { createClient } from "@/lib/supabase/server";

export const metadata: Metadata = { title: "Pagos y movimientos" };

const VIEWS = ["pagos", "anulaciones", "movimientos"] as const;
const PAYMENT_STATUS = ["todos", "CONFIRMED", "VOIDED"] as const;

export default async function Payments({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const staff = await requireModule("pagos");
  const { module, scope } = staff;
  const params = await searchParams;
  const view = oneOf(params, "vista", VIEWS);
  const supabase = await createClient();
  const tabs = [
    { key: "pagos", label: "Pagos", href: "/pagos" },
    { key: "anulaciones", label: "Anulaciones de pagos", href: "/pagos?vista=anulaciones" },
    { key: "movimientos", label: "Movimientos de caja", href: "/pagos?vista=movimientos" },
  ];

  return (
    <>
      <ModuleHeader module={module} scope={scope} />
      <Tabs items={tabs} current={view} />
      {scope === "limitado" && (
        <div className="mb-4">
          <Notice tone="warn">Estás viendo solo los registros que tú enviaste desde tu teléfono. Las sumas de esta lista no son el total del negocio.</Notice>
        </div>
      )}
      {view === "pagos" && <PaymentList supabase={supabase} params={params} staff={staff} />}
      {view === "anulaciones" && <VoidList supabase={supabase} params={params} />}
      {view === "movimientos" && <MovementList supabase={supabase} params={params} staff={staff} />}
    </>
  );
}

type Supabase = Awaited<ReturnType<typeof createClient>>;

async function PaymentList({ supabase, params, staff }: { supabase: Supabase; params: Record<string, string | string[] | undefined>; staff: Staff }) {
  const page = pageOf(params);
  const status = oneOf(params, "estado", PAYMENT_STATUS);
  const period = readPeriod(params);
  const keep = { vista: "pagos", estado: status };
  const { data, problem } = await listPayments(supabase, page, status, { field: "paid_at", from: period.from, to: period.to });
  const electronic = data.rows.filter((p) => p.verification === "DECLARED_UNVERIFIED").map((p) => p.id);
  const [recon, retries] = await Promise.all([listReconciliations(supabase, electronic), listRetryAuthorizations(supabase, electronic)]);
  return (
    <>
      <FilterBar>
        <input type="hidden" name="vista" value="pagos" />
        <SelectFilter
          name="estado"
          label="Estado"
          value={status}
          options={[
            { value: "todos", label: "Todos" },
            { value: "CONFIRMED", label: "Vigentes" },
            { value: "VOIDED", label: "Anulados" },
          ]}
        />
        <PeriodFilter period={period} base="/pagos" keep={keep} field="fecha de pago" />
      </FilterBar>
      {problem && <ProblemNotice problem={problem} />}
      {recon.problem && <ProblemNotice problem={recon.problem} />}
      {retries.problem && <ProblemNotice problem={retries.problem} />}
      {!problem && data.rows.length === 0 && <EmptyState>No hay pagos con estos filtros{inPeriod(period)}.</EmptyState>}
      {data.rows.length > 0 && (
        <Table head={["Fecha", "Patente", "Monto", "Método", "Verificación", "Estado", "Registró"]} caption="Pagos">
          {data.rows.map((p) => {
            const v = verification(p.verification);
            const st = paymentStatus(p.status);
            return (
              <tr key={p.id}>
                <Td className="whitespace-nowrap">{formatDateTime(p.paid_at)}</Td>
                <Td>
                  <span className="font-mono font-semibold">{p.stay?.plate ?? "—"}</span>
                  <span className="block text-xs text-ink-soft">{p.stay?.public_code}</span>
                </Td>
                <Td className="whitespace-nowrap font-medium">{formatClp(p.amount_clp)}</Td>
                <Td>
                  {p.method_name}
                  <span className="block text-xs text-ink-soft">{methodKind(p.method_kind).text}</span>
                  {p.reference && <span className="block text-xs text-ink-soft">Ref. {p.reference}</span>}
                </Td>
                <Td>
                  {recon.available && (recon.data[p.id] ?? []).length > 0 ? (
                    <Reconciliation payment={p} done={recon.data[p.id] ?? []} retry={retries.available ? retries.data[p.id] : undefined} retries={retries.available} staff={staff} />
                  ) : (
                    <Badge tone={v.tone}>{v.text}</Badge>
                  )}
                </Td>
                <Td>
                  <Badge tone={st.tone}>{st.text}</Badge>
                </Td>
                <Td>
                  {p.user?.display_name ?? "—"}
                  <span className="block text-xs text-ink-soft">{p.device?.name}</span>
                </Td>
              </tr>
            );
          })}
        </Table>
      )}
      {!problem && (
        <Pagination page={page} total={data.total} pageSize={PAGE_SIZE} href={(n) => withParams("/pagos", { ...keep, ...periodParams(period), pagina: n > 1 ? n : undefined })} />
      )}
    </>
  );
}

type Params = Record<string, string | string[] | undefined>;

function inPeriod(period: Period): string {
  return isFiltered(period) ? ` en el periodo ${period.label}` : "";
}

/** Filtro de fecha de una pestaña sin otros filtros. */
function DateOnlyFilter({ view, period, field }: { view: string; period: Period; field: string }) {
  return (
    <FilterBar>
      <input type="hidden" name="vista" value={view} />
      <PeriodFilter period={period} base={`/pagos?vista=${view}`} keep={{}} field={field} />
    </FilterBar>
  );
}

async function VoidList({ supabase, params }: { supabase: Supabase; params: Params }) {
  const page = pageOf(params);
  const period = readPeriod(params);
  const { data, problem } = await listVoids(supabase, page, { field: "voided_at", from: period.from, to: period.to });
  return (
    <>
      <DateOnlyFilter view="anulaciones" period={period} field="fecha de anulación" />
      {problem && <ProblemNotice problem={problem} />}
      {!problem && data.rows.length === 0 && <EmptyState>No hay anulaciones de pagos{inPeriod(period)}.</EmptyState>}
      {data.rows.length > 0 && (
        <Table head={["Fecha", "Patente", "Monto", "Motivo", "Autorización", "Anuló"]} caption="Anulaciones de pagos">
          {data.rows.map((v) => {
            const a = authorizationStatus(v.authorization_status);
            return (
              <tr key={v.id}>
                <Td className="whitespace-nowrap">{formatDateTime(v.voided_at)}</Td>
                <Td className="font-mono font-semibold">{v.stay?.plate ?? "—"}</Td>
                <Td className="whitespace-nowrap">{formatClp(v.amount_clp)}</Td>
                <Td className="max-w-64">{v.reason}</Td>
                <Td>
                  <Badge tone={a.tone}>{a.text}</Badge>
                </Td>
                <Td>{v.user?.display_name ?? "—"}</Td>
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
          href={(n) => withParams("/pagos", { vista: "anulaciones", ...periodParams(period), pagina: n > 1 ? n : undefined })}
        />
      )}
    </>
  );
}

async function MovementList({ supabase, params, staff }: { supabase: Supabase; params: Params; staff: Staff }) {
  const page = pageOf(params);
  const period = readPeriod(params);
  const { data: pageData, problem } = await listCashMovements(supabase, page, { field: "moved_at", from: period.from, to: period.to });
  const filter = <DateOnlyFilter view="movimientos" period={period} field="fecha del movimiento" />;
  if (problem) {
    return (
      <>
        {filter}
        <ProblemNotice problem={problem} />
      </>
    );
  }
  const data = pageData.rows;
  if (data.length === 0) {
    return (
      <>
        {filter}
        <EmptyState>No hay movimientos de caja{inPeriod(period)}.</EmptyState>
      </>
    );
  }
  const [rev, states] = await Promise.all([listMovementReviews(supabase, data), listMovementStates(supabase, data.map((m) => m.shift_id))]);
  const flagged = new Set(rev.data.flagged);
  return (
    <>
      {filter}
      {rev.problem && <ProblemNotice problem={rev.problem} />}
      {states.problem && <ProblemNotice problem={states.problem} />}
      {rev.available && !states.available && (
        <div className="mb-4">
          <Notice tone="info">El servidor aún no distingue un retiro aprobado de uno ejecutado: se muestra solo la revisión.</Notice>
        </div>
      )}
      {!rev.available && (
        <div className="mb-4">
          <Notice tone="info">La revisión de retiros y gastos aún no está activa en el servidor.</Notice>
        </div>
      )}
      <Table head={["Fecha", "Tipo", "Monto", "Motivo", "Registró", "Estado y revisión"]} caption="Movimientos de caja">
        {data.map((m) => {
          const t = cashMovement(m.type);
          return (
            <tr key={m.id}>
              <Td className="whitespace-nowrap">{formatDateTime(m.moved_at)}</Td>
              <Td>
                <Badge tone={t.tone}>{t.text}</Badge>
              </Td>
              <Td className="whitespace-nowrap">{formatClp(m.amount_clp)}</Td>
              <Td className="max-w-64">{m.reason}</Td>
              <Td>{m.user?.display_name ?? "—"}</Td>
              <Td>
                <MovementReview
                  movement={m}
                  flagged={flagged.has(m.operation_id)}
                  review={rev.data.reviews[m.id]}
                  state={states.available ? states.data[m.id] : undefined}
                  staff={staff}
                />
              </Td>
            </tr>
          );
        })}
      </Table>
      <Pagination
        page={page}
        total={pageData.total}
        pageSize={PAGE_SIZE}
        href={(n) => withParams("/pagos", { vista: "movimientos", ...periodParams(period), pagina: n > 1 ? n : undefined })}
      />
      <p className="mt-2 text-xs text-ink-soft">
        Un retiro o gasto cuenta en el efectivo confirmado solo cuando se confirma que el dinero salió, también si lo
        registró la supervisora o el dueño; el de un empleado, además, debe aprobarse antes. Uno no aprobado queda registrado con su monto y motivo, sin descuento automático. Resolver su incidencia no lo aprueba.
      </p>
    </>
  );
}

function MovementReview({
  movement,
  flagged,
  review,
  state,
  staff,
}: {
  movement: CashMovementRow;
  flagged: boolean;
  review: MovementReviewRow | undefined;
  /** Estado según el servidor (P19); sin P19, undefined. */
  state: MovementStateRow | undefined;
  staff: Staff;
}) {
  if (review) {
    const r = state ? moveState(state.state) : movementReview(review.decision);
    return (
      <>
        <Badge tone={r.tone}>{r.text}</Badge>
        <span className="mt-1 block text-xs text-ink-soft">
          {movementReview(review.decision).text} por {review.reviewer?.display_name ?? "—"}, {formatDateTime(review.reviewed_at)}
        </span>
        <span className="block max-w-48 text-xs text-ink-soft">Motivo: {review.note}</span>
        {state && <Execution movement={movement} state={state} staff={staff} />}
      </>
    );
  }
  // Sin revisión: un movimiento del personal también espera que se confirme la salida.
  if (state && state.state !== "PENDING_REVIEW") {
    const r = moveState(state.state);
    return (
      <>
        <Badge tone={r.tone}>{r.text}</Badge>
        <Execution movement={movement} state={state} staff={staff} />
      </>
    );
  }
  // Sin P19 se sabe por la incidencia; con P19, por el estado del servidor.
  const pending = flagged || state?.state === "PENDING_REVIEW";
  if (!pending) return <span className="text-xs text-ink-soft">—</span>;
  const can = mayReviewMovement(staff.role, staff.userId, movement, { flagged: pending, reviewed: false });
  const label = cashMovement(movement.type).text.toLowerCase();
  return (
    <>
      <Badge tone="warn">En revisión</Badge>
      {can.ok ? (
        <div className="mt-1 flex flex-wrap gap-1">
          {(["APPROVED", "REJECTED"] as const).map((decision) => (
            <ConfirmAction
              key={decision}
              action={reviewMovement}
              fields={{ id: randomUUID(), movement: movement.id, decision }}
              trigger={decision === "APPROVED" ? "Aprobar" : "No aprobar"}
              title={decision === "APPROVED" ? `Aprobar ${label}` : `No aprobar ${label}`}
              description={
                decision === "APPROVED"
                  ? "Queda registrado con tu nombre. Aprobar no confirma que el dinero salió: eso se confirma aparte. No resuelve la incidencia."
                  : "Queda registrado con tu nombre, con el monto y el motivo. No descuenta nada al empleado ni resuelve la incidencia."
              }
              confirm={decision === "APPROVED" ? "Aprobar" : "No aprobar"}
              danger={decision === "REJECTED"}
              note={{ label: "Motivo", required: true, maxLength: 500 }}
            />
          ))}
        </div>
      ) : (
        <span className="mt-1 block text-xs text-ink-soft">{can.reason}</span>
      )}
    </>
  );
}

function Reconciliation({
  payment,
  done,
  retry,
  retries,
  staff,
}: {
  payment: PaymentRow;
  done: ReconciliationRow[];
  retry: RetryRow | undefined;
  /** Si el servidor tiene P19 (nuevo intento de cobro). */
  retries: boolean;
  staff: Staff;
}) {
  if (payment.verification !== "DECLARED_UNVERIFIED") return <span className="text-xs text-ink-soft">—</span>;
  const notReceived = done.some((d) => d.result === "NOT_RECEIVED") && !done.some((d) => d.result === "RECEIVED");
  const retryCan = retries && notReceived ? mayAuthorizeRetry(staff.role, staff.userId, payment, done, Boolean(retry)) : null;
  return (
    <>
      {done.map((d) => {
        const r = reconciliation(d.result);
        return (
          <span key={d.result} className="mb-1 block">
            <Badge tone={r.tone}>{r.text}</Badge>
            <span className="block text-xs text-ink-soft">
              {d.reconciler?.display_name ?? "—"}, {formatDateTime(d.reconciled_at)}
            </span>
          </span>
        );
      })}
      {notReceived && retries && (
        <span className="mt-1 block max-w-48 text-xs text-ink-soft">
          {retry
            ? `Nuevo cobro habilitado por ${retry.authorizer?.display_name ?? "—"}, ${formatDateTime(retry.authorized_at)}: ${retry.note}`
            : "No se cobra de nuevo al cliente salvo que se habilite un nuevo intento."}
        </span>
      )}
      {retryCan?.ok && (
        <div className="mt-1">
          <ConfirmAction
            action={authorizeRetry}
            fields={{ id: randomUUID(), payment: payment.id }}
            trigger="Habilitar nuevo cobro"
            title="Habilitar un nuevo intento de cobro"
            description="El teléfono podrá cobrar esta estadía una sola vez más. El pago original se conserva y la incidencia no se resuelve. Queda registrado con tu nombre."
            confirm="Habilitar"
            danger
            note={{ label: "Motivo", required: true, maxLength: 500 }}
          />
        </div>
      )}
    </>
  );
}

/** La salida confirmada, o el botón para confirmarla si está autorizada y sin ejecutar (P19). */
function Execution({ movement, state, staff }: { movement: CashMovementRow; state: MovementStateRow; staff: Staff }) {
  if (state.executed_at) {
    return (
      <span className="block max-w-48 text-xs text-ink-soft">
        Salida confirmada {formatDateTime(state.executed_at)}: {state.execution_note}
      </span>
    );
  }
  if (state.state !== "APPROVED_PENDING_EXECUTION") return null;
  const exec = mayConfirmExecution(staff.role, staff.userId, movement, state.state);
  if (!exec.ok) return <span className="mt-1 block text-xs text-ink-soft">{exec.reason}</span>;
  const label = cashMovement(movement.type).text.toLowerCase();
  return (
    <div className="mt-1">
      <ConfirmAction
        action={confirmExecution}
        fields={{ id: randomUUID(), movement: movement.id }}
        trigger="Confirmar ejecución"
        title={`Confirmar que salió el dinero: ${label}`}
        description={`Confirma que ${formatClp(movement.amount_clp)} salieron de la caja. Desde ahora cuenta en el efectivo confirmado. Queda registrado con tu nombre.`}
        confirm="Confirmar"
        note={{ label: "Cómo se comprobó", required: true, maxLength: 500 }}
      />
    </div>
  );
}
