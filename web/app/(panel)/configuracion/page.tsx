import type { Metadata } from "next";
import { ConfirmAction } from "@/components/ConfirmAction";
import { Badge, EmptyState, ModuleHeader, ProblemNotice, Table, Td } from "@/components/ui";
import { requireModule } from "@/lib/auth";
import { formatDateTime } from "@/lib/format";
import { methodKind, OWNER_ONLY_REQUEST_TYPES, REQUEST_TYPES, requestType } from "@/lib/labels";
import { listAuthorizationRules, listDevices, listPaymentMethods, listProfiles } from "@/lib/queries";
import { ROLE_LABEL, isRole } from "@/lib/roles";
import { createClient } from "@/lib/supabase/server";
import { setRule } from "./actions";

export const metadata: Metadata = { title: "Configuración" };

function Section({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <section className="mb-6">
      <h2 className="mb-2 text-sm font-semibold text-brand-dark">{title}</h2>
      {children}
    </section>
  );
}

export default async function Settings() {
  const { module, scope, role } = await requireModule("configuracion");
  const supabase = await createClient();
  const [profiles, devices, methods, rules] = await Promise.all([
    listProfiles(supabase),
    listDevices(supabase),
    listPaymentMethods(supabase),
    listAuthorizationRules(supabase),
  ]);

  return (
    <>
      <ModuleHeader module={module} scope={scope} />

      <Section title="Equipo">
        {profiles.problem && <ProblemNotice problem={profiles.problem} />}
        {!profiles.problem && profiles.data.length === 0 && <EmptyState>Sin perfiles visibles.</EmptyState>}
        {profiles.data.length > 0 && (
          <Table head={["Nombre", "Rol", "Estado", "Alta"]} caption="Equipo">
            {profiles.data.map((p) => (
              <tr key={p.id}>
                <Td>{p.display_name}</Td>
                <Td>{isRole(p.role) ? ROLE_LABEL[p.role] : p.role}</Td>
                <Td>{p.active ? <Badge tone="ok">Activo</Badge> : <Badge>Inactivo</Badge>}</Td>
                <Td className="whitespace-nowrap">{formatDateTime(p.created_at)}</Td>
              </tr>
            ))}
          </Table>
        )}
        <p className="mt-2 text-xs text-ink-soft">
          {role === "OWNER" ? "Las cuentas se crean y cambian desde la app («Equipo»)." : "Solo el dueño crea o cambia cuentas."}
        </p>
      </Section>

      <Section title="Teléfonos registrados">
        {devices.problem && <ProblemNotice problem={devices.problem} />}
        {!devices.problem && devices.data.length === 0 && <EmptyState>Ningún teléfono registrado en el servidor.</EmptyState>}
        {devices.data.length > 0 && (
          <Table head={["Teléfono", "Estado", "Registrado", "Por"]} caption="Teléfonos">
            {devices.data.map((d) => (
              <tr key={d.id}>
                <Td>{d.name}</Td>
                <Td>{d.active ? <Badge tone="ok">Activo</Badge> : <Badge>Inactivo</Badge>}</Td>
                <Td className="whitespace-nowrap">{formatDateTime(d.registered_at)}</Td>
                <Td>{d.registrar?.display_name ?? "—"}</Td>
              </tr>
            ))}
          </Table>
        )}
      </Section>

      <Section title="Métodos de pago">
        {methods.problem && <ProblemNotice problem={methods.problem} />}
        {!methods.problem && methods.data.length === 0 && <EmptyState>Sin métodos de pago en el servidor.</EmptyState>}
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
      </Section>

      <Section title="Reglas de autorización">
        {rules.problem && <ProblemNotice problem={rules.problem} />}
        {!rules.problem && (
          <Table head={["Tipo", "Quién decide", "Último cambio", ...(role === "OWNER" ? ["Cambiar"] : [])]} caption="Reglas de autorización">
            {REQUEST_TYPES.map((t) => {
              const rule = rules.data.find((r) => r.request_type === t);
              const ownerOnly = OWNER_ONLY_REQUEST_TYPES.includes(t);
              const supervisor = rule?.supervisor_may_decide === true && !ownerOnly;
              return (
                <tr key={t}>
                  <Td>{requestType(t).text}</Td>
                  <Td>{supervisor ? <Badge tone="ok">Dueño o supervisora</Badge> : <Badge>Solo el dueño</Badge>}</Td>
                  <Td className="whitespace-nowrap">
                    {rule ? (
                      <>
                        {formatDateTime(rule.updated_at)}
                        <span className="block text-xs text-ink-soft">{rule.updater?.display_name ?? "—"}</span>
                      </>
                    ) : (
                      <span className="text-xs text-ink-soft">Sin regla: por defecto, solo el dueño</span>
                    )}
                  </Td>
                  {role === "OWNER" && ownerOnly && (
                    <Td className="text-xs text-ink-soft">Fijo por ahora: solo el dueño</Td>
                  )}
                  {role === "OWNER" && !ownerOnly && (
                    <Td>
                      <ConfirmAction
                        action={setRule}
                        fields={{ type: t, supervisor: supervisor ? "false" : "true" }}
                        trigger={supervisor ? "Solo el dueño" : "Permitir a la supervisora"}
                        title={`${requestType(t).text}: ${supervisor ? "solo el dueño decide" : "la supervisora también decide"}`}
                        description="Vale para las solicitudes pendientes y las nuevas. Queda registrado con tu nombre y la hora. La supervisora no decide sus propias solicitudes."
                        confirm="Guardar"
                      />
                    </Td>
                  )}
                </tr>
              );
            })}
          </Table>
        )}
        <p className="mt-2 text-xs text-ink-soft">
          {role === "OWNER"
            ? "Sin regla guardada decide solo el dueño. Las solicitudes del dueño las decide otro dueño o la supervisora si la regla lo permite."
            : "Solo el dueño cambia estas reglas."}
        </p>
      </Section>
    </>
  );
}
