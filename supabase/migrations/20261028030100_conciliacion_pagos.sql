-- P18: conciliación de pagos electrónicos (va después de P17). Aplicada en
-- estacionamiento-dev por el dueño desde el SQL Editor el 28-10-2026
-- (apply_migration no pudo confirmarse); registrada en el historial como
-- 20261028030100 `conciliacion_pagos`. Copia literal de supabase/propuestas/
-- 20261028000500_conciliacion_pagos.sql desde la línea «-- Problema». Reversión
-- (junto con P17): supabase/propuestas/revertir_p17_p18.sql.
--
-- Problema: un pago electrónico (débito, transferencia) queda DECLARED_UNVERIFIED
-- para siempre. Nadie puede registrar que el dinero llegó o que no llegó.
--
-- Qué cambia:
--   - Tabla payment_reconciliation: la conciliación de un pago, separada de lo que
--     declaró el teléfono (payment.verification, que NO cambia). Solo inserciones:
--     cada fila es un hecho («recibido» o «no recibido») con nota, autor y hora.
--   - public.reconcile_payment(id, pago, 'RECEIVED' | 'NOT_RECEIVED', nota):
--       · supervisora o dueño activos; nadie concilia un cobro que registró él;
--       · solo cobros vigentes (CONFIRMED) declarados electrónicos sin verificar
--         (verification = 'DECLARED_UNVERIFIED');
--       · idempotente por id: repetir la misma llamada devuelve lo guardado;
--       · orden: primero RECEIVED o NOT_RECEIVED; después de NOT_RECEIVED solo
--         RECEIVED (el dinero llegó tarde); después de RECEIVED, nada;
--       · NOT_RECEIVED crea en la misma transacción una incidencia
--         ELECTRONIC_PAYMENT_NOT_RECEIVED ligada al pago y a su estadía; la revisa y
--         resuelve la supervisora o el dueño con resolve_incident, como las demás.
--         Un RECEIVED posterior no la resuelve: son hechos distintos.
--
-- Qué NO cambia: el pago, su operación y su estado declarado; la ingesta; ningún
-- otro permiso ni política.
--
-- Pruebas: supabase/propuestas/pruebas/p18_conciliacion_pagos.sql con
-- supabase/local/validar_propuesta_p18.sh.

alter table public.incident drop constraint incident_type_check;
alter table public.incident add constraint incident_type_check check (type in (
    'DUPLICATE_PUBLIC_CODE', 'DUPLICATE_ACTIVE_PLATE', 'POSSIBLE_DOUBLE_CHARGE',
    'DOUBLE_CLOSE', 'CLOSE_AFTER_VOID', 'UNAUTHORIZED_VOID',
    'UNAUTHORIZED_PLATE_CORRECTION', 'PLATE_CORRECTION_MISMATCH', 'PAYMENT_ON_VOIDED_STAY',
    'MANUAL',
    'UNAUTHORIZED_PAYMENT_VOID', 'UNAUTHORIZED_SPECIAL_TICKET_VOID', 'SHIFT_OVERLAP',
    'SPECIAL_TICKET_USED_AFTER_VOID', 'SPECIAL_TICKET_OVERUSED',
    'UNAUTHORIZED_SHIFT_CLOSE',
    'UNAUTHORIZED_CASH_WITHDRAWAL', 'UNAUTHORIZED_CASH_EXPENSE',
    -- P18
    'ELECTRONIC_PAYMENT_NOT_RECEIVED'));

create table public.payment_reconciliation (
    id             uuid primary key,
    payment_id     uuid not null references public.payment (id) on delete restrict,
    result         text not null check (result in ('RECEIVED', 'NOT_RECEIVED')),
    note           text not null check (length(btrim(note)) between 3 and 500),
    reconciled_by  uuid not null references public.profile (id),
    reconciled_at  timestamptz not null default now(),
    incident_id    uuid references public.incident (id),
    constraint payment_reconciliation_incident check ((result = 'NOT_RECEIVED') = (incident_id is not null))
);
-- Como mucho un hecho de cada clase por pago (el orden lo controla la función).
create unique index payment_reconciliation_once_uq on public.payment_reconciliation (payment_id, result);

revoke all on public.payment_reconciliation from public, anon, authenticated;
grant select on public.payment_reconciliation to authenticated;
alter table public.payment_reconciliation enable row level security;
-- Personal: todas; los demás, las de los cobros que ellos registraron.
create policy payment_reconciliation_select on public.payment_reconciliation for select to authenticated
    using (app.is_staff()
           or (app.is_member() and exists (select 1 from public.payment p
                                           where p.id = payment_id and p.user_id = auth.uid())));

create trigger payment_reconciliation_no_delete before delete on public.payment_reconciliation
    for each row execute function app.forbid_delete();
create trigger payment_reconciliation_no_truncate before truncate on public.payment_reconciliation
    for each statement execute function app.forbid_delete();
create trigger payment_reconciliation_immutable before update on public.payment_reconciliation
    for each row execute function app.forbid_update();
create trigger payment_reconciliation_audit after insert or update on public.payment_reconciliation
    for each row execute function app.audit_row();

create function public.reconcile_payment(p_id uuid, p_payment_id uuid, p_result text, p_note text)
    returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_prev public.payment_reconciliation;
    v_pay public.payment;
    v_incident uuid;
begin
    if not app.is_staff() then
        raise exception 'Solo supervisora o dueño concilian pagos' using errcode = 'insufficient_privilege';
    end if;
    if p_id is null or p_payment_id is null then
        raise exception 'Faltan datos' using errcode = 'invalid_parameter_value';
    end if;
    if p_result is null or p_result not in ('RECEIVED', 'NOT_RECEIVED') then
        raise exception 'Resultado inválido' using errcode = 'invalid_parameter_value';
    end if;
    if length(btrim(coalesce(p_note, ''))) < 3 then
        raise exception 'Falta la nota de la conciliación' using errcode = 'invalid_parameter_value';
    end if;

    -- Idempotencia: el mismo id devuelve lo guardado (doble clic o reintento).
    select * into v_prev from public.payment_reconciliation where id = p_id;
    if found then
        if v_prev.payment_id = p_payment_id and v_prev.result = p_result and v_prev.reconciled_by = v_uid then
            return jsonb_build_object('id', v_prev.id, 'paymentId', v_prev.payment_id, 'result', v_prev.result,
                                      'incidentId', v_prev.incident_id, 'duplicate', true);
        end if;
        raise exception 'Identificador de conciliación reutilizado' using errcode = 'unique_violation';
    end if;

    -- Bloquea el pago: dos conciliaciones simultáneas del mismo pago se ordenan.
    select * into v_pay from public.payment where id = p_payment_id for update;
    if not found then
        raise exception 'Pago inexistente' using errcode = 'no_data_found';
    end if;
    if v_pay.status <> 'CONFIRMED' then
        raise exception 'Un pago anulado no se concilia' using errcode = 'check_violation';
    end if;
    if v_pay.verification <> 'DECLARED_UNVERIFIED' then
        raise exception 'Solo se concilian pagos electrónicos declarados (este es %)', v_pay.verification
            using errcode = 'check_violation';
    end if;
    if v_pay.user_id = v_uid then
        raise exception 'Nadie concilia un cobro que registró' using errcode = 'insufficient_privilege';
    end if;

    if exists (select 1 from public.payment_reconciliation r where r.payment_id = p_payment_id and r.result = 'RECEIVED') then
        raise exception 'El pago ya está conciliado como recibido' using errcode = 'check_violation';
    end if;
    if p_result = 'NOT_RECEIVED' and exists (select 1 from public.payment_reconciliation r
                                             where r.payment_id = p_payment_id and r.result = 'NOT_RECEIVED') then
        raise exception 'El pago ya está marcado como no recibido' using errcode = 'check_violation';
    end if;

    if p_result = 'NOT_RECEIVED' then
        insert into public.incident (type, stay_id, payment_id, operation_id, description, reported_by)
        values ('ELECTRONIC_PAYMENT_NOT_RECEIVED', v_pay.stay_id, v_pay.id, null,
                format('Pago electrónico de %s CLP (%s) declarado el %s no aparece como recibido: %s',
                       v_pay.amount_clp, v_pay.method_name, v_pay.paid_at, btrim(p_note)),
                v_uid)
        returning id into v_incident;
    end if;

    insert into public.payment_reconciliation (id, payment_id, result, note, reconciled_by, incident_id)
    values (p_id, p_payment_id, p_result, btrim(p_note), v_uid, v_incident);
    return jsonb_build_object('id', p_id, 'paymentId', p_payment_id, 'result', p_result,
                              'incidentId', v_incident, 'duplicate', false);
end $$;

revoke all on function public.reconcile_payment(uuid, uuid, text, text) from public, anon;
grant execute on function public.reconcile_payment(uuid, uuid, text, text) to authenticated;
