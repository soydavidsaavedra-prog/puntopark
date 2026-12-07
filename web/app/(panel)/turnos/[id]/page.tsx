import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";
import { Badge, Card, EmptyState, ModuleHeader, Notice, ProblemNotice, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { formatClp, formatDateTime, formatDuration } from "@/lib/format";
import { cashMovement, methodKind, moveState, operationResult, paymentStatus, reconciliation, shiftStatus, stayStatus, stayType } from "@/lib/labels";
import { cardVerdict, CLOSE_REPORT_STAY_LIMIT, shiftCardCount, shiftCloseReport, type CardCount, type CloseReport } from "@/lib/queries";
import { modalityLabel } from "@/lib/snapshot";
import { createClient } from "@/lib/supabase/server";

export const metadata: Metadata = { title: "Reporte de cierre" };

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function Row({ label, value, strong, tone }: { label: string; value: React.ReactNode; strong?: boolean; tone?: "bad" | "warn" }) {
  return (
    <div className="flex items-baseline justify-between gap-3 py-1">
      <dt className="text-ink-soft">{label}</dt>
      <dd className={`whitespace-nowrap ${strong ? "font-semibold" : ""} ${tone === "bad" ? "text-bad" : tone === "warn" ? "text-warn" : ""}`}>{value}</dd>
    </div>
  );
}

export default async function CloseReportPage({ params }: { params: Promise<{ id: string }> }) {
  const { module, scope } = await requireModule("turnos");
  const { id } = await params;
  if (!UUID.test(id)) notFound();
  const supabase = await createClient();
  const [report, card] = await Promise.all([shiftCloseReport(supabase, id), shiftCardCount(supabase, id)]);

  return (
    <>
      <ModuleHeader module={module} scope={scope}>
        <Link href="/turnos" className="text-sm text-brand underline">
          Volver a turnos y caja
        </Link>
      </ModuleHeader>
      {!report.available && (
        <Notice tone="warn">El servidor todavía no tiene el reporte de cierre (falta aplicar la propuesta P21). La lista de cajas sí funciona.</Notice>
      )}
      {report.problem && <ProblemNotice problem={report.problem} />}
      {report.available && !report.problem && report.data === null && <EmptyState>Esa caja no existe o no la puedes ver.</EmptyState>}
      {card.problem && <ProblemNotice problem={card.problem} />}
      {report.data && <Report r={report.data} card={card.data} />}
    </>
  );
}

function CardCountCard({ r, card }: { r: CloseReport; card: CardCount }) {
  const c = r.reconciliation;
  if (r.header.status !== "CLOSED") return null;
  return (
    <Card title="Arqueo de tarjeta (débito y crédito)">
      {card.state === "none" && <p className="text-sm text-ink-soft">Este cierre no tiene arqueo de tarjeta (se cerró con una versión anterior de la app).</p>}
      {card.state === "hidden" && <p className="text-sm text-ink-soft">El arqueo de tarjeta de este cierre lo ve el dueño o quien cerró la caja.</p>}
      {card.state === "ok" && (() => {
        const cardDiff = card.declaredClp - c.electronicConfirmedClp;
        const cashDiff = c.differenceClp ?? 0;
        const expectedTotal = c.expectedCashClp + c.electronicConfirmedClp;
        const countedTotal = (c.declaredCashClp ?? 0) + card.declaredClp;
        const totalDiff = countedTotal - expectedTotal;
        const tone = (v: number) => (v ? (v < 0 ? "bad" : "warn") : undefined);
        return (
          <>
            <dl className="grid gap-x-8 text-sm sm:grid-cols-2">
              <div>
                <Row label="Tarjeta según el sistema" value={formatClp(c.electronicConfirmedClp)} />
                <Row label="Total de la máquina" value={formatClp(card.declaredClp)} />
                <Row label="Diferencia" value={formatClp(cardDiff)} strong tone={tone(cardDiff)} />
                {card.expectedClp !== c.electronicConfirmedClp && <Row label="Tarjeta según el teléfono al cerrar" value={formatClp(card.expectedClp)} />}
              </div>
              <div>
                <Row label="Esperado (efectivo + tarjeta)" value={formatClp(expectedTotal)} />
                <Row label="Contado + máquina" value={formatClp(countedTotal)} />
                <Row label="Diferencia total" value={formatClp(totalDiff)} strong tone={tone(totalDiff)} />
              </div>
            </dl>
            <p className="mt-2 text-sm">{cardVerdict(cashDiff, cardDiff)}</p>
          </>
        );
      })()}
    </Card>
  );
}

function Report({ r, card }: { r: CloseReport; card: CardCount }) {
  const h = r.header;
  const c = r.reconciliation;
  const st = shiftStatus(h.status);
  const diffTone = c.differenceClp ? (c.differenceClp < 0 ? "bad" : "warn") : undefined;
  return (
    <div className="space-y-4">
      <Card title="A. Cabecera">
        <div className="mb-2 flex flex-wrap items-center gap-2">
          <Badge tone={st.tone}>{st.text}</Badge>
          {h.status === "OPEN" && <Badge tone="warn">Caja abierta: el reporte es parcial hasta el cierre</Badge>}
        </div>
        <dl className="grid gap-x-8 text-sm sm:grid-cols-2">
          <Row label="Teléfono" value={h.deviceName ?? "—"} />
          <Row label="Fondo inicial" value={formatClp(h.openingFloatClp)} />
          <Row label="Apertura" value={`${formatDateTime(h.openedAt)} · ${h.openedBy ?? "—"}`} />
          <Row label="Cierre" value={h.closedAt ? `${formatDateTime(h.closedAt)} · ${h.closedBy ?? "—"}` : "—"} />
          <Row label="Duración" value={formatDuration(h.openedAt, h.closedAt)} />
          <Row label="Cierre recibido por el servidor" value={formatDateTime(h.closeReceivedAt)} />
        </dl>
        {h.closeNote && <p className="mt-2 text-sm">Nota de cierre: {h.closeNote}</p>}
        <p className="mt-2 text-xs text-ink-soft">Generado {formatDateTime(h.generatedAt)}. Caja {h.shiftId}.</p>
      </Card>

      <Card title="B. Vehículos">
        <dl className="grid gap-x-8 text-sm sm:grid-cols-2">
          <Row label="Ingresos registrados en esta caja" value={r.vehicles.entries} strong />
          <Row label="Salidas procesadas en esta caja" value={r.vehicles.exits} strong />
          <Row label="Salidas de ingresos de cajas anteriores" value={r.vehicles.exitsOfEarlierEntries} />
          <Row label="Ingresaron aquí y siguen dentro" value={r.vehicles.enteredStillActive} />
          <Row label="Ingresaron aquí y salieron en otra caja" value={r.vehicles.enteredExitedInOtherShift} />
          <Row label="Anuladas en esta caja" value={r.vehicles.voided} />
        </dl>
        <p className="mt-2 text-xs text-ink-soft">
          Envíos de esta caja:{" "}
          {Object.keys(r.vehicles.operations).length === 0
            ? "ninguno"
            : Object.entries(r.vehicles.operations)
                .map(([k, n]) => `${operationResult(k).text} ${n}`)
                .join(" · ")}
          . {r.vehicles.pendingSyncNote}
        </p>
      </Card>

      <Card title="C. Desglose de salidas por categoría y modalidad">
        {r.breakdown.length === 0 ? (
          <EmptyState>Sin salidas en esta caja.</EmptyState>
        ) : (
          <Table head={["Categoría", "Modalidad", "Tipo", "Salidas", "Total", "Pagado", "Saldo"]} caption="Desglose">
            {r.breakdown.map((b) => (
              <tr key={`${b.category}|${b.modality}|${b.stayType}`}>
                <Td>{b.category}</Td>
                <Td>{modalityLabel(b.modality)}</Td>
                <Td>{stayType(b.stayType).text}</Td>
                <Td>{b.exits}</Td>
                <Td className="whitespace-nowrap">{formatClp(b.totalClp)}</Td>
                <Td className="whitespace-nowrap">{formatClp(b.paidClp)}</Td>
                <Td className={`whitespace-nowrap ${b.balanceClp > 0 ? "text-warn" : ""}`}>{formatClp(b.balanceClp)}</Td>
              </tr>
            ))}
          </Table>
        )}
        <h3 className="mt-4 mb-2 text-sm font-semibold text-brand-dark">Cobros por método</h3>
        {r.paymentsByMethod.length === 0 ? (
          <EmptyState>Sin cobros en esta caja.</EmptyState>
        ) : (
          <Table head={["Método", "Tipo", "Cobros vigentes", "Monto", "Anulados"]} caption="Cobros por método">
            {r.paymentsByMethod.map((m) => (
              <tr key={`${m.methodName}|${m.methodKind}`}>
                <Td>{m.methodName}</Td>
                <Td>{methodKind(m.methodKind).text}</Td>
                <Td>{m.count}</Td>
                <Td className="whitespace-nowrap">{formatClp(m.amountClp)}</Td>
                <Td className="whitespace-nowrap text-ink-soft">{m.voidedCount > 0 ? `${m.voidedCount} · ${formatClp(m.voidedClp)}` : "—"}</Td>
              </tr>
            ))}
          </Table>
        )}
      </Card>

      <Card title="D. Detalle por estadía">
        {r.stays.length === 0 ? (
          <EmptyState>Ninguna estadía tocada por esta caja.</EmptyState>
        ) : (
          <Table head={["Patente", "Estado", "Entrada", "Salida", "Tarifa", "Total", "Pagos", "Saldo"]} caption="Estadías de la caja">
            {r.stays.map((s) => {
              const ss = stayStatus(s.status);
              return (
                <tr key={s.stayId}>
                  <Td>
                    <span className="font-mono font-semibold">{s.plate}</span>
                    <span className="block font-mono text-xs text-ink-soft">{s.publicCode}</span>
                  </Td>
                  <Td>
                    <Badge tone={ss.tone}>{ss.text}</Badge>
                    {s.voidReason && <span className="block max-w-48 text-xs text-ink-soft">{s.voidReason}</span>}
                  </Td>
                  <Td className="whitespace-nowrap">
                    {formatDateTime(s.entryAt)}
                    <span className="block text-xs text-ink-soft">{s.enteredHere ? "En esta caja" : "En otra caja"}</span>
                  </Td>
                  <Td className="whitespace-nowrap">
                    {formatDateTime(s.exitAt)}
                    {s.exitAt && <span className="block text-xs text-ink-soft">{s.exitedHere ? "En esta caja" : "En otra caja"}</span>}
                  </Td>
                  <Td>
                    {s.tariffName ?? "—"} v{s.tariffVersion}
                    <span className="block text-xs text-ink-soft">
                      {s.category} · {modalityLabel(s.modality)} · {stayType(s.stayType).text}
                    </span>
                  </Td>
                  <Td className="whitespace-nowrap">{formatClp(s.totalClp)}</Td>
                  <Td className="text-xs">
                    {s.payments.length === 0
                      ? "—"
                      : s.payments.map((p) => (
                          <span key={p.paymentId} className={`block whitespace-nowrap ${p.status === "VOIDED" ? "line-through text-ink-soft" : ""}`}>
                            {formatClp(p.amountClp)} {p.methodName}
                            {!p.thisShift && " (otra caja)"}
                            {p.status === "VOIDED" && ` · ${paymentStatus(p.status).text}`}
                            {p.methodKind === "ELECTRONIC" && p.status !== "VOIDED" && p.reconciliation && ` · ${reconciliation(p.reconciliation).text}`}
                          </span>
                        ))}
                  </Td>
                  <Td className={`whitespace-nowrap ${s.balanceClp ? "text-warn" : ""}`}>{formatClp(s.balanceClp)}</Td>
                </tr>
              );
            })}
          </Table>
        )}
        {r.stays.length >= CLOSE_REPORT_STAY_LIMIT && (
          <p className="mt-2 text-xs text-warn">Se muestran las primeras {CLOSE_REPORT_STAY_LIMIT} estadías; los totales de arriba incluyen todas.</p>
        )}
      </Card>

      <Card title="E. Conciliación">
        <dl className="grid gap-x-8 text-sm sm:grid-cols-2">
          <div>
            <Row label="Fondo inicial" value={formatClp(h.openingFloatClp)} />
            <Row label="+ Cobros en efectivo vigentes" value={formatClp(c.cashConfirmedClp)} />
            <Row label="+ Ingresos de caja" value={formatClp(c.depositsClp)} />
            <Row label="+ Ajustes" value={formatClp(c.adjustmentsClp)} />
            <Row label="− Retiros confirmados" value={formatClp(c.withdrawalsConfirmedClp)} />
            <Row label="− Gastos confirmados" value={formatClp(c.expensesConfirmedClp)} />
            <Row label="= Efectivo esperado" value={formatClp(c.expectedCashClp)} strong />
            <Row label="Efectivo contado" value={formatClp(c.declaredCashClp)} />
            <Row label="Diferencia" value={formatClp(c.differenceClp)} strong tone={diffTone} />
            {c.expectedCashAtCloseClp !== null && <Row label="Esperado cuando llegó el cierre" value={formatClp(c.expectedCashAtCloseClp)} />}
            {c.changesAfterClose > 0 && <Row label="Revisiones o ejecuciones después del cierre" value={c.changesAfterClose} tone="warn" />}
          </div>
          <div>
            <Row label="Electrónicos vigentes" value={formatClp(c.electronicConfirmedClp)} />
            {c.electronicNotReceivedClp > 0 && <Row label="· marcados no recibidos" value={formatClp(c.electronicNotReceivedClp)} tone="bad" />}
            <Row label="Método sin clasificar" value={formatClp(c.unspecifiedClp)} />
            <Row label="Cobros anulados (no cuentan)" value={formatClp(c.voidedPaymentsClp)} />
            <Row label="En revisión (no se resta)" value={formatClp(c.pendingReviewClp)} />
            <Row label="Autorizado sin ejecutar (no se resta)" value={formatClp(c.approvedPendingExecutionClp)} />
            <Row label="No aprobado (no se resta)" value={formatClp(c.rejectedClp)} />
            <Row label="Esperado según el teléfono" value={formatClp(c.phoneExpectedCashClp)} />
            <Row label="Diferencia según el teléfono" value={formatClp(c.phoneDifferenceClp)} />
          </div>
        </dl>
        <p className="mt-2 text-xs text-ink-soft">{c.formula}</p>
        {r.movements.length > 0 && (
          <>
            <h3 className="mt-4 mb-2 text-sm font-semibold text-brand-dark">Movimientos de caja</h3>
            <Table head={["Hora", "Tipo", "Monto", "Motivo", "Estado"]} caption="Movimientos de caja">
              {r.movements.map((m) => {
                const ms = moveState(m.state);
                return (
                  <tr key={m.movementId}>
                    <Td className="whitespace-nowrap">{formatDateTime(m.movedAt)}</Td>
                    <Td>{cashMovement(m.type).text}</Td>
                    <Td className="whitespace-nowrap">{formatClp(m.amountClp)}</Td>
                    <Td className="max-w-64">{m.reason}</Td>
                    <Td>
                      <Badge tone={ms.tone}>{ms.text}</Badge>
                    </Td>
                  </tr>
                );
              })}
            </Table>
          </>
        )}
      </Card>

      <CardCountCard r={r} card={card} />

      <Card title="F. Atribución y tarifa">
        <p className="text-sm">{r.attribution}</p>
        <p className="mt-1 text-xs text-ink-soft">
          Cada estadía muestra la tarifa y versión guardadas al entrar; el panel no recalcula importes.
        </p>
      </Card>
    </div>
  );
}
