import type { Metadata } from "next";
import { randomUUID } from "node:crypto";
import { ActionForm } from "@/components/ActionForm";
import { PeriodFilter } from "@/components/PeriodFilter";
import { Badge, Card, EmptyState, FilterBar, ModuleHeader, Notice, Pagination, ProblemNotice, SelectFilter, Table, Tabs, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { oneOf, pageOf, PAGE_SIZE, withParams } from "@/lib/filters";
import { formatClp, formatDateTime } from "@/lib/format";
import { formatDay, isFiltered, localDay, parseDay, periodParams, readPeriod } from "@/lib/period";
import {
  describeComponent, evaluationState, formatMetric, GOAL_METRICS, METRICS, parseEvaluationPeriod, PER_UNIT_METRICS, type Component,
} from "@/lib/performance";
import { ROLE_LABEL, type Role } from "@/lib/roles";
import {
  listBonusEvaluations, listBonusPlans, listProfiles, paymentOf, previewBonus,
  type BonusEvaluationRow, type BonusVersionRow,
} from "@/lib/queries";
import { createClient } from "@/lib/supabase/server";
import { calculateEvaluation, decideEvaluation, publishVersion, registerPayment, reviewEvaluation, savePlan } from "./actions";

export const metadata: Metadata = { title: "Bonificaciones" };

const VIEWS = ["evaluaciones", "planes", "calcular"] as const;
const STATUS = ["todos", "CALCULATED", "REVIEWED", "APPROVED", "REJECTED"] as const;
const STATUS_LABEL: Record<(typeof STATUS)[number], string> = {
  todos: "Todos", CALCULATED: "Calculados", REVIEWED: "Revisados", APPROVED: "Aprobados", REJECTED: "Rechazados",
};
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const input = "rounded-lg border border-line bg-white px-2 py-1.5 text-sm text-ink";
const fieldLabel = "flex flex-col gap-1 text-xs font-medium text-ink-soft";

type Params = Record<string, string | string[] | undefined>;
const str = (p: Params, k: string) => (typeof p[k] === "string" ? (p[k] as string) : "");

function roleLabel(role: string | null | undefined): string {
  return role && role in ROLE_LABEL ? ROLE_LABEL[role as Role] : (role ?? "—");
}

function periodText(start: string, end: string): string {
  return `${formatDay(localDay(new Date(start)))} al ${formatDay(localDay(new Date(new Date(end).getTime() - 1)))}`;
}

function VersionSummary({ v }: { v: BonusVersionRow }) {
  return (
    <div className="space-y-1 text-sm">
      <p>
        <strong>Versión {v.version}</strong> · monto base {formatClp(v.base_amount_clp)} · umbral {Math.round(Number(v.min_score) * 100)} % · tope{" "}
        {formatClp(v.max_amount_clp)} · mínimo {v.min_shifts} turnos
      </p>
      <ul className="list-disc pl-5 text-xs text-ink-soft">
        {(v.components as Component[]).map((c, i) => (
          <li key={i}>{describeComponent(c)}</li>
        ))}
      </ul>
      <p className="text-xs text-ink-soft">
        «{v.note}» — {v.creator?.display_name ?? "—"}, {formatDateTime(v.created_at)}
      </p>
    </div>
  );
}

/** Desglose del cálculo con la fórmula, igual para la vista previa y la evaluación guardada. */
function ResultDetail({ result }: { result: BonusEvaluationRow["result"] }) {
  return (
    <div className="space-y-2 text-sm">
      {!result.eligible && <Notice tone="warn">No elegible: {result.notEligibleReason}. El bono es $0.</Notice>}
      <Table head={["Componente", "Valor", "Meta", "Peso", "Cumplimiento", "Monto"]} caption="Desglose del cálculo">
        {result.components.map((c, i) => (
          <tr key={i}>
            <Td>{METRICS.find((m) => m.key === c.metric)?.label ?? c.metric}{c.kind === "PER_UNIT" && " (por unidad)"}</Td>
            <Td className="tabular-nums">{formatMetric(c.metric, c.value)}</Td>
            <Td className="tabular-nums">{c.kind === "GOAL" ? formatMetric(c.metric, c.goal) : `${formatClp(c.amountPerUnitClp)} c/u`}</Td>
            <Td>{c.weight ?? "—"}</Td>
            <Td>{c.kind === "GOAL" ? `${Math.round(Number(c.attainment) * 1000) / 10} %` : "—"}</Td>
            <Td className="tabular-nums">{c.kind === "PER_UNIT" ? formatClp(c.amountClp) : "—"}</Td>
          </tr>
        ))}
      </Table>
      <p>
        Puntaje {Math.round(result.score * 1000) / 10} % (umbral {Math.round(result.minScore * 100)} %) · parte por metas {formatClp(result.goalAmountClp)} · por unidad{" "}
        {formatClp(result.perUnitAmountClp)} · tope {formatClp(result.maxAmountClp)}
        {result.capped && " (se aplicó el tope)"} · <strong>total {formatClp(result.totalClp)}</strong>
      </p>
      <p className="text-xs text-ink-soft">{result.formula}</p>
    </div>
  );
}

export default async function Bonuses({ searchParams }: { searchParams: Promise<Params> }) {
  const { module, scope, role, userId } = await requireModule("bonos");
  const isOwner = role === "OWNER";
  const params = await searchParams;
  const views = isOwner ? VIEWS : (["evaluaciones", "planes"] as const);
  const view = oneOf(params, "vista", views);
  const supabase = await createClient();
  // Los planes se piden ya; cada vista los espera junto con lo suyo (sin consultas en cadena).
  const plansQuery = listBonusPlans(supabase);
  const tabs = (
    <Tabs
      current={view}
      items={[
        { key: "evaluaciones", label: "Evaluaciones", href: "/bonos" },
        { key: "planes", label: "Planes y reglas", href: "/bonos?vista=planes" },
        ...(isOwner ? [{ key: "calcular", label: "Calcular", href: "/bonos?vista=calcular" }] : []),
      ]}
    />
  );
  const header = (available: boolean) => (
    <>
      <ModuleHeader module={module} scope={scope} />
      {!available && (
        <Notice tone="warn">El servidor todavía no tiene bonificaciones (falta aplicar la propuesta P22). Nada de esta sección se guarda ni se calcula.</Notice>
      )}
      {tabs}
    </>
  );

  // ───────────── Planes ─────────────
  if (view === "planes") {
    const plans = await plansQuery;
    return (
      <>
        {header(plans.available)}
        {plans.problem && <ProblemNotice problem={plans.problem} />}
        {plans.available && plans.data.plans.length === 0 && <EmptyState>No hay planes. {isOwner ? "Crea el primero abajo." : "Los crea el dueño."}</EmptyState>}
        <div className="space-y-4">
          {plans.data.plans.map((p) => {
            const versions = plans.data.versions.filter((v) => v.plan_id === p.id);
            return (
              <Card key={p.id}>
                <div className="mb-2 flex flex-wrap items-center gap-2">
                  <h2 className="text-base font-semibold text-brand-dark">{p.name}</h2>
                  <Badge tone={p.active ? "ok" : "neutral"}>{p.active ? "Activo" : "Inactivo"}</Badge>
                  <span className="text-xs text-ink-soft">
                    Participan: {p.eligible_roles.map(roleLabel).join(" y ")} · último cambio {p.updater?.display_name ?? "—"}, {formatDateTime(p.updated_at)}
                  </span>
                </div>
                {versions.length === 0 ? (
                  <p className="text-sm text-ink-soft">Sin versiones publicadas: no se puede calcular con este plan.</p>
                ) : (
                  <div className="space-y-3">
                    <VersionSummary v={versions[0]!} />
                    {versions.length > 1 && (
                      <details className="text-sm">
                        <summary className="cursor-pointer text-brand">Versiones anteriores ({versions.length - 1})</summary>
                        <div className="mt-2 space-y-3">
                          {versions.slice(1).map((v) => (
                            <VersionSummary key={v.id} v={v} />
                          ))}
                        </div>
                      </details>
                    )}
                  </div>
                )}
                {isOwner && (
                  <div className="mt-3 grid gap-3 lg:grid-cols-2">
                    <details className="rounded-lg border border-line-soft p-3">
                      <summary className="cursor-pointer text-sm font-medium text-brand">Editar nombre, roles o estado</summary>
                      <PlanFields action={savePlan} id={p.id} name={p.name} roles={p.eligible_roles} active={p.active} submit="Guardar plan" />
                    </details>
                    <details className="rounded-lg border border-line-soft p-3 lg:col-span-2">
                      <summary className="cursor-pointer text-sm font-medium text-brand">Publicar una versión nueva</summary>
                      <VersionForm planId={p.id} />
                    </details>
                  </div>
                )}
              </Card>
            );
          })}
          {isOwner && plans.available && (
            <Card title="Nuevo plan">
              <PlanFields action={savePlan} id={randomUUID()} name="" roles={[]} active={null} submit="Crear plan" />
            </Card>
          )}
        </div>
      </>
    );
  }

  // ───────────── Calcular (solo dueño) ─────────────
  if (view === "calcular") {
    const versionId = UUID.test(str(params, "version")) ? str(params, "version") : null;
    const personId = UUID.test(str(params, "persona")) ? str(params, "persona") : null;
    const desde = parseDay(str(params, "desde"));
    const hasta = parseDay(str(params, "hasta"));
    const asked = Boolean(versionId || personId || desde || hasta);
    const period = asked ? parseEvaluationPeriod(desde, hasta) : null;
    // Planes, personas y vista previa no dependen unos de otros: se piden juntos.
    const [plans, profiles, preview] = await Promise.all([
      plansQuery,
      listProfiles(supabase),
      versionId && personId && period?.ok ? previewBonus(supabase, versionId, personId, period.value.from, period.value.to) : null,
    ]);
    const people = profiles.data.filter((p) => p.role !== "OWNER");
    const versionOptions = plans.data.plans.flatMap((p) =>
      plans.data.versions.filter((v) => v.plan_id === p.id).map((v) => ({ value: v.id, label: `${p.name} · v${v.version}${p.active ? "" : " (plan inactivo)"}` })),
    );
    return (
      <>
        {header(plans.available)}
        <p className="mb-3 max-w-3xl text-sm text-ink-soft">
          La vista previa es un estimado y no guarda nada. Guardar la evaluación solo es posible con el periodo terminado; queda «Calculada» y después hay que revisarla, decidirla y, si se paga, registrar el pago.
        </p>
        <form method="get" className="mb-4 flex flex-wrap items-end gap-3 rounded-xl border border-line-soft bg-white p-3 shadow-sm">
          <input type="hidden" name="vista" value="calcular" />
          <label className={fieldLabel}>
            Plan y versión
            <select name="version" defaultValue={versionId ?? ""} required className={input}>
              <option value="">Elegir…</option>
              {versionOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </label>
          <label className={fieldLabel}>
            Persona
            <select name="persona" defaultValue={personId ?? ""} required className={input}>
              <option value="">Elegir…</option>
              {people.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.display_name} ({roleLabel(p.role)}{p.active ? "" : ", inactiva"})
                </option>
              ))}
            </select>
          </label>
          <label className={fieldLabel}>
            Primer día
            <input type="date" name="desde" defaultValue={desde ?? ""} required className={input} />
          </label>
          <label className={fieldLabel}>
            Último día
            <input type="date" name="hasta" defaultValue={hasta ?? ""} required className={input} />
          </label>
          <button type="submit" className="rounded-lg bg-brand px-4 py-2 text-sm font-medium text-white hover:bg-brand-dark">
            Ver estimado
          </button>
        </form>
        {profiles.problem && <ProblemNotice problem={profiles.problem} />}
        {period && !period.ok && <Notice tone="warn">{period.error}</Notice>}
        {preview?.problem && <ProblemNotice problem={preview.problem} />}
        {preview?.data && period?.ok && (
          <Card title={`Estimado del ${periodText(period.value.from.toISOString(), period.value.to.toISOString())}`}>
            {preview.data.periodOpen && <Notice tone="info">El periodo aún no termina: es un estimado y todavía no se puede guardar.</Notice>}
            <ResultDetail result={preview.data.result} />
            {!preview.data.periodOpen && (
              <div className="mt-3">
                <ActionForm action={calculateEvaluation} submit="Guardar evaluación (Calculada)">
                  <input type="hidden" name="id" value={randomUUID()} />
                  <input type="hidden" name="version" value={versionId!} />
                  <input type="hidden" name="persona" value={personId!} />
                  <input type="hidden" name="desde" value={desde!} />
                  <input type="hidden" name="hasta" value={hasta!} />
                  <p className="text-xs text-ink-soft">Guarda las métricas y el resultado congelados con esta versión. Si ya existe una evaluación de este plan, persona y periodo, el servidor la rechaza.</p>
                </ActionForm>
              </div>
            )}
          </Card>
        )}
      </>
    );
  }

  // ───────────── Evaluaciones ─────────────
  const status = oneOf(params, "estado", STATUS);
  const period = readPeriod(params);
  const page = pageOf(params);
  const keep = { vista: undefined, estado: status === "todos" ? undefined : status };
  const [plans, evals] = await Promise.all([plansQuery, listBonusEvaluations(supabase, { status, from: period.from, to: period.to, page })]);
  const rows = evals.data.rows;
  return (
    <>
      {header(plans.available)}
      <FilterBar>
        <SelectFilter name="estado" label="Estado" value={status} options={STATUS.map((s) => ({ value: s, label: STATUS_LABEL[s] }))} />
        <PeriodFilter period={period} base="/bonos" keep={keep} field="inicio del periodo evaluado" />
      </FilterBar>
      {evals.problem && <ProblemNotice problem={evals.problem} />}
      {evals.available && !evals.problem && rows.length === 0 && (
        <EmptyState>
          No hay evaluaciones{status === "todos" ? "" : " con ese estado"}
          {isFiltered(period) ? ` en el periodo ${period.label}` : ""}.
        </EmptyState>
      )}
      {rows.length > 0 && (
        <Table head={["Persona", "Plan", "Periodo", "Estimado", "Final", "Estado", "Detalle y acciones"]} caption="Evaluaciones de bono">
          {rows.map((e) => {
            const pay = paymentOf(e);
            const st = evaluationState(e.status, Boolean(pay));
            const own = e.employee_id === userId;
            const mayReview = e.status === "CALCULATED" && !own && (isOwner || (role === "SUPERVISOR" && e.employee?.role === "EMPLOYEE"));
            return (
              <tr key={e.id}>
                <Td>
                  {e.employee?.display_name ?? "—"}
                  <span className="block text-xs text-ink-soft">{roleLabel(e.employee?.role)}</span>
                </Td>
                <Td>
                  {e.plan?.name ?? "—"} · v{e.version?.version ?? "?"}
                </Td>
                <Td className="whitespace-nowrap">{periodText(e.period_start, e.period_end)}</Td>
                <Td className="tabular-nums">{formatClp(e.estimated_clp)}</Td>
                <Td className="tabular-nums">{e.final_amount_clp === null ? "—" : formatClp(e.final_amount_clp)}</Td>
                <Td>
                  <Badge tone={st.tone}>{st.text}</Badge>
                  {pay && (
                    <span className="mt-1 block text-xs text-ink-soft">
                      {formatClp(pay.amount_clp)} el {formatDateTime(pay.paid_at)}
                      {pay.reference && ` · ${pay.reference}`}
                    </span>
                  )}
                </Td>
                <Td className="min-w-72">
                  <details>
                    <summary className="cursor-pointer text-sm text-brand">Ver</summary>
                    <div className="mt-2 space-y-3">
                      <ResultDetail result={e.result} />
                      <ul className="text-xs text-ink-soft">
                        <li>Calculada por {e.calculator?.display_name ?? "—"}, {formatDateTime(e.calculated_at)}</li>
                        {e.reviewed_at && <li>Revisada por {e.reviewer?.display_name ?? "—"}, {formatDateTime(e.reviewed_at)}: «{e.review_note}»</li>}
                        {e.decided_at && (
                          <li>
                            {e.status === "APPROVED" ? "Aprobada" : "Rechazada"} por {e.decider?.display_name ?? "—"}, {formatDateTime(e.decided_at)}
                            {e.decision_note && `: «${e.decision_note}»`}
                          </li>
                        )}
                      </ul>
                      {own && <p className="text-xs text-ink-soft">Es tu propia evaluación: no puedes revisarla ni decidirla.</p>}
                      {mayReview && (
                        <ActionForm action={reviewEvaluation} submit="Marcar revisada">
                          <input type="hidden" name="id" value={e.id} />
                          <label className={fieldLabel}>
                            Revisión (qué comprobaste)
                            <textarea name="note" required minLength={3} maxLength={500} rows={2} className={input} />
                          </label>
                        </ActionForm>
                      )}
                      {isOwner && !own && (e.status === "CALCULATED" || e.status === "REVIEWED") && (
                        <ActionForm action={decideEvaluation} submit="Registrar decisión">
                          <input type="hidden" name="id" value={e.id} />
                          <input type="hidden" name="estimado" value={e.estimated_clp} />
                          <fieldset className="flex flex-wrap gap-3 text-sm">
                            <legend className="text-xs font-medium text-ink-soft">Decisión</legend>
                            <label>
                              <input type="radio" name="decision" value="APPROVED" required disabled={e.status !== "REVIEWED"} /> Aprobar
                              {e.status !== "REVIEWED" && <span className="text-xs text-ink-soft"> (primero revisar)</span>}
                            </label>
                            <label>
                              <input type="radio" name="decision" value="REJECTED" required /> Rechazar
                            </label>
                          </fieldset>
                          <label className={fieldLabel}>
                            Monto final a aprobar (estimado {formatClp(e.estimated_clp)})
                            <input name="final" inputMode="numeric" placeholder="Escríbelo; no se completa solo" className={input} />
                          </label>
                          <label className={fieldLabel}>
                            Nota (obligatoria al rechazar o si el monto cambia)
                            <textarea name="note" maxLength={500} rows={2} className={input} />
                          </label>
                        </ActionForm>
                      )}
                      {isOwner && e.status === "APPROVED" && !pay && (e.final_amount_clp ?? 0) > 0 && (
                        <ActionForm action={registerPayment} submit="Registrar pago">
                          <input type="hidden" name="id" value={randomUUID()} />
                          <input type="hidden" name="evaluationId" value={e.id} />
                          <p className="text-xs text-ink-soft">Registra que ya pagaste {formatClp(e.final_amount_clp)}. No crea movimientos en la caja.</p>
                          <div className="flex flex-wrap gap-2">
                            <label className={fieldLabel}>
                              Día del pago
                              <input type="date" name="fechaPago" required className={input} />
                            </label>
                            <label className={fieldLabel}>
                              Hora (opcional)
                              <input type="time" name="horaPago" className={input} />
                            </label>
                          </div>
                          <label className={fieldLabel}>
                            Referencia (transferencia, recibo)
                            <input name="reference" maxLength={120} className={input} />
                          </label>
                          <label className={fieldLabel}>
                            Nota
                            <input name="note" maxLength={500} className={input} />
                          </label>
                        </ActionForm>
                      )}
                    </div>
                  </details>
                </Td>
              </tr>
            );
          })}
        </Table>
      )}
      {evals.available && !evals.problem && (
        <Pagination
          page={page}
          total={evals.data.total}
          pageSize={PAGE_SIZE}
          href={(n) => withParams("/bonos", { ...keep, ...periodParams(period), pagina: n > 1 ? n : undefined })}
        />
      )}
    </>
  );
}

function PlanFields({
  action, id, name, roles, active, submit,
}: {
  action: typeof savePlan; id: string; name: string; roles: string[]; active: boolean | null; submit: string;
}) {
  return (
    <ActionForm action={action} submit={submit} className="mt-2">
      <input type="hidden" name="id" value={id} />
      <label className={fieldLabel}>
        Nombre del plan
        <input name="name" defaultValue={name} required minLength={3} maxLength={80} className={input} />
      </label>
      <fieldset className="flex flex-wrap gap-3 text-sm">
        <legend className="text-xs font-medium text-ink-soft">Quién participa</legend>
        {(["EMPLOYEE", "SUPERVISOR"] as const).map((r) => (
          <label key={r}>
            <input type="checkbox" name="roles" value={r} defaultChecked={roles.includes(r)} /> {ROLE_LABEL[r]}
          </label>
        ))}
      </fieldset>
      <fieldset className="flex flex-wrap gap-3 text-sm">
        <legend className="text-xs font-medium text-ink-soft">Estado</legend>
        <label>
          <input type="radio" name="active" value="true" required defaultChecked={active === true} /> Activo
        </label>
        <label>
          <input type="radio" name="active" value="false" required defaultChecked={active === false} /> Inactivo
        </label>
      </fieldset>
    </ActionForm>
  );
}

/** Una fila por métrica permitida; todo vacío: el dueño escribe cada valor. */
function VersionForm({ planId }: { planId: string }) {
  return (
    <ActionForm action={publishVersion} submit="Publicar versión" className="mt-2">
      <input type="hidden" name="id" value={randomUUID()} />
      <input type="hidden" name="planId" value={planId} />
      <p className="text-xs text-ink-soft">
        Fórmula: cumplimiento = valor ÷ meta (hasta el tope; en «menos es mejor», 100 % hasta el máximo aceptado y baja a 0 % al pasarse la tolerancia). Puntaje = promedio ponderado de
        cumplimientos (cada uno hasta 100 %). Parte por metas = monto base × puntaje si el puntaje llega al umbral. Por unidad = unidades × monto, con su tope. Bono = metas + por unidad,
        con el tope del plan. Las métricas informativas no se pueden usar y un plan no puede medir solo cobros.
      </p>
      <div className="overflow-x-auto">
        <table className="min-w-full text-sm">
          <thead>
            <tr className="text-left text-xs text-ink-soft">
              <th className="p-1">Métrica</th>
              <th className="p-1">Uso</th>
              <th className="p-1">Peso</th>
              <th className="p-1">Meta / máximo aceptado</th>
              <th className="p-1">Tope % o tolerancia</th>
              <th className="p-1">$ por unidad</th>
              <th className="p-1">Tope $ por unidad</th>
            </tr>
          </thead>
          <tbody>
            {GOAL_METRICS.map((m) => {
              const perUnit = (PER_UNIT_METRICS as readonly string[]).includes(m.key);
              return (
                <tr key={m.key} className="border-t border-line-soft">
                  <td className="p-1">
                    {m.label}
                    <span className="block text-xs text-ink-soft">{m.better === "LOWER" ? "menos es mejor" : "más es mejor"}</span>
                  </td>
                  <td className="p-1">
                    <select name={`uso_${m.key}`} defaultValue="no" className={input} aria-label={`Uso de ${m.label}`}>
                      <option value="no">No se usa</option>
                      <option value="meta">Meta</option>
                      {perUnit && <option value="unidad">Por unidad</option>}
                    </select>
                  </td>
                  <td className="p-1">
                    <input name={`peso_${m.key}`} inputMode="decimal" className={`${input} w-16`} aria-label={`Peso de ${m.label}`} />
                  </td>
                  <td className="p-1">
                    <input name={`meta_${m.key}`} inputMode="decimal" className={`${input} w-24`} aria-label={`Meta de ${m.label}`} />
                  </td>
                  <td className="p-1">
                    {m.better === "LOWER" ? (
                      <input name={`tolerancia_${m.key}`} inputMode="numeric" placeholder="$" className={`${input} w-24`} aria-label={`Tolerancia de ${m.label}`} />
                    ) : (
                      <input name={`tope_${m.key}`} inputMode="numeric" placeholder="100–200" className={`${input} w-20`} aria-label={`Tope de cumplimiento de ${m.label}`} />
                    )}
                  </td>
                  <td className="p-1">
                    {perUnit && <input name={`porUnidad_${m.key}`} inputMode="numeric" className={`${input} w-20`} aria-label={`Monto por unidad de ${m.label}`} />}
                  </td>
                  <td className="p-1">
                    {perUnit && <input name={`topeUnidad_${m.key}`} inputMode="numeric" className={`${input} w-24`} aria-label={`Tope por unidad de ${m.label}`} />}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <div className="flex flex-wrap gap-3">
        <label className={fieldLabel}>
          Monto base $ (puntaje 100 %)
          <input name="base" inputMode="numeric" required className={input} />
        </label>
        <label className={fieldLabel}>
          Umbral de puntaje %
          <input name="umbral" inputMode="decimal" required className={input} />
        </label>
        <label className={fieldLabel}>
          Tope del bono $
          <input name="tope" inputMode="numeric" required className={input} />
        </label>
        <label className={fieldLabel}>
          Turnos mínimos
          <input name="turnosMin" inputMode="numeric" required className={input} />
        </label>
      </div>
      <label className={fieldLabel}>
        Por qué esta versión
        <textarea name="note" required minLength={3} maxLength={500} rows={2} className={input} />
      </label>
    </ActionForm>
  );
}
