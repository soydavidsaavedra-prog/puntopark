import type { Metadata } from "next";
import { ActionForm } from "@/components/ActionForm";
import { Badge, Card, EmptyState, ModuleHeader, Notice, ProblemNotice, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { formatClp, formatDateTime } from "@/lib/format";
import { graceMode, methodKind, tariffMode } from "@/lib/labels";
import { listPaymentMethods, listTariffs, recentSnapshots } from "@/lib/queries";
import { describeSnapshot, quickModeLabel } from "@/lib/snapshot";
import { groupSnapshots } from "@/lib/tariffs";
import { REGLAS_COBRO, USA_DIARIO } from "@/lib/marca";
import { createClient } from "@/lib/supabase/server";
import { describeTariff, MAX_TIERS, type Tier } from "@/lib/tariffForm";
import { saveMethod, saveTariff } from "./actions";

const input = "rounded-lg border border-line bg-white px-2 py-1.5 text-sm text-ink";
const fieldLabel = "flex flex-col gap-1 text-xs font-medium text-ink-soft";

type TariffDraft = {
  id: string | null; name: string; active: boolean; unit_price_clp: number; unit_minutes: number;
  grace_minutes: number; grace_mode: string; tiers: Tier[];
};

/** Formulario de una tarifa: guarda una versión nueva (o la crea). */
function TariffForm({ t }: { t: TariffDraft }) {
  // Filas vacías para agregar tramos (hasta el máximo).
  const rows = Math.min(MAX_TIERS, Math.max(t.tiers.length + 2, 4));
  return (
    <ActionForm action={saveTariff} submit={t.id ? "Guardar cambios" : "Crear tarifa"}>
      {t.id && <input type="hidden" name="tariffId" value={t.id} />}
      <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        <label className={fieldLabel}>
          Nombre
          <input name="name" defaultValue={t.name} required maxLength={80} className={input} />
        </label>
        <label className={fieldLabel}>
          Cortesía (minutos sin cobro)
          <input name="graceMinutes" defaultValue={t.grace_minutes} inputMode="numeric" required className={input} />
        </label>
        <label className={fieldLabel}>
          Cómo funciona la cortesía
          <select name="graceMode" defaultValue={t.grace_mode} className={input}>
            <option value="ALWAYS_DEDUCTED">Siempre se descuenta</option>
            <option value="FREE_WITHIN_THEN_FULL">Gratis dentro de la cortesía; después se cobra todo</option>
          </select>
        </label>
        <label className={fieldLabel}>
          Estado
          <select name="active" defaultValue={t.active ? "true" : "false"} className={input}>
            <option value="true">Activa</option>
            <option value="false">Desactivada</option>
          </select>
        </label>
      </div>
      <fieldset className="rounded-lg border border-line p-3">
        <legend className="px-1 text-xs font-medium text-ink-soft">Tramos iniciales (precio total hasta esos minutos). Deja vacío lo que no uses.</legend>
        <div className="grid gap-2 sm:grid-cols-2 lg:grid-cols-3">
          {Array.from({ length: rows }, (_, i) => (
            <div key={i} className="flex items-end gap-2">
              <label className={fieldLabel}>
                Hasta (min)
                <input name={`tierMinutes${i}`} defaultValue={t.tiers[i]?.up_to_minutes ?? ""} inputMode="numeric" className={`${input} w-24`} />
              </label>
              <label className={fieldLabel}>
                Precio ($)
                <input name={`tierPrice${i}`} defaultValue={t.tiers[i]?.price_clp ?? ""} inputMode="numeric" className={`${input} w-28`} />
              </label>
            </div>
          ))}
        </div>
      </fieldset>
      <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        <label className={fieldLabel}>
          Después de los tramos: precio por bloque ($)
          <input name="unitPrice" defaultValue={t.unit_price_clp} inputMode="numeric" required className={input} />
        </label>
        <label className={fieldLabel}>
          Minutos por bloque
          <input name="unitMinutes" defaultValue={t.unit_minutes} inputMode="numeric" required className={input} />
        </label>
      </div>
      <p className="text-xs text-ink-soft">
        Se cobra el bloque completo aunque se use solo una parte. Guardar crea una versión nueva: los vehículos que ya están adentro pagan con la tarifa con la que entraron.
      </p>
    </ActionForm>
  );
}

export const metadata: Metadata = { title: "Tarifas y modalidades" };

export default async function Tariffs() {
  const { module, scope, role } = await requireModule("tarifas");
  const supabase = await createClient();
  const [tariffs, methods, snapshots] = await Promise.all([listTariffs(supabase), listPaymentMethods(supabase), recentSnapshots(supabase)]);
  const grouped = groupSnapshots(snapshots.data);
  const isOwner = role === "OWNER";
  const current = tariffs.data.flatMap((t) => {
    const v = [...t.versions].sort((a, b) => b.version - a.version)[0];
    return v ? [{ t, v }] : [];
  });

  return (
    <>
      <ModuleHeader module={module} scope={scope} />

      {current.length > 0 && (
        <Card title="Tarifas vigentes (las que descargan los teléfonos)" className="mb-6">
          <ul className="list-disc space-y-1 pl-5 text-sm">
            {current.map(({ t, v }) => (
              <li key={t.id}>
                <span className="font-medium">{t.name}</span>
                {!t.active && " (desactivada)"}: {describeTariff(v)}
              </li>
            ))}
          </ul>
          <p className="mt-3 text-xs text-ink-soft">
            {isOwner
              ? "Las cambias más abajo, en «Editar tarifas». Cada teléfono las descarga solo en unos minutos; en la app quedan de solo lectura."
              : "Solo el dueño las cambia. Los teléfonos las descargan solos."}
          </p>
        </Card>
      )}

      {current.length === 0 && (
      <Card title="Reglas de cobro vigentes (referencia)" className="mb-6">
        <ul className="list-disc space-y-1 pl-5 text-sm">
          {REGLAS_COBRO.map((r) => (
            <li key={r}>{r}</li>
          ))}
          {USA_DIARIO && (
            <li>
              Ticket diario después de 24 horas: <Badge tone="warn">Pendiente de decisión</Badge>
            </li>
          )}
        </ul>
        <p className="mt-3 text-xs text-ink-soft">
          El cobro lo calcula la app con la tarifa guardada en cada estadía al entrar. El panel no recalcula montos.
        </p>
      </Card>
      )}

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
                    {v.tiers.length > 0 ? describeTariff({ ...v, grace_minutes: 0 }) : `${formatClp(v.unit_price_clp)} ${tariffMode(v.mode)} · ${v.unit_minutes} min`}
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

      {isOwner && (
        <section className="mt-8">
          <h2 className="mb-2 text-base font-semibold text-brand-dark">Editar tarifas</h2>
          {!tariffs.problem && !tariffs.editable && (
            <Notice tone="warn">Para editar desde aquí falta pegar en Supabase el SQL del paso 4 (4_tarifas_desde_panel.sql).</Notice>
          )}
          {tariffs.editable && (
            <div className="space-y-4">
              {current.map(({ t, v }) => (
                <Card key={`${t.id}-${v.version}`} title={`${t.name} · versión ${v.version}`}>
                  <TariffForm
                    t={{ id: t.id, name: t.name, active: t.active, unit_price_clp: v.unit_price_clp, unit_minutes: v.unit_minutes,
                         grace_minutes: v.grace_minutes, grace_mode: v.grace_mode, tiers: v.tiers }}
                  />
                </Card>
              ))}
              <details className="rounded-xl border border-line bg-white p-4">
                <summary className="cursor-pointer text-sm font-medium text-brand-dark">Nueva tarifa</summary>
                <div className="mt-3">
                  <TariffForm
                    t={{ id: null, name: "", active: true, unit_price_clp: 0, unit_minutes: 20, grace_minutes: 0,
                         grace_mode: "ALWAYS_DEDUCTED", tiers: [] }}
                  />
                  <p className="mt-2 text-xs text-ink-soft">
                    En la app, el botón «General» usa la tarifa llamada «General». Otra tarifa nueva se elige a mano al registrar el ingreso.
                  </p>
                </div>
              </details>
            </div>
          )}

          <h2 className="mt-8 mb-2 text-base font-semibold text-brand-dark">Editar medios de pago</h2>
          {tariffs.editable && (
            <div className="space-y-3">
              {methods.data.map((m) => (
                <Card key={`${m.id}-${m.name}-${m.kind}-${m.active}-${m.sort_order}`}>
                  <MethodForm m={m} />
                </Card>
              ))}
              <details className="rounded-xl border border-line bg-white p-4">
                <summary className="cursor-pointer text-sm font-medium text-brand-dark">Nuevo medio de pago</summary>
                <div className="mt-3">
                  <MethodForm m={null} />
                </div>
              </details>
              <p className="text-xs text-ink-soft">Los medios no se borran: se desactivan. Siempre queda al menos uno de efectivo activo.</p>
            </div>
          )}
        </section>
      )}
    </>
  );
}

function MethodForm({ m }: { m: { id: string; name: string; kind: string; active: boolean; sort_order: number } | null }) {
  return (
    <ActionForm action={saveMethod} submit={m ? "Guardar" : "Crear medio de pago"}>
      {m && <input type="hidden" name="id" value={m.id} />}
      <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        <label className={fieldLabel}>
          Nombre
          <input name="name" defaultValue={m?.name ?? ""} required maxLength={40} className={input} />
        </label>
        <label className={fieldLabel}>
          Tipo
          <select name="kind" defaultValue={m?.kind === "CASH" ? "CASH" : "ELECTRONIC"} className={input}>
            <option value="CASH">Efectivo (entra al arqueo de caja)</option>
            <option value="ELECTRONIC">Electrónico (débito, tarjeta, transferencia)</option>
          </select>
        </label>
        <label className={fieldLabel}>
          Estado
          <select name="active" defaultValue={m && !m.active ? "false" : "true"} className={input}>
            <option value="true">Activo</option>
            <option value="false">Desactivado</option>
          </select>
        </label>
        <label className={fieldLabel}>
          Orden en la app
          <input name="sortOrder" defaultValue={m?.sort_order ?? ""} inputMode="numeric" className={input} />
        </label>
      </div>
    </ActionForm>
  );
}
