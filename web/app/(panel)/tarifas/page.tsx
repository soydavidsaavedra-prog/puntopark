import type { Metadata } from "next";
import { Badge, Card, EmptyState, ModuleHeader, ProblemNotice, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { formatClp, formatDateTime } from "@/lib/format";
import { graceMode, methodKind, tariffMode } from "@/lib/labels";
import { listPaymentMethods, listTariffs, recentSnapshots } from "@/lib/queries";
import { describeSnapshot, quickModeLabel } from "@/lib/snapshot";
import { groupSnapshots } from "@/lib/tariffs";
import { createClient } from "@/lib/supabase/server";

export const metadata: Metadata = { title: "Tarifas y modalidades" };

export default async function Tariffs() {
  const { module, scope, role } = await requireModule("tarifas");
  const supabase = await createClient();
  const [tariffs, methods, snapshots] = await Promise.all([listTariffs(supabase), listPaymentMethods(supabase), recentSnapshots(supabase)]);
  const grouped = groupSnapshots(snapshots.data);

  return (
    <>
      <ModuleHeader module={module} scope={scope} />

      <Card title="Reglas de cobro vigentes (referencia)" className="mb-6">
        <ul className="list-disc space-y-1 pl-5 text-sm">
          <li>General: $900 por cada bloque de 30 minutos iniciado.</li>
          <li>Camiones: $1.500 por cada bloque de 30 minutos iniciado.</li>
          <li>Ticket diario: $4.000 por las primeras 24 horas.</li>
          <li>Minutos de gracia configurables en la app.</li>
          <li>
            Ticket diario después de 24 horas: <Badge tone="warn">Pendiente de decisión</Badge>
          </li>
        </ul>
        <p className="mt-3 text-xs text-ink-soft">
          El cobro lo calcula la app con la tarifa guardada en cada estadía al entrar. El panel no recalcula montos ni cambia tarifas.
        </p>
      </Card>

      <h2 className="mb-2 text-sm font-semibold text-brand-dark">Tarifas usadas por la app en las últimas estadías</h2>
      {snapshots.problem && <ProblemNotice problem={snapshots.problem} />}
      {!snapshots.problem && grouped.uses.length === 0 && <EmptyState>Todavía no hay estadías sincronizadas.</EmptyState>}
      {grouped.uses.length > 0 && (
        <Table head={["Tarifa", "Modalidad", "Precio", "Gracia", "Estadías", "Último uso"]} caption="Tarifas usadas">
          {grouped.uses.map((u) => (
            <tr key={u.key}>
              <Td>
                {u.snapshot.name}
                {u.snapshot.vehicleTypeName && <span className="block text-xs text-ink-soft">{u.snapshot.vehicleTypeName}</span>}
              </Td>
              <Td>{quickModeLabel(u.snapshot.quickMode)}</Td>
              <Td>{describeSnapshot(u.snapshot, formatClp)}</Td>
              <Td>{u.snapshot.graceMinutes === null ? "—" : `${u.snapshot.graceMinutes} min`}</Td>
              <Td>{u.count}</Td>
              <Td className="whitespace-nowrap">{formatDateTime(u.lastUsed)}</Td>
            </tr>
          ))}
        </Table>
      )}
      <p className="mt-2 mb-6 text-xs text-ink-soft">
        Según las últimas 500 estadías{role === "SUPERVISOR" ? " que tu rol puede ver" : ""}.
        {grouped.unreadable > 0 && ` ${grouped.unreadable} con un formato de tarifa que el panel no reconoce.`}
      </p>

      <h2 className="mb-2 text-sm font-semibold text-brand-dark">Tarifas guardadas en el servidor</h2>
      {tariffs.problem && <ProblemNotice problem={tariffs.problem} />}
      {!tariffs.problem && tariffs.data.length === 0 && <EmptyState>El servidor no tiene tarifas cargadas.</EmptyState>}
      {tariffs.data.length > 0 && (
        <Table head={["Tarifa", "Estado", "Versión", "Precio", "Gracia", "Vigencia"]} caption="Tarifas del servidor">
          {tariffs.data.flatMap((t) =>
            [...t.versions]
              .sort((a, b) => b.version - a.version)
              .map((v) => (
                <tr key={`${t.id}-${v.version}`}>
                  <Td>{t.name}</Td>
                  <Td>{t.active ? <Badge tone="ok">Activa</Badge> : <Badge>Inactiva</Badge>}</Td>
                  <Td>v{v.version}</Td>
                  <Td>
                    {formatClp(v.unit_price_clp)} {tariffMode(v.mode)} · {v.unit_minutes} min
                  </Td>
                  <Td>
                    {v.grace_minutes} min · {graceMode(v.grace_mode)}
                  </Td>
                  <Td className="whitespace-nowrap">
                    {formatDateTime(v.valid_from)} – {v.valid_to ? formatDateTime(v.valid_to) : "sin término"}
                  </Td>
                </tr>
              )),
          )}
        </Table>
      )}

      <h2 className="mt-6 mb-2 text-sm font-semibold text-brand-dark">Métodos de pago</h2>
      {methods.problem && <ProblemNotice problem={methods.problem} />}
      {!methods.problem && methods.data.length === 0 && <EmptyState>El servidor no tiene métodos de pago cargados.</EmptyState>}
      {methods.data.length > 0 && (
        <Table head={["Método", "Tipo", "Estado"]} caption="Métodos de pago">
          {methods.data.map((m) => (
            <tr key={m.id}>
              <Td>{m.name}</Td>
              <Td>{methodKind(m.kind).text}</Td>
              <Td>{m.active ? <Badge tone="ok">Activo</Badge> : <Badge>Inactivo</Badge>}</Td>
            </tr>
          ))}
        </Table>
      )}
    </>
  );
}
