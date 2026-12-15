-- PASO 3 (opcional, se pega después de 1a, 1b y 1c): el DUEÑO puede todo sobre lo suyo.
--
-- Hasta ahora nadie, ni el dueño, podía decidir su propia solicitud (anular estadía o pago,
-- corregir patente), revisar su propio retiro o gasto, ni conciliar un débito que cobró él.
-- Si el dueño atiende la caja, eso lo obligaba a tener a otra persona para cerrar el día.
--
-- Qué cambia (solo para el dueño; la supervisora y el empleado siguen igual):
--   1. decide_authorization: el dueño decide también sus propias solicitudes.
--   2. review_cash_movement: el dueño revisa también sus propios retiros y gastos.
--   3. reconcile_payment: el dueño concilia también sus propios cobros electrónicos.
--   4. La regla de la tabla authorization_request que impedía decidir lo propio ahora
--      deja pasar al dueño (para los demás sigue prohibido).
-- Ya permitido antes para el dueño (sin cambios): resolver cualquier incidencia, confirmar
-- la salida de sus propios retiros, habilitar un nuevo cobro y cerrar su propia caja.
--
-- No borra ni modifica datos. Todo queda en la auditoría con el nombre de quien decide.
-- Se puede pegar de nuevo sin riesgo.

begin;

-- 4. Regla de la tabla: antes era un CHECK fijo (decided_by <> requested_by).
alter table public.authorization_request drop constraint if exists auth_request_not_self;

create or replace function app.guard_auth_request_self() returns trigger
    language plpgsql security definer set search_path = '' as $$
begin
    if new.decided_by is not null and new.decided_by = new.requested_by
       and not exists (select 1 from public.profile p
                       where p.id = new.decided_by and p.role = 'OWNER' and p.active) then
        raise exception 'Nadie puede decidir su propia solicitud' using errcode = 'check_violation';
    end if;
    return new;
end $$;
revoke all on function app.guard_auth_request_self() from public;

drop trigger if exists auth_request_not_self on public.authorization_request;
create trigger auth_request_not_self before insert or update on public.authorization_request
    for each row execute function app.guard_auth_request_self();

-- 1. Decidir solicitudes (cuerpo vigente de 1c, con la excepción del dueño).
create or replace function public.decide_authorization(p_request_id uuid, p_decision text, p_note text default null) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_role text := app.current_member_role();
    v_req public.authorization_request;
begin
    if p_decision is null or p_decision not in ('AUTHORIZED', 'REJECTED') then
        raise exception 'Decisión inválida' using errcode = 'invalid_parameter_value';
    end if;
    select * into v_req from public.authorization_request where id = p_request_id for update;
    if not found then
        raise exception 'Solicitud inexistente' using errcode = 'no_data_found';
    end if;
    if v_role is null or not (
        v_role = 'OWNER'
        or (v_role = 'SUPERVISOR' and v_req.request_type <> 'EXIT_WITH_BALANCE' and exists (
                select 1 from public.authorization_rule r
                where r.request_type = v_req.request_type and r.supervisor_may_decide))) then
        raise exception 'Sin permiso para decidir solicitudes %', v_req.request_type using errcode = 'insufficient_privilege';
    end if;
    -- Dueño: también decide (aprueba o rechaza) las solicitudes que pidió él mismo.
    if v_role <> 'OWNER' and v_req.requested_by = v_uid then
        raise exception 'Nadie puede decidir su propia solicitud' using errcode = 'insufficient_privilege';
    end if;
    if app.authorization_effective_status(v_req) = 'EXPIRED' then
        raise exception 'La solicitud venció sin decidirse; hay que pedirla de nuevo' using errcode = 'check_violation';
    end if;
    if p_decision = 'AUTHORIZED' and v_req.request_type = 'PAYMENT_VOID'
       and not app.payment_shift_open((select p from public.payment p where p.id = v_req.payment_id)) then
        raise exception 'La caja del pago ya cerró: corresponde un ajuste autorizado por el dueño' using errcode = 'check_violation';
    end if;
    update public.authorization_request
       set status = p_decision, decided_by = v_uid, decided_at = now(), decision_note = nullif(btrim(p_note), '')
     where id = p_request_id;
    return jsonb_build_object('id', p_request_id, 'status', p_decision, 'decidedBy', v_uid);
end $$;


-- 2. Revisar retiros y gastos (cuerpo vigente de 1b, con la excepción del dueño).
create or replace function public.review_cash_movement(p_id uuid, p_movement_id uuid, p_decision text, p_note text)
    returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_prev public.cash_movement_review;
    v_move public.cash_movement;
    v_result text;
begin
    if not app.is_staff() then
        raise exception 'Solo supervisora o dueño revisan retiros y gastos' using errcode = 'insufficient_privilege';
    end if;
    if p_id is null or p_movement_id is null then
        raise exception 'Faltan datos' using errcode = 'invalid_parameter_value';
    end if;
    if p_decision is null or p_decision not in ('APPROVED', 'REJECTED') then
        raise exception 'Decisión inválida' using errcode = 'invalid_parameter_value';
    end if;
    if length(btrim(coalesce(p_note, ''))) < 3 then
        raise exception 'Falta la nota de la revisión' using errcode = 'invalid_parameter_value';
    end if;

    select * into v_prev from public.cash_movement_review where id = p_id;
    if found then
        if v_prev.movement_id = p_movement_id and v_prev.decision = p_decision and v_prev.reviewed_by = v_uid then
            return jsonb_build_object('id', v_prev.id, 'movementId', v_prev.movement_id,
                                      'decision', v_prev.decision, 'duplicate', true);
        end if;
        raise exception 'Identificador de revisión reutilizado' using errcode = 'unique_violation';
    end if;

    select * into v_move from public.cash_movement where id = p_movement_id;
    if not found then
        raise exception 'Movimiento inexistente' using errcode = 'no_data_found';
    end if;
    select o.result into v_result from public.operation o where o.id = v_move.operation_id;
    if v_result is distinct from 'CONFLICT' then
        raise exception 'Este movimiento no está en revisión' using errcode = 'check_violation';
    end if;
    -- Dueño: también revisa sus propios movimientos.
    if not app.is_owner() and (v_move.submitted_by = v_uid or v_move.user_id = v_uid) then
        raise exception 'Nadie revisa su propio movimiento' using errcode = 'insufficient_privilege';
    end if;
    if exists (select 1 from public.cash_movement_review r where r.movement_id = p_movement_id) then
        raise exception 'El movimiento ya fue revisado' using errcode = 'check_violation';
    end if;

    insert into public.cash_movement_review (id, movement_id, decision, note, reviewed_by)
    values (p_id, p_movement_id, p_decision, btrim(p_note), v_uid);
    return jsonb_build_object('id', p_id, 'movementId', p_movement_id, 'decision', p_decision, 'duplicate', false);
end $$;


-- 3. Conciliar pagos electrónicos (cuerpo vigente de 1b, con la excepción del dueño).
create or replace function public.reconcile_payment(p_id uuid, p_payment_id uuid, p_result text, p_note text)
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
    -- Dueño: también concilia los cobros que registró él mismo.
    if not app.is_owner() and v_pay.user_id = v_uid then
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


commit;

select 'dueño con acceso total a lo suyo' as resultado;
