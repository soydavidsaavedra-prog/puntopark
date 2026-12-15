import type { Role } from "./roles";

/**
 * Criterio objetivo, contra el esquema de supabase/migrations (lo aplicado en el servidor):
 * - Funcional: todo lo que el módulo ofrece lee o escribe datos reales con funciones o tablas ya migradas.
 * - Parcial: una parte depende de una propuesta sin aplicar (p. ej. P21) o no tiene flujo en la app.
 * - Pendiente: no hay soporte en el servidor.
 * Al promover una propuesta a migrations se revisa el estado y la nota del módulo.
 * El estado es interno: desde el 07-11-2026 el panel no muestra etiquetas de estado (pedido del dueño).
 */
export type ModuleStatus = "real" | "parcial" | "pendiente";

/** Qué ve cada rol, según las políticas RLS actuales (supabase/migrations). */
export type Scope = "completo" | "limitado" | "ninguno";

export interface PanelModule {
  key: string;
  href: string;
  label: string;
  status: ModuleStatus;
  scope: Record<"OWNER" | "SUPERVISOR", Scope>;
  /** Qué falta o por qué está limitado; se muestra en la cabecera del módulo. */
  note: string;
}

export const MODULES: readonly PanelModule[] = [
  {
    key: "dashboard", href: "/", label: "Resumen", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "limitado" },
    note: "Cifras del periodo elegido (hoy por defecto) para ambos roles (P14); los envíos de los teléfonos son solo del dueño.",
  },
  {
    key: "estadias", href: "/estadias", label: "Vehículos y estadías", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "completo" },
    note: "Consulta de todas las estadías sincronizadas (la supervisora desde P14), por fecha de entrada o de salida.",
  },
  {
    key: "pagos", href: "/pagos", label: "Pagos y movimientos", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "completo" },
    note: "Consulta y revisión de retiros y gastos. Los pagos con tarjeta se cuadran en el arqueo de tarjeta del cierre de caja. Las anulaciones y movimientos de caja se registran en la app.",
  },
  {
    key: "turnos", href: "/turnos", label: "Turnos y caja", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "completo" },
    note: "Consulta de cajas por fecha de apertura o cierre, con el reporte de cierre y el arqueo de efectivo y tarjeta. Abrir y cerrar caja se hace en la app.",
  },
  {
    key: "tarifas", href: "/tarifas", label: "Tarifas y modalidades", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "completo" },
    note: "El dueño cambia aquí tarifas, tramos, cortesía y medios de pago; los teléfonos los descargan solos. La supervisora solo consulta.",
  },
  {
    key: "autorizaciones", href: "/autorizaciones", label: "Solicitudes de autorización", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "completo" },
    note: "La app pide, el panel decide y la app aplica una sola vez. Cada autorización vence a las 24 horas.",
  },
  {
    key: "incidencias", href: "/incidencias", label: "Incidencias", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "completo" },
    note: "Consulta y resolución con la función del servidor.",
  },
  {
    key: "desempeno", href: "/desempeno", label: "Evaluación de empleados", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "limitado" },
    note: "Métricas por persona y periodo desde los eventos reales (turnos, ingresos, salidas, cobros por método, caja). La supervisora ve a los empleados y a sí misma.",
  },
  {
    key: "bonos", href: "/bonos", label: "Bonificaciones", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "limitado" },
    note: "El dueño define planes versionados, calcula, aprueba y registra pagos; la supervisora revisa las evaluaciones de empleados. No toca la caja.",
  },
  {
    key: "auditoria", href: "/auditoria", label: "Auditoría", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "ninguno" },
    note: "Registro de cambios y envíos de los teléfonos. Solo el dueño (RLS).",
  },
  {
    key: "configuracion", href: "/configuracion", label: "Configuración", status: "real",
    scope: { OWNER: "completo", SUPERVISOR: "limitado" },
    note: "El dueño edita quién decide cada tipo de solicitud. Equipo, teléfonos y métodos de pago son de consulta: se editan en la app.",
  },
];

export const STATUS_LABEL: Record<ModuleStatus, string> = {
  real: "Funcional",
  parcial: "Parcial",
  pendiente: "Pendiente",
};

export function moduleByKey(key: string): PanelModule {
  const m = MODULES.find((x) => x.key === key);
  if (!m) throw new Error(`Módulo desconocido: ${key}`);
  return m;
}

export function scopeFor(module: PanelModule, role: Role): Scope {
  return role === "OWNER" || role === "SUPERVISOR" ? module.scope[role] : "ninguno";
}

/** Módulos que se muestran en la navegación de [role]. */
export function visibleModules(role: Role): PanelModule[] {
  return MODULES.filter((m) => scopeFor(m, role) !== "ninguno");
}
