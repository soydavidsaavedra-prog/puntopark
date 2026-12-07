-- P14: la supervisora (perfil SUPERVISOR activo) lee todas las estadías, cobros,
-- cajas, movimientos de caja y anulaciones. Aplicada en estacionamiento-dev por el
-- dueño desde el SQL Editor el 28-10-2026 (apply_migration no pudo confirmarse);
-- registrada en el historial como 20261028022735 `panel_supervisora_lectura`. Copia literal de supabase/propuestas/
-- 20261027000100_panel_supervisora_lectura.sql desde la línea «-- Qué cambia».
-- Reversión: supabase/propuestas/revertir_p14.sql.
--
-- Qué cambia: la supervisora (app.is_staff(): perfil SUPERVISOR u OWNER activo)
-- pasa a LEER todas las filas de cinco tablas. Hoy solo ve lo que ella envió:
--   stay           estadías                (hoy: activas, propias o con solicitud)
--   payment        cobros                  (hoy: propios o con solicitud)
--   shift          cajas / turnos          (hoy: las que ella abrió o cerró)
--   cash_movement  movimientos de caja     (hoy: los que ella envió)
--   payment_void   anulaciones de cobro    (hoy: las que ella envió)
--
-- Qué NO cambia:
--   - Solo se reescriben políticas FOR SELECT. No se toca ningún GRANT: en estas
--     cinco tablas `authenticated` solo tiene SELECT, así que nadie gana inserción,
--     edición ni borrado (además los triggers las hacen inmutables).
--   - audit_log y operation (envíos de los teléfonos, que el panel muestra en
--     «Auditoría») siguen siendo solo del dueño.
--   - special_ticket_issue y special_ticket_use quedan como están: el panel no
--     los muestra; si se quieren, es otra decisión.
--   - Los empleados siguen viendo lo mismo; no se tocan funciones, datos ni la
--     sincronización.
--
-- Pruebas: supabase/propuestas/pruebas/p14_supervisora_lectura.sql (con
-- supabase/local/validar_propuesta_p14.sh) comprueba en PostgreSQL local el
-- antes y el después, sin escrituras ni auditoría para la supervisora.
--
-- Después de aplicarla, en el panel: web/lib/modules.ts pasa estadías, pagos,
-- turnos y resumen a «completo» para SUPERVISOR, y web/app/(panel)/page.tsx le
-- muestra entradas, salidas, cobros y cajas de hoy (no los envíos ni los
-- teléfonos, que leen `operation`). Ver web/STAGING.md, sección P14.

drop policy stay_select on public.stay;
create policy stay_select on public.stay for select to authenticated
    using (
        app.is_staff()
        or (app.is_member() and (status = 'ACTIVE' or entry_user_id = auth.uid() or exit_user_id = auth.uid()))
    );

drop policy payment_select on public.payment;
create policy payment_select on public.payment for select to authenticated
    using (app.is_staff() or (app.is_member() and user_id = auth.uid()));

drop policy shift_select on public.shift;
create policy shift_select on public.shift for select to authenticated
    using (app.is_staff()
           or (app.is_member() and (open_submitted_by = auth.uid() or close_submitted_by = auth.uid())));

drop policy cash_movement_select on public.cash_movement;
create policy cash_movement_select on public.cash_movement for select to authenticated
    using (app.is_staff() or (app.is_member() and submitted_by = auth.uid()));

drop policy payment_void_select on public.payment_void;
create policy payment_void_select on public.payment_void for select to authenticated
    using (app.is_staff() or (app.is_member() and submitted_by = auth.uid()));
