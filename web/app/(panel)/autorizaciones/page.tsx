import type { Metadata } from "next";
import { ConfirmAction } from "@/components/ConfirmAction";
import { PeriodFilter } from "@/components/PeriodFilter";
import { Badge, Card, EmptyState, FilterBar, ModuleHeader, Notice, Pagination, ProblemNotice, SelectFilter, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { mayDecide, requestDetail, showsDeadline } from "@/lib/decisions";
import { oneOf, PAGE_SIZE, pageOf, withParams } from "@/lib/filters";
import { formatClp, formatDateTime } from "@/lib/format";
import { REQUEST_TYPES, requestStatus, requestType } from "@/lib/labels";
import { isFiltered, periodParams, readPeriod } from "@/lib/period";
import { listAuthorizationRequests, listAuthorizationRules } from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";
import { decideRequest } from "./actions";

function Done({ children }: { children: React.ReactNode }) {
  return (
    <div role="status" className="mb-4">
      <Notice tone="ok">{children}</Notice>
    </div>
  );
}

export const metadata: Metadata = { title: "Solicitudes de autorización" };

// «cualquiera» y no «todos»: withParams quita «todos» de los enlaces y el valor por defecto es «Pendientes».
const STATUS = ["PENDING_AUTHORIZATION", "cualquiera", "AUTHORIZED", "APPLIED", "REJECTED", "EXPIRED", "CANCELLED"] as const;
const TYPES = ["todos", "STAY_VOID", "STAY_PLATE_CORRECTION", "PAYMENT_VOID", "EXIT_WITH_BALANCE"] as const;

export default async function Authorizations({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const { module, scope, role, userId } = await requireModule("autorizaciones");
  const params = await searchParams;
  const status = oneOf(params, "estado", STATUS);
  const type = oneOf(params, "tipo", TYPES);
  const period = readPeriod(params);
  const page = pageOf(params);
  const keep = { estado: status === "PENDING_AUTHORIZATION" ? undefined : status, tipo: type };
  const supabase = await createClient();
  const [requests, rules] = await Promise.all([
    listAuthorizationRequests(supabase, { status: status === "cualquiera" ? "todos" : status, type, from: period.from, to: period.to, page }),
    listAuthorizationRules(supabase),
  ]);
  const supervisorTypes = new Set(rules.data.filter((r) => r.supervisor_may_decide).map((r) => r.request_type));

  return (
    <>
      <ModuleHeader module={module} scope={scope} />
      {params.hecho === "AUTHORIZED" && <Done>Solicitud autorizada.</Done>}
      {params.hecho === "REJECTED" && <Done>Solicitud rechazada.</Done>}
      <Card title="Quién decide cada tipo" className="mb-4">
        {rules.problem ? (
          <ProblemNotice problem={rules.problem} />
        ) : (
          <ul className="grid gap-1 text-sm sm:grid-cols-2">
            {REQUEST_TYPES.map((t) => (
              <li key={t} className="flex items-center justify-between gap-2">
                <span>{requestType(t).text}</span>
                {supervisorTypes.has(t) ? <Badge tone="ok">Dueño o supervisora</Badge> : <Badge>Solo el dueño</Badge>}
              </li>
            ))}
          </ul>
        )}
        <p className="mt-2 text-xs text-ink-soft">La supervisora no decide sus propias solicitudes; el dueño decide todas. Lo comprueba el servidor en cada decisión.</p>
      </Card>

      <FilterBar>
        <SelectFilter
          name="estado"
          label="Estado"
          value={status}
          options={[
            { value: "PENDING_AUTHORIZATION", label: "Pendientes" },
            { value: "cualquiera", label: "Todas" },
            { value: "AUTHORIZED", label: "Autorizadas, sin aplicar" },
            { value: "APPLIED", label: "Aplicadas en el teléfono" },
            { value: "REJECTED", label: "Rechazadas" },
            { value: "EXPIRED", label: "Vencidas" },
            { value: "CANCELLED", label: "Canceladas" },
          ]}
        />
        <SelectFilter
          name="tipo"
          label="Tipo"
          value={type}
          options={TYPES.map((t) => ({ value: t, label: t === "todos" ? "Todos" : requestType(t).text }))}
        />
        <PeriodFilter period={period} base="/autorizaciones" keep={keep} field="fecha de solicitud" />
      </FilterBar>
      {!requests.effective && (
        <div className="mb-4">
          <Notice tone="warn">
            El servidor aún no tiene la propuesta P21: se muestra el estado guardado. «Vencida» y «Aplicada en el teléfono» no se calculan y los teléfonos no
            pueden aplicar autorizaciones.
          </Notice>
        </div>
      )}

      {requests.problem && <ProblemNotice problem={requests.problem} />}
      {!requests.problem && requests.data.rows.length === 0 && (
        <EmptyState>
          No hay solicitudes {status === "PENDING_AUTHORIZATION" ? "pendientes" : "con estos filtros"}
          {isFiltered(period) ? ` en el periodo ${period.label}` : ""}.
        </EmptyState>
      )}
      {requests.data.rows.length > 0 && (
        <>
          <Table head={["Fecha", "Tipo", "Sobre", "Motivo", "Pidió", "Estado", "Acción"]} caption="Solicitudes">
            {requests.data.rows.map((r) => {
              const st = requestStatus(r.status);
              const can = mayDecide(role, userId, r, supervisorTypes);
              return (
                <tr key={r.id}>
                  <Td className="whitespace-nowrap">{formatDateTime(r.requested_at)}</Td>
                  <Td>{requestType(r.request_type).text}</Td>
                  <Td>
                    {r.stay && <span className="block font-mono font-semibold">{r.stay.plate}</span>}
                    {r.payment && (
                      <span className="block text-xs text-ink-soft">
                        Pago {formatClp(r.payment.amount_clp)} · {r.payment.method_name}
                      </span>
                    )}
                  </Td>
                  <Td className="max-w-64">
                    {r.reason}
                    {requestDetail(r.request_type, r.payload) && (
                      <span className="mt-1 block text-xs font-semibold">{requestDetail(r.request_type, r.payload)}</span>
                    )}
                  </Td>
                  <Td>{r.requester?.display_name ?? "—"}</Td>
                  <Td>
                    <Badge tone={st.tone}>{st.text}</Badge>
                    {r.decider && (
                      <span className="mt-1 block text-xs text-ink-soft">
                        {r.decider.display_name}, {formatDateTime(r.decided_at)}
                      </span>
                    )}
                    {r.decision_note && <span className="block max-w-48 text-xs text-ink-soft">{r.decision_note}</span>}
                    {r.applied_at && <span className="block text-xs text-ink-soft">Aplicada {formatDateTime(r.applied_at)}</span>}
                    {showsDeadline(r.status, r.expires_at) && (
                      <span className="block text-xs text-ink-soft">Vence {formatDateTime(r.expires_at)}</span>
                    )}
                  </Td>
                  <Td>
                    {can.ok ? (
                      <div className="flex flex-wrap gap-2">
                        <ConfirmAction
                          action={decideRequest}
                          fields={{ id: r.id, decision: "AUTHORIZED" }}
                          trigger="Autorizar"
                          title={`Autorizar: ${requestType(r.request_type).text}`}
                          description="Queda registrado con tu nombre y la hora. No se puede deshacer desde el panel."
                          confirm="Autorizar"
                          note={{ label: "Nota (opcional)", required: false, maxLength: 500 }}
                        />
                        <ConfirmAction
                          action={decideRequest}
                          fields={{ id: r.id, decision: "REJECTED" }}
                          trigger="Rechazar"
                          title={`Rechazar: ${requestType(r.request_type).text}`}
                          description="Queda registrado con tu nombre y la hora. No se puede deshacer desde el panel."
                          confirm="Rechazar"
                          danger
                          note={{ label: "Motivo del rechazo (opcional)", required: false, maxLength: 500 }}
                        />
                      </div>
                    ) : (
                      <span className="text-xs text-ink-soft">{can.reason}</span>
                    )}
                  </Td>
                </tr>
              );
            })}
          </Table>
          <Pagination
            page={page}
            total={requests.data.total}
            pageSize={PAGE_SIZE}
            href={(n) => withParams("/autorizaciones", { ...keep, ...periodParams(period), pagina: n })}
          />
        </>
      )}
      <div className="mt-4">
        <Notice>
          Autorizar aquí solo registra la decisión. El teléfono que pidió la lee en su próxima sincronización y aplica la anulación o corrección una sola vez,
          con la caja abierta; entonces pasa a «Aplicada en el teléfono». Una pendiente vence a las 24 horas de pedirla y una autorizada que no se
          usa, a las 24 horas de autorizarla: vencida no se usa (hay que pedirla de nuevo) y no cierra la estadía ni toca el saldo.
        </Notice>
      </div>
    </>
  );
}
