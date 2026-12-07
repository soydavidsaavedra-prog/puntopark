-- P21 (migración 20261029000100, aplicada en DEV el 29-10-2026). Es la versión de bca4eb5, la
-- que DEV tiene en esta versión; la vigencia de 24 h llega en 20261029000300. Va después de
-- P19 y P20. Reversión de P21 + vigencia: propuestas/revertir_p21.sql.
--
-- Problema (auditoría del 29-10-2026):
--   1. Las reglas de autorización solo se podían escribir con SQL o directo sobre la tabla:
--      el panel no tenía cómo editarlas y nada validaba el tipo.
--   2. request_authorization aceptaba cualquier combinación de tipo y objetivo (una
--      anulación de pago sin pago, una corrección sin la patente nueva) y fallaba con un
--      error de clave foránea si la estadía todavía no había llegado al servidor.
--   3. Una operación marcada AUTHORIZED se aceptaba si existía CUALQUIER solicitud autorizada
--      del mismo tipo para esa estadía o pago: no se sabía qué solicitud la autorizó, la
--      misma autorización servía para varias operaciones, y una corrección autorizada a
--      «AB1234» servía para poner cualquier otra patente.
--   4. No existía el estado «aplicada» ni el vencimiento de las solicitudes sin decidir.
--   5. El panel no tenía un reporte de cierre por turno: solo totales sueltos.
--
-- Qué agrega o cambia (no borra datos ni tablas; no cambia permisos de tablas existentes):
--   0. public.authorization_application: un hecho por solicitud usada, con la operación que
--      la usó. Solo inserciones (la función de ingesta), inmutable y auditada.
--   1. app.authorization_effective_status: APPLIED si se usó; EXPIRED si sigue pendiente
--      después de 24 horas; si no, el estado guardado.
--   2. public.set_authorization_rule(tipo, bool): solo el dueño activo; deja quién y cuándo.
--   3. public.request_authorization (misma firma): valida tipo y objetivo, devuelve
--      DEFERRED si la estadía o el pago aún no llegan (el teléfono reintenta), rechaza una
--      segunda solicitud viva para lo mismo, exige teléfono activo si se informa.
--   4. public.decide_authorization (misma firma): además, no decide una solicitud vencida.
--   5b. public.authorization_requests_page(...): la bandeja del panel, filtrada y paginada en el servidor.
--   5. public.authorization_requests_view(ids): solicitudes con el estado efectivo. Personal:
--      todas; los demás: las suyas (igual que la tabla).
--   6. app.ingest_one_v2: STAY_VOIDED, STAY_PLATE_CORRECTED y PAYMENT_VOIDED con
--      authorization = AUTHORIZED deben traer en el payload `authorizationRequestId`, y esa
--      solicitud debe ser del mismo tipo, del mismo registro, de quien envía, del mismo
--      teléfono, estar AUTHORIZED y sin usar (y, en la corrección, con la misma patente
--      nueva). Al aceptarse, la solicitud queda usada por esa operación. El resto del cuerpo
--      es el de P19 sin cambios.
--   7. public.shift_close_report(turno): reporte de cierre detallado de una caja (cabecera,
--      vehículos, desglose, detalle por estadía, conciliación y atribución).
--
--   8. Políticas del dueño (29-10-2026, tarde):
--      a. EXIT_WITH_BALANCE: solo el dueño la decide (ni la regla editable lo delega) y la
--         solicitud trae el saldo máximo autorizado (maxBalanceClp). Una salida con saldo
--         (STAY_CLOSED con balanceClp > 0) se acepta si la envía el dueño, o si nombra una
--         solicitud EXIT_WITH_BALANCE autorizada, sin usar, de quien envía, del mismo teléfono
--         y con saldo ≤ al autorizado. Si no, la salida se refleja igual (el vehículo ya salió)
--         pero en CONFLICT con incidencia UNAUTHORIZED_EXIT_WITH_BALANCE.
--      b. PAYMENT_VOID solo mientras la caja del pago esté abierta: no se pide, no se decide
--         ni se aplica con la caja cerrada (o sin caja); pasa a ser un ajuste del dueño.
--         Si llega igual: CONFLICT sin aplicar, incidencia PAYMENT_VOID_AFTER_CLOSE.
--      c. SPECIAL_TICKET_VOIDED solo del dueño: de otro rol se guarda en CONFLICT, NO se
--         aplica (el ticket sigue vigente en el servidor) y queda la incidencia.
--      d. Patente duplicada: la excepción (con motivo) solo la hace supervisora o dueño con
--         su sesión; se acepta y deja incidencia AUTHORIZED_DUPLICATE_PLATE para auditoría.
--         Con motivo pero de un empleado: la estadía se guarda (continuidad del vehículo) en
--         CONFLICT con incidencia DUPLICATE_ACTIVE_PLATE.
--
-- Compatibilidad: ningún APK publicado envía AUTHORIZED (las acciones sensibles viajan
-- como REQUIRED_NOT_REQUESTED, que sigue igual: conflicto con incidencia). Lo único que
-- cambia de comportamiento es una operación AUTHORIZED sin authorizationRequestId, que
-- pasa de aceptarse a rechazarse ('falta_authorizationRequestId').
--
-- Revertir: propuestas/revertir_p21.sql.

-- Tipos de incidencia nuevos (8). La reversión los conserva: puede haber incidencias de
-- esos tipos y no se borran datos.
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
    'ELECTRONIC_PAYMENT_NOT_RECEIVED',
    -- P21
    'UNAUTHORIZED_EXIT_WITH_BALANCE', 'PAYMENT_VOID_AFTER_CLOSE', 'AUTHORIZED_DUPLICATE_PLATE'));

-- ¿La caja en la que se registró el pago sigue abierta? Sin caja (pagos anteriores a las
-- cajas) cuenta como cerrada: no hay turno abierto que lo contenga.
create function app.payment_shift_open(p_pay public.payment) returns boolean
    language sql stable security definer set search_path = '' as $$
    select exists (select 1 from public.shift s where s.id::text = p_pay.shift_ref and s.status = 'OPEN')
$$;
revoke all on function app.payment_shift_open(public.payment) from public;

-- ───────────────────────── 0. Autorizaciones usadas ─────────────────────────

create table public.authorization_application (
    -- id = la solicitud usada (se llama id para que audit_row lo registre).
    id           uuid primary key references public.authorization_request (id) on delete restrict,
    operation_id uuid not null unique references public.operation (id) on delete restrict,
    applied_at   timestamptz not null default now()
);

revoke all on public.authorization_application from public, anon, authenticated;
grant select on public.authorization_application to authenticated;
alter table public.authorization_application enable row level security;
-- Mismas reglas que la solicitud: personal, todas; los demás, las de sus solicitudes.
create policy authorization_application_select on public.authorization_application for select to authenticated
    using (app.is_staff()
           or (app.is_member() and exists (select 1 from public.authorization_request r
                                           where r.id = authorization_application.id and r.requested_by = auth.uid())));

create trigger authorization_application_no_delete before delete on public.authorization_application
    for each row execute function app.forbid_delete();
create trigger authorization_application_no_truncate before truncate on public.authorization_application
    for each statement execute function app.forbid_delete();
create trigger authorization_application_immutable before update on public.authorization_application
    for each row execute function app.forbid_update();
create trigger authorization_application_audit after insert or update on public.authorization_application
    for each row execute function app.audit_row();

-- ───────────────────────── 1. Estado efectivo ─────────────────────────

-- Plazo para decidir una solicitud. Pasado este, queda vencida y hay que pedirla de nuevo.
create function app.authorization_ttl() returns interval
    language sql immutable set search_path = '' as $$ select interval '24 hours' $$;

create function app.authorization_effective_status(p_req public.authorization_request) returns text
    language sql stable security definer set search_path = '' as $$
    select case
        when exists (select 1 from public.authorization_application a where a.id = p_req.id) then 'APPLIED'
        when p_req.status = 'PENDING_AUTHORIZATION' and p_req.requested_at < now() - app.authorization_ttl() then 'EXPIRED'
        else p_req.status end
$$;
revoke all on function app.authorization_ttl(), app.authorization_effective_status(public.authorization_request) from public;

-- ───────────────────────── 2. Reglas editables por el dueño ─────────────────────────

-- Crea o cambia la regla de un tipo. Solo el dueño activo. Queda a su nombre y con la hora
-- del servidor; el cambio queda en audit_log (la tabla ya está auditada).
create function public.set_authorization_rule(p_type text, p_supervisor_may_decide boolean) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_rule public.authorization_rule;
begin
    if not app.is_owner() then
        raise exception 'Solo el dueño cambia las reglas de autorización' using errcode = 'insufficient_privilege';
    end if;
    if p_type is null or p_type not in ('STAY_VOID', 'STAY_PLATE_CORRECTION', 'PAYMENT_VOID', 'EXIT_WITH_BALANCE') then
        raise exception 'Tipo de solicitud desconocido' using errcode = 'invalid_parameter_value';
    end if;
    if p_supervisor_may_decide is null then
        raise exception 'Falta la decisión de la regla' using errcode = 'invalid_parameter_value';
    end if;
    -- Por ahora la salida con saldo la autoriza solo el dueño: no se delega.
    if p_type = 'EXIT_WITH_BALANCE' and p_supervisor_may_decide then
        raise exception 'La salida con saldo la autoriza solo el dueño' using errcode = 'check_violation';
    end if;
    insert into public.authorization_rule (request_type, supervisor_may_decide, updated_by, updated_at)
    values (p_type, p_supervisor_may_decide, v_uid, now())
    on conflict (request_type) do update
        set supervisor_may_decide = excluded.supervisor_may_decide, updated_by = v_uid, updated_at = now()
    returning * into v_rule;
    return jsonb_build_object('requestType', v_rule.request_type, 'supervisorMayDecide', v_rule.supervisor_may_decide,
                              'updatedBy', v_rule.updated_by, 'updatedAt', v_rule.updated_at);
end $$;

-- ───────────────────────── 3. Pedir una autorización ─────────────────────────

-- Misma firma que antes. Idempotente por p_id (misma persona). Valida que el tipo tenga su
-- objetivo y que el objetivo admita la acción. Si la estadía o el pago aún no llegan al
-- servidor (el teléfono los tiene en la cola), devuelve DEFERRED sin guardar nada.
create or replace function public.request_authorization(
    p_id uuid, p_type text, p_stay_id uuid, p_payment_id uuid, p_reason text,
    p_payload jsonb default '{}'::jsonb, p_device_id uuid default null) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_prev public.authorization_request;
    v_stay public.stay;
    v_pay public.payment;
    v_payload jsonb := coalesce(p_payload, '{}'::jsonb);
begin
    if app.current_member_role() is null then
        raise exception 'Cuenta sin acceso' using errcode = 'insufficient_privilege';
    end if;
    if p_id is null then
        raise exception 'Falta el identificador de la solicitud' using errcode = 'invalid_parameter_value';
    end if;
    select * into v_prev from public.authorization_request where id = p_id;
    if found then
        if v_prev.requested_by <> v_uid then
            raise exception 'Identificador de solicitud ya usado' using errcode = 'unique_violation';
        end if;
        return jsonb_build_object('id', p_id, 'status', app.authorization_effective_status(v_prev));
    end if;

    if p_type is null or p_type not in ('STAY_VOID', 'STAY_PLATE_CORRECTION', 'PAYMENT_VOID', 'EXIT_WITH_BALANCE') then
        raise exception 'Tipo de solicitud desconocido' using errcode = 'invalid_parameter_value';
    end if;
    if length(btrim(coalesce(p_reason, ''))) not between 3 and 500 then
        raise exception 'El motivo debe tener entre 3 y 500 caracteres' using errcode = 'invalid_parameter_value';
    end if;
    if jsonb_typeof(v_payload) <> 'object' then
        raise exception 'Datos de la solicitud inválidos' using errcode = 'invalid_parameter_value';
    end if;
    if p_device_id is not null and not exists (select 1 from public.device d where d.id = p_device_id and d.active) then
        raise exception 'Dispositivo no registrado o desactivado' using errcode = 'insufficient_privilege';
    end if;

    if p_type = 'PAYMENT_VOID' then
        if p_payment_id is null then
            raise exception 'La anulación de un pago necesita el pago' using errcode = 'invalid_parameter_value';
        end if;
        select * into v_pay from public.payment where id = p_payment_id;
        if not found then
            return jsonb_build_object('id', p_id, 'status', 'DEFERRED', 'note', 'cobro_aun_no_recibido');
        end if;
        if p_stay_id is not null and p_stay_id <> v_pay.stay_id then
            raise exception 'El pago no es de esa estadía' using errcode = 'invalid_parameter_value';
        end if;
        if v_pay.status <> 'CONFIRMED' then
            raise exception 'El pago ya está anulado' using errcode = 'check_violation';
        end if;
        if not app.payment_shift_open(v_pay) then
            raise exception 'La caja del pago ya cerró: corresponde un ajuste autorizado por el dueño' using errcode = 'check_violation';
        end if;
        select * into v_stay from public.stay where id = v_pay.stay_id;
    else
        if p_stay_id is null or p_payment_id is not null then
            raise exception 'Esta solicitud es sobre una estadía, sin pago' using errcode = 'invalid_parameter_value';
        end if;
        select * into v_stay from public.stay where id = p_stay_id;
        if not found then
            return jsonb_build_object('id', p_id, 'status', 'DEFERRED', 'note', 'estancia_aun_no_recibida');
        end if;
        if v_stay.status <> 'ACTIVE' then
            raise exception 'La estadía ya no está activa' using errcode = 'check_violation';
        end if;
        if p_type = 'STAY_PLATE_CORRECTION' then
            if length(coalesce(v_payload ->> 'plateAfter', '')) not between 1 and 12 then
                raise exception 'Falta la patente corregida' using errcode = 'invalid_parameter_value';
            end if;
            if v_payload ->> 'plateAfter' = v_stay.plate then
                raise exception 'La patente corregida es igual a la actual' using errcode = 'invalid_parameter_value';
            end if;
        elsif p_type = 'EXIT_WITH_BALANCE' then
            if coalesce(v_payload ->> 'maxBalanceClp', '') !~ '^[1-9][0-9]{0,11}$' then
                raise exception 'Falta el saldo máximo a autorizar' using errcode = 'invalid_parameter_value';
            end if;
        end if;
    end if;

    -- Una sola solicitud viva (pendiente sin vencer, o autorizada sin usar) por acción y registro.
    if exists (select 1 from public.authorization_request r
               where r.request_type = p_type
                 and r.stay_id is not distinct from v_stay.id
                 and r.payment_id is not distinct from v_pay.id
                 and app.authorization_effective_status(r) in ('PENDING_AUTHORIZATION', 'AUTHORIZED')) then
        raise exception 'Ya hay una solicitud en curso para este registro' using errcode = 'unique_violation';
    end if;

    insert into public.authorization_request (id, request_type, stay_id, payment_id, reason, payload, requested_by, device_id)
    values (p_id, p_type, v_stay.id, v_pay.id, btrim(p_reason), v_payload, v_uid, p_device_id);
    return jsonb_build_object('id', p_id, 'status', 'PENDING_AUTHORIZATION');
end $$;

-- ───────────────────────── 4. Decidir ─────────────────────────

-- Igual que antes (dueño: todo; supervisora: los tipos que habilitó el dueño; nadie decide
-- lo que pidió; una sola vez) y además: una solicitud vencida ya no se decide.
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
    if v_req.requested_by = v_uid then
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

-- ───────────────────────── 5. Solicitudes con su estado efectivo ─────────────────────────

-- Personal: todas; los demás: las suyas. Con p_ids, solo esas (como mucho 200); sin él, las
-- 200 más recientes.
create function public.authorization_requests_view(p_ids uuid[] default null)
    returns table (id uuid, request_type text, stay_id uuid, payment_id uuid, reason text, payload jsonb,
                   requested_by uuid, requested_at timestamptz, device_id uuid, status text, stored_status text,
                   expires_at timestamptz, decided_by uuid, decided_at timestamptz, decision_note text,
                   applied_at timestamptz, applied_operation_id uuid)
    language sql stable security definer set search_path = '' as $$
    select r.id, r.request_type, r.stay_id, r.payment_id, r.reason, r.payload, r.requested_by, r.requested_at,
           r.device_id, app.authorization_effective_status(r), r.status, r.requested_at + app.authorization_ttl(),
           r.decided_by, r.decided_at, r.decision_note, a.applied_at, a.operation_id
    from public.authorization_request r
    left join public.authorization_application a on a.id = r.id
    where (app.is_staff() or (app.is_member() and r.requested_by = auth.uid()))
      and (p_ids is null or r.id = any ((p_ids)[1:200]))
    order by r.requested_at desc, r.id
    limit 200
$$;

-- Para el panel: solo personal. Filtra en el servidor por estado efectivo, tipo y fecha de
-- creación (p_from incluido, p_to excluido: el panel manda el inicio del día siguiente para no
-- perder el final del día). Pagina con p_limit/p_offset (como mucho 200) y devuelve el total
-- del filtro en cada fila. Nombres, matrícula y monto se leen aquí para no exponer tablas.
create function public.authorization_requests_page(p_status text default null, p_type text default null,
                                                   p_from timestamptz default null, p_to timestamptz default null,
                                                   p_limit integer default 50, p_offset integer default 0)
    returns table (id uuid, request_type text, stay_id uuid, payment_id uuid, reason text, payload jsonb,
                   requested_by uuid, requester_name text, requested_at timestamptz, device_id uuid, status text,
                   stored_status text, expires_at timestamptz, decided_by uuid, decider_name text,
                   decided_at timestamptz, decision_note text, applied_at timestamptz, applied_operation_id uuid,
                   stay_plate text, stay_public_code text, payment_amount_clp bigint, payment_method_name text,
                   total_count bigint)
    language plpgsql stable security definer set search_path = '' as $$
begin
    if not app.is_staff() then
        raise exception 'Solo el personal ve las solicitudes' using errcode = '42501';
    end if;
    if p_limit is null or p_limit not between 1 and 200 or p_offset is null or p_offset < 0 then
        raise exception 'Paginación inválida' using errcode = '22023';
    end if;
    if p_from is not null and p_to is not null and p_to <= p_from then
        raise exception 'El fin del periodo debe ser posterior al inicio' using errcode = '22023';
    end if;
    return query
    with base as (
        select r.*, app.authorization_effective_status(r) as eff, a.applied_at as app_at, a.operation_id as app_op
          from public.authorization_request r
          left join public.authorization_application a on a.id = r.id
         where (p_from is null or r.requested_at >= p_from)
           and (p_to is null or r.requested_at < p_to)
           and (p_type is null or r.request_type = p_type)
    )
    select b.id, b.request_type, b.stay_id, b.payment_id, b.reason, b.payload, b.requested_by, rq.display_name,
           b.requested_at, b.device_id, b.eff, b.status, b.requested_at + app.authorization_ttl(), b.decided_by,
           dc.display_name, b.decided_at, b.decision_note, b.app_at, b.app_op,
           coalesce(s.plate, ps.plate), coalesce(s.public_code, ps.public_code), p.amount_clp, p.method_name,
           count(*) over ()
      from base b
      left join public.profile rq on rq.id = b.requested_by
      left join public.profile dc on dc.id = b.decided_by
      left join public.stay s on s.id = b.stay_id
      left join public.payment p on p.id = b.payment_id
      left join public.stay ps on ps.id = p.stay_id
     where p_status is null or b.eff = p_status
     order by b.requested_at desc, b.id
     limit p_limit offset p_offset;
end
$$;

-- ¿La operación puede usar la solicitud que nombra? null = sí; si no, la nota del rechazo.
-- Bloquea la solicitud: dos operaciones simultáneas con la misma autorización se ordenan y
-- la segunda la ve usada.
create function app.authorization_error(p_payload jsonb, p_op_type text, p_stay uuid, p_payment uuid,
                                        p_device uuid, p_uid uuid) returns text
    language plpgsql security definer set search_path = '' as $$
declare
    v_req public.authorization_request;
    v_type text := case p_op_type when 'STAY_VOIDED' then 'STAY_VOID'
                                  when 'STAY_PLATE_CORRECTED' then 'STAY_PLATE_CORRECTION'
                                  when 'PAYMENT_VOIDED' then 'PAYMENT_VOID'
                                  when 'STAY_CLOSED' then 'EXIT_WITH_BALANCE' end;
begin
    if not app.j_uuid(p_payload, 'authorizationRequestId') then
        return 'falta_authorizationRequestId';
    end if;
    select * into v_req from public.authorization_request
     where id = (p_payload ->> 'authorizationRequestId')::uuid for update;
    if not found then
        return 'autorizacion_inexistente';
    elsif v_req.request_type is distinct from v_type then
        return 'autorizacion_de_otro_tipo';
    elsif (v_type = 'PAYMENT_VOID' and v_req.payment_id is distinct from p_payment)
          or (v_type <> 'PAYMENT_VOID' and v_req.stay_id is distinct from p_stay) then
        return 'autorizacion_de_otro_registro';
    elsif v_req.requested_by <> p_uid then
        return 'autorizacion_de_otra_persona';
    elsif v_req.device_id is not null and v_req.device_id <> p_device then
        return 'autorizacion_de_otro_telefono';
    elsif exists (select 1 from public.authorization_application a where a.id = v_req.id) then
        return 'autorizacion_ya_usada';
    elsif v_req.status <> 'AUTHORIZED' then
        return 'autorizacion_no_vigente';
    elsif v_type = 'STAY_PLATE_CORRECTION' and v_req.payload ->> 'plateAfter' is distinct from p_payload ->> 'plateAfter' then
        return 'patente_distinta_a_la_autorizada';
    elsif v_type = 'EXIT_WITH_BALANCE'
          and (p_payload ->> 'balanceClp')::bigint > (v_req.payload ->> 'maxBalanceClp')::bigint then
        return 'saldo_mayor_al_autorizado';
    end if;
    return null;
end $$;
revoke all on function app.authorization_error(jsonb, text, uuid, uuid, uuid, uuid) from public;

-- ───────────────────────── 6. Ingesta ─────────────────────────

-- Cuerpo de P19 (20261028000600) más las líneas marcadas «P21».
create or replace function app.ingest_one_v2(p_uid uuid, p_device uuid, p_op jsonb) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_id uuid := (p_op ->> 'operationId')::uuid;
    v_type text := p_op ->> 'type';
    v_payload jsonb;
    v_hash text;
    v_prev public.operation;
    v_cause public.operation;
    v_actor uuid;
    v_claimed text := nullif(p_op ->> 'actorUserRef', '');
    v_auth text := coalesce(p_op ->> 'authorization', 'NOT_REQUIRED');
    v_stay_id uuid;
    v_stay public.stay;
    v_result text := 'ACCEPTED';
    v_note text;
    v_incident text;
    v_incident_text text;
    v_payment_id uuid;
    v_kind text;
    v_verif text;
    -- v2
    v_is_stay_op boolean;
    v_apply boolean := true;
    v_pay public.payment;
    v_shift public.shift;
    v_ticket public.special_ticket_issue;
    v_shift_id uuid;
    v_ticket_id uuid;
    -- P19
    v_investigated uuid;
    -- P21
    v_auth_request uuid;
    v_role text := (select pr.role from public.profile pr where pr.id = p_uid and pr.active);
    v_close_anyway boolean := false;
begin
    -- El payload llega como objeto o como el texto JSON guardado en Room.
    v_payload := case jsonb_typeof(p_op -> 'payload')
                     when 'string' then (p_op ->> 'payload')::jsonb
                     else p_op -> 'payload' end;
    if v_payload is null or jsonb_typeof(v_payload) <> 'object' then
        return jsonb_build_object('operationId', v_id, 'status', 'REJECTED', 'note', 'payload_invalido');
    end if;
    v_hash := md5((p_op - 'payload' || jsonb_build_object('payload', v_payload))::text);

    -- 1. Idempotencia: el mismo operationId nunca se aplica dos veces.
    select * into v_prev from public.operation where id = v_id;
    if found then
        if v_prev.payload_hash = v_hash and v_prev.device_id = p_device then
            return jsonb_build_object('operationId', v_id,
                'status', case v_prev.result when 'ACCEPTED' then 'DUPLICATE' else v_prev.result end,
                'note', v_prev.result_note);
        end if;
        return jsonb_build_object('operationId', v_id, 'status', 'REJECTED', 'note', 'operation_id_reutilizado');
    end if;

    -- 2. Autor: solo se acepta el usuario autenticado que envía.
    if v_claimed is null then
        v_actor := null;
    elsif v_claimed = p_uid::text then
        v_actor := p_uid;
    else
        return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'autor_distinto_de_la_sesion');
    end if;

    -- 3. Orden causal: la operación previa debe haber llegado y no estar rechazada.
    if p_op ->> 'causationOperationId' is not null then
        select * into v_cause from public.operation where id = (p_op ->> 'causationOperationId')::uuid;
        if not found then
            return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'falta_operacion_previa');
        end if;
        if v_cause.result = 'REJECTED' then
            v_result := 'REJECTED'; v_note := 'operacion_previa_rechazada';
        end if;
    end if;

    if (p_op ->> 'schemaVersion')::int <> 1 then
        v_result := 'REJECTED'; v_note := 'version_de_esquema_no_soportada';
    end if;

    -- Turnos, caja y tickets especiales no pertenecen a una estancia (no traen stayUuid).
    v_is_stay_op := v_type not in ('SHIFT_OPENED', 'SHIFT_CLOSED', 'CASH_MOVEMENT_REGISTERED',
                                   'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET_VOIDED');

    -- Forma del payload de los tipos v2 (antes de convertir nada).
    if v_result = 'ACCEPTED' then
        v_note := app.payload_v2_error(v_type, p_op, v_payload);
        if v_note is not null then
            v_result := 'REJECTED';
        end if;
    end if;

    if v_is_stay_op then
        -- v1 (en PAYMENT_VOIDED un stayUuid mal formado ya quedó REJECTED arriba: no se convierte).
        v_stay_id := case when v_type = 'PAYMENT_VOIDED' and not app.j_uuid(v_payload, 'stayUuid') then null
                          else (v_payload ->> 'stayUuid')::uuid end;
        if v_stay_id is null then
            v_result := 'REJECTED'; v_note := coalesce(v_note, 'falta_stayUuid');
        end if;
        select * into v_stay from public.stay where id = v_stay_id;
    end if;

    -- 4. Decidir el resultado antes de escribir (operation es inmutable).
    if v_result = 'ACCEPTED' then
        case v_type
        -- v1 ───────────────────────────────────────────────
        when 'STAY_ENTRY_REGISTERED' then
            if v_stay.id is not null then
                v_result := 'REJECTED'; v_note := 'estancia_ya_existe';
            elsif exists (select 1 from public.stay s
                          where s.public_code = v_payload ->> 'publicCode' and s.entry_device_id <> p_device) then
                v_result := 'CONFLICT'; v_note := 'codigo_publico_repetido_en_otro_telefono';
                v_incident := 'DUPLICATE_PUBLIC_CODE';
            elsif exists (select 1 from public.stay s where s.plate = v_payload ->> 'plate' and s.status = 'ACTIVE') then
                -- P21: la excepción de patente duplicada es de supervisora o dueño, con motivo,
                -- y siempre deja incidencia. La estadía se guarda igual (el vehículo está dentro).
                if nullif(v_payload ->> 'duplicateReason', '') is null then
                    v_result := 'CONFLICT'; v_note := 'patente_ya_activa';
                    v_incident := 'DUPLICATE_ACTIVE_PLATE';
                elsif v_role in ('SUPERVISOR', 'OWNER') then
                    v_note := 'patente_duplicada_autorizada';
                    v_incident := 'AUTHORIZED_DUPLICATE_PLATE';
                else
                    v_result := 'CONFLICT'; v_note := 'patente_duplicada_sin_autorizacion';
                    v_incident := 'DUPLICATE_ACTIVE_PLATE';
                end if;
            end if;

        when 'PAYMENT_REGISTERED' then
            v_payment_id := (v_payload ->> 'paymentUuid')::uuid;
            v_kind := v_payload ->> 'methodKind';
            v_verif := case v_kind when 'CASH' then 'CASH_RECEIVED'
                                   when 'ELECTRONIC' then 'DECLARED_UNVERIFIED'
                                   else 'UNCLASSIFIED' end;
            if v_stay.id is null then
                return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'estancia_aun_no_recibida');
            elsif v_payment_id is null or v_payment_id <> (p_op ->> 'entityUuid')::uuid then
                v_result := 'REJECTED'; v_note := 'paymentUuid_invalido';
            elsif exists (select 1 from public.payment where id = v_payment_id) then
                v_result := 'REJECTED'; v_note := 'cobro_ya_existe';
            elsif v_payload ->> 'verification' is distinct from v_verif then
                v_result := 'REJECTED'; v_note := 'verificacion_no_permitida';
            elsif v_stay.status = 'VOIDED' then
                v_result := 'CONFLICT'; v_note := 'cobro_de_estancia_anulada';
                v_incident := 'PAYMENT_ON_VOIDED_STAY';
            -- P19: con un pago electrónico no recibido en esta estadía no se cobra de nuevo al
            -- cliente, salvo un nuevo intento habilitado explícitamente; si el pago se recibió,
            -- nunca. El cobro NO se crea; la operación guarda la evidencia y la incidencia apunta
            -- al pago investigado.
            elsif exists (select 1 from app.charge_block(v_stay.id)) then
                select b.payment_id, b.note into v_investigated, v_note from app.charge_block(v_stay.id) b;
                v_result := 'CONFLICT'; v_apply := false;
                v_incident := 'POSSIBLE_DOUBLE_CHARGE';
            elsif exists (select 1 from public.payment p
                          where p.stay_id = v_stay.id and p.status = 'CONFIRMED' and p.device_id <> p_device
                            -- P19: el pago no recibido con nuevo intento habilitado no cuenta.
                            and not exists (select 1 from public.payment_retry_authorization a where a.payment_id = p.id)) then
                v_result := 'CONFLICT'; v_note := 'posible_cobro_doble';
                v_incident := 'POSSIBLE_DOUBLE_CHARGE';
            end if;

        when 'STAY_CLOSED' then
            if v_stay.id is null then
                return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'estancia_aun_no_recibida');
            elsif v_stay.status = 'CLOSED' then
                v_result := 'CONFLICT'; v_note := 'estancia_ya_cerrada'; v_incident := 'DOUBLE_CLOSE';
            elsif v_stay.status = 'VOIDED' then
                v_result := 'CONFLICT'; v_note := 'cierre_de_estancia_anulada'; v_incident := 'CLOSE_AFTER_VOID';
            -- P21: salida con saldo. Del dueño, o con su autorización exacta; si no, se refleja
            -- (el vehículo ya salió) en conflicto con incidencia.
            elsif coalesce((v_payload ->> 'balanceClp')::bigint, 0) > 0 and v_role is distinct from 'OWNER' then
                if v_auth = 'AUTHORIZED' then
                    v_note := app.authorization_error(v_payload, v_type, v_stay.id, null, p_device, p_uid);
                end if;
                if v_auth = 'AUTHORIZED' and v_note is null then
                    v_auth_request := (v_payload ->> 'authorizationRequestId')::uuid;
                else
                    v_result := 'CONFLICT'; v_close_anyway := true;
                    v_note := 'salida_con_saldo_sin_autorizacion' || coalesce(': ' || v_note, '');
                    v_incident := 'UNAUTHORIZED_EXIT_WITH_BALANCE';
                end if;
            end if;

        when 'STAY_VOIDED', 'STAY_PLATE_CORRECTED' then
            if v_stay.id is null then
                return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'estancia_aun_no_recibida');
            elsif v_stay.status = 'VOIDED' then
                v_result := 'CONFLICT'; v_note := 'estancia_ya_anulada';
            elsif v_type = 'STAY_PLATE_CORRECTED' and v_stay.plate <> v_payload ->> 'plateBefore' then
                v_result := 'CONFLICT'; v_note := 'patente_anterior_no_coincide';
                v_incident := 'PLATE_CORRECTION_MISMATCH';
            elsif v_auth = 'AUTHORIZED' then
                -- P21: la operación nombra la solicitud exacta que la autoriza, y la usa una vez.
                v_note := app.authorization_error(v_payload, v_type, v_stay.id, null, p_device, p_uid);
                if v_note is not null then
                    v_result := 'REJECTED';
                else
                    v_auth_request := (v_payload ->> 'authorizationRequestId')::uuid;
                end if;
            elsif v_auth = 'REQUIRED_NOT_REQUESTED' then
                v_result := 'CONFLICT'; v_note := 'accion_sensible_sin_autorizacion';
                v_incident := case v_type when 'STAY_VOIDED' then 'UNAUTHORIZED_VOID'
                                          else 'UNAUTHORIZED_PLATE_CORRECTION' end;
            else
                v_result := 'REJECTED'; v_note := 'accion_sensible_no_autorizada';
            end if;

        -- v2 ───────────────────────────────────────────────
        when 'PAYMENT_VOIDED' then
            -- Acción sensible: mismas reglas de autorización que STAY_VOIDED.
            v_payment_id := (v_payload ->> 'paymentUuid')::uuid;
            select * into v_pay from public.payment where id = v_payment_id;
            if v_pay.id is null then
                if exists (select 1 from public.operation o
                           where o.entity_id = v_payment_id and o.type = 'PAYMENT_REGISTERED'
                             and (o.result = 'REJECTED'
                                  or o.result_note in ('cobro_con_pago_en_investigacion', 'cobro_con_pago_recibido', 'reintento_ya_usado'))) then
                    v_result := 'REJECTED'; v_note := 'cobro_rechazado';
                else
                    -- El cobro llegará después (p. ej. quedó diferido): reintentar.
                    return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'cobro_aun_no_recibido');
                end if;
            elsif v_pay.stay_id <> v_stay_id then
                v_result := 'REJECTED'; v_note := 'stayUuid_invalido';
            elsif v_pay.amount_clp <> (v_payload ->> 'amountClp')::bigint then
                v_result := 'REJECTED'; v_note := 'amountClp_invalido';
            elsif v_pay.status = 'VOIDED' or exists (select 1 from public.payment_void w where w.payment_id = v_pay.id) then
                v_result := 'CONFLICT'; v_note := 'cobro_ya_anulado'; v_apply := false;
            -- P19: un pago confirmado como no recibido conserva su registro original: no se anula.
            elsif exists (select 1 from public.payment_reconciliation r
                          where r.payment_id = v_pay.id and r.result = 'NOT_RECEIVED') then
                v_result := 'CONFLICT'; v_note := 'cobro_en_investigacion'; v_apply := false;
            -- P21: con la caja del pago cerrada ya no se anula: corresponde un ajuste del dueño.
            elsif not app.payment_shift_open(v_pay) then
                v_result := 'CONFLICT'; v_note := 'caja_del_pago_cerrada'; v_apply := false;
                v_incident := 'PAYMENT_VOID_AFTER_CLOSE';
            elsif v_auth = 'AUTHORIZED' then
                -- P21: igual que en STAY_VOIDED.
                v_note := app.authorization_error(v_payload, v_type, v_stay_id, v_pay.id, p_device, p_uid);
                if v_note is not null then
                    v_result := 'REJECTED';
                else
                    v_auth_request := (v_payload ->> 'authorizationRequestId')::uuid;
                end if;
            elsif v_auth = 'REQUIRED_NOT_REQUESTED' then
                -- Ya ocurrió en el teléfono: se refleja, en conflicto y con incidencia.
                v_result := 'CONFLICT'; v_note := 'accion_sensible_sin_autorizacion';
                v_incident := 'UNAUTHORIZED_PAYMENT_VOID';
            else
                v_result := 'REJECTED'; v_note := 'accion_sensible_no_autorizada';
            end if;

        when 'SHIFT_OPENED' then
            v_shift_id := (v_payload ->> 'shiftUuid')::uuid;
            if exists (select 1 from public.shift s where s.id = v_shift_id) then
                v_result := 'REJECTED'; v_note := 'turno_ya_existe';
            elsif exists (select 1 from public.shift s where s.device_id = p_device and s.status = 'OPEN') then
                -- El teléfono no abre dos turnos; si pasa, se guarda (ya ocurrió) y se revisa.
                v_result := 'CONFLICT'; v_note := 'turno_anterior_abierto'; v_incident := 'SHIFT_OVERLAP';
            end if;

        when 'SHIFT_CLOSED' then
            v_shift_id := (v_payload ->> 'shiftUuid')::uuid;
            select * into v_shift from public.shift where id = v_shift_id;
            if v_shift.id is null then
                v_result := 'REJECTED'; v_note := 'turno_desconocido';
            elsif v_shift.device_id <> p_device then
                v_result := 'REJECTED'; v_note := 'turno_de_otro_telefono';
            elsif v_shift.status = 'CLOSED' then
                v_result := 'CONFLICT'; v_note := 'turno_ya_cerrado'; v_apply := false;
            elsif to_timestamp((v_payload ->> 'closedAt')::bigint / 1000.0) < v_shift.opened_at then
                v_result := 'REJECTED'; v_note := 'closedAt_invalido';
            -- P15: solo supervisora o dueño cierran caja. Ya ocurrió en el teléfono: se guarda y se revisa.
            elsif not exists (select 1 from public.profile pr
                              where pr.id = p_uid and pr.active and pr.role in ('SUPERVISOR', 'OWNER')) then
                v_result := 'CONFLICT'; v_note := 'cierre_de_caja_sin_permiso';
                v_incident := 'UNAUTHORIZED_SHIFT_CLOSE';
            end if;

        when 'CASH_MOVEMENT_REGISTERED' then
            v_shift_id := (v_payload ->> 'shiftUuid')::uuid;
            select * into v_shift from public.shift where id = v_shift_id;
            if exists (select 1 from public.cash_movement m where m.id = (v_payload ->> 'movementUuid')::uuid) then
                v_result := 'REJECTED'; v_note := 'movimiento_ya_existe';
            elsif v_shift.id is null then
                v_result := 'REJECTED'; v_note := 'turno_desconocido';
            elsif v_shift.device_id <> p_device then
                v_result := 'REJECTED'; v_note := 'turno_de_otro_telefono';
            elsif v_shift.status <> 'OPEN' then
                v_result := 'REJECTED'; v_note := 'turno_cerrado';
            -- P17: retiros y gastos solo de supervisora o dueño. Ya ocurrió en el teléfono:
            -- el movimiento se guarda, queda en CONFLICT con incidencia y alguien lo revisa.
            elsif v_payload ->> 'type' in ('WITHDRAWAL', 'EXPENSE')
                  and not exists (select 1 from public.profile pr
                                  where pr.id = p_uid and pr.active and pr.role in ('SUPERVISOR', 'OWNER')) then
                v_result := 'CONFLICT';
                if v_payload ->> 'type' = 'WITHDRAWAL' then
                    v_note := 'retiro_sin_permiso'; v_incident := 'UNAUTHORIZED_CASH_WITHDRAWAL';
                else
                    v_note := 'gasto_sin_permiso'; v_incident := 'UNAUTHORIZED_CASH_EXPENSE';
                end if;
            end if;

        when 'SPECIAL_TICKET_ISSUED' then
            v_ticket_id := (v_payload ->> 'issueUuid')::uuid;
            if exists (select 1 from public.special_ticket_issue t where t.id = v_ticket_id) then
                v_result := 'REJECTED'; v_note := 'ticket_ya_existe';
            elsif exists (select 1 from public.special_ticket_issue t
                          where t.code = v_payload ->> 'code' and t.issue_device_id = p_device) then
                v_result := 'REJECTED'; v_note := 'codigo_de_ticket_repetido';
            elsif exists (select 1 from public.special_ticket_issue t
                          where t.code = v_payload ->> 'code' and t.issue_device_id <> p_device)
               or exists (select 1 from public.stay s where s.public_code = v_payload ->> 'code') then
                -- Un código no puede significar dos cosas: se guarda y se revisa.
                v_result := 'CONFLICT'; v_note := 'codigo_de_ticket_repetido_en_otro_registro';
                v_incident := 'DUPLICATE_PUBLIC_CODE';
            end if;

        when 'SPECIAL_TICKET_VOIDED' then
            v_ticket_id := (v_payload ->> 'issueUuid')::uuid;
            select * into v_ticket from public.special_ticket_issue where id = v_ticket_id;
            if v_ticket.id is null then
                v_result := 'REJECTED'; v_note := 'ticket_desconocido';
            elsif v_ticket.issue_device_id <> p_device then
                v_result := 'REJECTED'; v_note := 'ticket_de_otro_telefono';
            elsif v_ticket.status = 'VOIDED' then
                v_result := 'CONFLICT'; v_note := 'ticket_ya_anulado'; v_apply := false;
            -- P21: anular un ticket especial es solo del dueño (hasta que exista un flujo de
            -- autorización propio). De otro rol se guarda sin aplicar y con incidencia.
            elsif v_role = 'OWNER' then
                null;
            else
                v_result := 'CONFLICT'; v_note := 'anulacion_de_ticket_solo_del_dueno'; v_apply := false;
                v_incident := 'UNAUTHORIZED_SPECIAL_TICKET_VOID';
            end if;

        else
            v_result := 'REJECTED'; v_note := 'tipo_desconocido';
        end case;
    end if;

    -- 5. Registrar la operación con su resultado y aplicar el efecto, todo o nada.
    begin
        insert into public.operation (
            id, device_id, client_seq, type, entity_type, entity_id, stay_id, causation_operation_id,
            submitted_by, actor_user_id, client_actor_ref, client_shift_ref, authorization_status,
            schema_version, payload, payload_hash, occurred_at, result, result_note)
        values (
            v_id, p_device, (p_op ->> 'seq')::bigint, v_type, p_op ->> 'entityType', (p_op ->> 'entityUuid')::uuid,
            coalesce(v_stay.id, case when v_type = 'STAY_ENTRY_REGISTERED' and v_result <> 'REJECTED' then v_stay_id end),
            (p_op ->> 'causationOperationId')::uuid,
            p_uid, v_actor, v_claimed, nullif(p_op ->> 'shiftRef', ''), v_auth,
            (p_op ->> 'schemaVersion')::int, v_payload, v_hash,
            to_timestamp((p_op ->> 'createdAt')::bigint / 1000.0), v_result, v_note);

        if v_result <> 'REJECTED' and v_apply then
            case v_type
            -- v1 ───────────────────────────────────────────────
            when 'STAY_ENTRY_REGISTERED' then
                insert into public.stay (
                    id, public_code, plate, plate_raw, entry_at, tariff_version, tariff_snapshot, duplicate_reason,
                    entry_device_id, entry_user_id, entry_shift_ref, entry_operation_id)
                values (
                    v_stay_id, v_payload ->> 'publicCode', v_payload ->> 'plate', v_payload ->> 'plateRaw',
                    to_timestamp((v_payload ->> 'entryAt')::bigint / 1000.0),
                    (v_payload ->> 'tariffVersion')::int, v_payload ->> 'tariffSnapshot',
                    nullif(v_payload ->> 'duplicateReason', ''),
                    p_device, v_actor, nullif(p_op ->> 'shiftRef', ''), v_id);

            when 'PAYMENT_REGISTERED' then
                insert into public.payment (
                    id, stay_id, amount_clp, method_name, method_kind, verification, reference, paid_at,
                    idempotency_key, device_id, user_id, shift_ref, operation_id)
                values (
                    v_payment_id, v_stay.id, (v_payload ->> 'amountClp')::bigint, v_payload ->> 'methodName',
                    v_kind, v_verif, nullif(v_payload ->> 'reference', ''),
                    to_timestamp((v_payload ->> 'paidAt')::bigint / 1000.0),
                    v_payload ->> 'idempotencyKey', p_device, v_actor, nullif(p_op ->> 'shiftRef', ''), v_id);

            when 'STAY_CLOSED' then
                if v_result = 'ACCEPTED' or v_close_anyway then
                    update public.stay set
                        status = 'CLOSED',
                        exit_at = to_timestamp((v_payload ->> 'exitAt')::bigint / 1000.0),
                        total_clp = (v_payload ->> 'totalClp')::bigint,
                        paid_clp = (v_payload ->> 'paidClp')::bigint,
                        balance_clp = (v_payload ->> 'balanceClp')::bigint,
                        charge_breakdown = v_payload ->> 'chargeBreakdown',
                        exit_device_id = p_device, exit_user_id = v_actor,
                        exit_shift_ref = nullif(p_op ->> 'shiftRef', ''), close_operation_id = v_id
                    where id = v_stay.id;
                end if;

            when 'STAY_VOIDED' then
                if v_stay.status <> 'VOIDED' then
                    update public.stay set
                        status = 'VOIDED',
                        voided_at = to_timestamp((v_payload ->> 'voidedAt')::bigint / 1000.0),
                        void_reason = v_payload ->> 'reason'
                    where id = v_stay.id;
                end if;

            when 'STAY_PLATE_CORRECTED' then
                if v_incident is distinct from 'PLATE_CORRECTION_MISMATCH' and v_stay.status <> 'VOIDED' then
                    update public.stay set plate = v_payload ->> 'plateAfter', plate_raw = v_payload ->> 'plateAfterRaw'
                    where id = v_stay.id;
                end if;

            -- v2 ───────────────────────────────────────────────
            when 'PAYMENT_VOIDED' then
                insert into public.payment_void (
                    id, payment_id, stay_id, amount_clp, reason, voided_at, authorization_status,
                    device_id, user_id, submitted_by, shift_ref, operation_id)
                values (
                    v_id, v_pay.id, v_pay.stay_id, v_pay.amount_clp, btrim(v_payload ->> 'reason'),
                    to_timestamp((v_payload ->> 'voidedAt')::bigint / 1000.0), v_auth,
                    p_device, v_actor, p_uid, nullif(p_op ->> 'shiftRef', ''), v_id);
                update public.payment set status = 'VOIDED' where id = v_pay.id;

            when 'SHIFT_OPENED' then
                insert into public.shift (
                    id, device_id, opened_at, opening_float_clp, opened_by, open_submitted_by, open_operation_id)
                values (
                    v_shift_id, p_device, to_timestamp((v_payload ->> 'openedAt')::bigint / 1000.0),
                    (v_payload ->> 'openingFloatClp')::bigint, v_actor, p_uid, v_id);

            when 'SHIFT_CLOSED' then
                update public.shift set
                    status = 'CLOSED',
                    closed_at = to_timestamp((v_payload ->> 'closedAt')::bigint / 1000.0),
                    expected_cash_clp = (v_payload ->> 'expectedCashClp')::bigint,
                    declared_cash_clp = (v_payload ->> 'declaredCashClp')::bigint,
                    difference_clp = (v_payload ->> 'differenceClp')::bigint,
                    close_note = nullif(btrim(v_payload ->> 'note'), ''),
                    closed_by = v_actor, close_submitted_by = p_uid, close_operation_id = v_id
                where id = v_shift.id;

            when 'CASH_MOVEMENT_REGISTERED' then
                insert into public.cash_movement (
                    id, shift_id, type, amount_clp, reason, moved_at, device_id, user_id, submitted_by, operation_id)
                values (
                    (v_payload ->> 'movementUuid')::uuid, v_shift.id, v_payload ->> 'type',
                    (v_payload ->> 'amountClp')::bigint, btrim(v_payload ->> 'reason'),
                    to_timestamp((v_payload ->> 'at')::bigint / 1000.0), p_device, v_actor, p_uid, v_id);

            when 'SPECIAL_TICKET_ISSUED' then
                insert into public.special_ticket_issue (
                    id, code, name, mode, value, max_duration_minutes, max_uses, valid_from, valid_to, issued_at,
                    issue_device_id, issued_by, issue_submitted_by, issue_operation_id)
                values (
                    v_ticket_id, v_payload ->> 'code', btrim(v_payload ->> 'name'), v_payload ->> 'mode',
                    (v_payload ->> 'value')::bigint, (v_payload ->> 'maxDurationMinutes')::int,
                    (v_payload ->> 'maxUses')::int,
                    to_timestamp((v_payload ->> 'validFrom')::bigint / 1000.0),
                    to_timestamp((v_payload ->> 'validTo')::bigint / 1000.0),
                    to_timestamp((v_payload ->> 'issuedAt')::bigint / 1000.0),
                    p_device, v_actor, p_uid, v_id);

            when 'SPECIAL_TICKET_VOIDED' then
                update public.special_ticket_issue set
                    status = 'VOIDED',
                    voided_at = to_timestamp((v_payload ->> 'voidedAt')::bigint / 1000.0),
                    void_reason = btrim(v_payload ->> 'reason'),
                    void_device_id = p_device, voided_by = v_actor, void_submitted_by = p_uid, void_operation_id = v_id
                where id = v_ticket.id;
            end case;

            -- P21: la autorización queda usada por esta operación (como mucho una vez).
            if v_auth_request is not null then
                insert into public.authorization_application (id, operation_id) values (v_auth_request, v_id);
            end if;
        end if;

        if v_incident is not null then
            v_incident_text := format('Operación %s del teléfono %s: %s', v_type, p_device, v_note);
            perform app.incident(v_incident,
                                 case when v_result = 'REJECTED' then null else coalesce(v_stay.id, v_stay_id) end,
                                 -- P19: un cobro bloqueado no existe; la incidencia apunta al investigado.
                                 case when v_investigated is not null then v_investigated
                                      when v_type in ('PAYMENT_REGISTERED', 'PAYMENT_VOIDED') then v_payment_id end,
                                 v_id, v_incident_text);
        end if;
    exception when others then
        -- Algo violó una restricción: no se aplica nada y queda registrada como rechazada.
        v_result := 'REJECTED';
        v_note := left('error_de_validacion: ' || sqlerrm, 300);
        insert into public.operation (
            id, device_id, client_seq, type, entity_type, entity_id, stay_id, causation_operation_id,
            submitted_by, actor_user_id, client_actor_ref, client_shift_ref, authorization_status,
            schema_version, payload, payload_hash, occurred_at, result, result_note)
        values (
            v_id, p_device, null, v_type, p_op ->> 'entityType', (p_op ->> 'entityUuid')::uuid,
            null, (p_op ->> 'causationOperationId')::uuid,
            p_uid, v_actor, v_claimed, nullif(p_op ->> 'shiftRef', ''), v_auth,
            coalesce((p_op ->> 'schemaVersion')::int, 1), v_payload, v_hash,
            to_timestamp((p_op ->> 'createdAt')::bigint / 1000.0), v_result, v_note);
    end;

    return jsonb_build_object('operationId', v_id, 'status', v_result, 'note', v_note);
end $$;

revoke all on function app.ingest_one_v2(uuid, uuid, jsonb) from public;


-- ───────────────────────── 7. Reporte de cierre por turno ─────────────────────────

-- Valor de una clave de la instantánea de tarifa (`v=1;clave=valor;...`, valores en URL).
create function app.snapshot_value(p_snapshot text, p_key text) returns text
    language plpgsql stable set search_path = '' as $$
declare
    v_raw text;
    v_bytes bytea := ''::bytea;
    i int := 1;
    c text;
begin
    v_raw := substring(';' || coalesce(p_snapshot, '') from ';' || p_key || '=([^;]*)');
    if v_raw is null or v_raw = '' then
        return null;
    end if;
    v_raw := replace(v_raw, '+', ' ');
    while i <= length(v_raw) loop
        c := substr(v_raw, i, 1);
        if c = '%' and substr(v_raw, i + 1, 2) ~ '^[0-9A-Fa-f]{2}$' then
            v_bytes := v_bytes || decode(substr(v_raw, i + 1, 2), 'hex');
            i := i + 3;
        else
            v_bytes := v_bytes || convert_to(c, 'UTF8');
            i := i + 1;
        end if;
    end loop;
    return convert_from(v_bytes, 'UTF8');
exception when others then
    return v_raw;
end $$;

-- Reporte de cierre de una caja. Visible para el personal y para quien la abrió o cerró
-- (como shift_cash_summary); a cualquier otra persona no le devuelve nada (null).
--
-- Atribución (sección F):
--   - un ingreso pertenece a la caja en la que se registró (stay.entry_shift_ref);
--   - una salida, a la caja que la procesó (stay.exit_shift_ref), aunque el vehículo haya
--     entrado en otra;
--   - un pago y su anulación, a la caja que los registró (payment.shift_ref, payment_void.shift_ref);
--   - retiros, gastos, ingresos y ajustes, a la caja indicada en el movimiento;
--   - el importe de cada salida es el que calculó el teléfono con la instantánea de tarifa
--     guardada al entrar (stay.tariff_snapshot), no con la tarifa vigente hoy.
-- Lo que el teléfono aún no envió no está en el servidor: el reporte lo indica, no lo inventa.
create function public.shift_close_report(p_shift_id uuid) returns jsonb
    language plpgsql stable security definer set search_path = '' as $$
declare
    v_shift public.shift;
    v_ref text := p_shift_id::text;
    v_sum record;
    v_out jsonb;
begin
    select * into v_shift from public.shift s
     where s.id = p_shift_id
       and (app.is_staff()
            or (app.is_member() and (s.open_submitted_by = auth.uid() or s.close_submitted_by = auth.uid())));
    if not found then
        return null;
    end if;
    select * into v_sum from public.shift_cash_summary(array[p_shift_id]);

    with st as (
        select s.*,
               coalesce(app.snapshot_value(s.tariff_snapshot, 'vtName'), 'Sin tipo de vehículo') as category,
               coalesce(app.snapshot_value(s.tariff_snapshot, 'qm'), app.snapshot_value(s.tariff_snapshot, 'mode'), 'Sin modalidad') as modality,
               app.snapshot_value(s.tariff_snapshot, 'name') as tariff_name,
               s.entry_shift_ref = v_ref as entered_here,
               s.exit_shift_ref = v_ref as exited_here
        from public.stay s
        where s.entry_shift_ref = v_ref or s.exit_shift_ref = v_ref
           or s.id in (select p.stay_id from public.payment p where p.shift_ref = v_ref)
           or s.id in (select o.stay_id from public.operation o
                       where o.client_shift_ref = v_ref and o.type in ('STAY_VOIDED', 'STAY_PLATE_CORRECTED'))
    ), pay as (
        select p.*, (select y.result from public.payment_reconciliation y where y.payment_id = p.id
                     order by y.reconciled_at desc, y.result limit 1) as reconciliation
        from public.payment p where p.shift_ref = v_ref
    ), voids_here as (
        select o.stay_id from public.operation o
        where o.client_shift_ref = v_ref and o.type = 'STAY_VOIDED' and o.result <> 'REJECTED'
    )
    select jsonb_build_object(
        'header', jsonb_build_object(
            'shiftId', v_shift.id, 'status', v_shift.status,
            'deviceId', v_shift.device_id, 'deviceName', (select d.name from public.device d where d.id = v_shift.device_id),
            'openedAt', v_shift.opened_at,
            'openedBy', (select pr.display_name from public.profile pr where pr.id = coalesce(v_shift.opened_by, v_shift.open_submitted_by)),
            'closedAt', v_shift.closed_at,
            'closedBy', (select pr.display_name from public.profile pr where pr.id = coalesce(v_shift.closed_by, v_shift.close_submitted_by)),
            'closeReceivedAt', (select o.received_at from public.operation o where o.id = v_shift.close_operation_id),
            'openingFloatClp', v_shift.opening_float_clp, 'closeNote', v_shift.close_note,
            'generatedAt', now()),
        'vehicles', jsonb_build_object(
            'entries', (select count(*) from st where entered_here),
            'exits', (select count(*) from st where exited_here and status = 'CLOSED'),
            'exitsOfEarlierEntries', (select count(*) from st where exited_here and status = 'CLOSED'
                                                             and entry_shift_ref is distinct from v_ref),
            'enteredStillActive', (select count(*) from st where entered_here and status = 'ACTIVE'),
            'enteredExitedInOtherShift', (select count(*) from st where entered_here and status = 'CLOSED'
                                                                 and exit_shift_ref is distinct from v_ref),
            'voided', (select count(*) from st where id in (select stay_id from voids_here)),
            'operations', (select coalesce(jsonb_object_agg(x.result, x.n), '{}'::jsonb)
                           from (select o.result, count(*) as n from public.operation o
                                 where o.client_shift_ref = v_ref group by o.result) x),
            'pendingSyncNote', 'Lo que el teléfono aún no envía no aparece aquí; el teléfono muestra su cola pendiente.'),
        'breakdown', (select coalesce(jsonb_agg(b order by b ->> 'category', b ->> 'modality', b ->> 'stayType'), '[]'::jsonb) from (
            select jsonb_build_object('category', category, 'modality', modality, 'stayType', type,
                                      'exits', count(*), 'totalClp', coalesce(sum(total_clp), 0),
                                      'paidClp', coalesce(sum(paid_clp), 0), 'balanceClp', coalesce(sum(balance_clp), 0)) as b
            from st where exited_here and status = 'CLOSED'
            group by category, modality, type) y),
        'paymentsByMethod', (select coalesce(jsonb_agg(m order by m ->> 'methodKind', m ->> 'methodName'), '[]'::jsonb) from (
            select jsonb_build_object('methodName', method_name, 'methodKind', method_kind,
                                      'count', count(*) filter (where status = 'CONFIRMED'),
                                      'amountClp', coalesce(sum(amount_clp) filter (where status = 'CONFIRMED'), 0),
                                      'voidedCount', count(*) filter (where status = 'VOIDED'),
                                      'voidedClp', coalesce(sum(amount_clp) filter (where status = 'VOIDED'), 0)) as m
            from pay group by method_name, method_kind) z),
        'stays', (select coalesce(jsonb_agg(d order by d ->> 'entryAt'), '[]'::jsonb) from (
            select jsonb_build_object(
                'stayId', st.id, 'publicCode', st.public_code, 'plate', st.plate, 'status', st.status,
                'stayType', st.type, 'category', st.category, 'modality', st.modality,
                'tariffName', st.tariff_name, 'tariffVersion', st.tariff_version,
                'entryAt', st.entry_at, 'exitAt', st.exit_at,
                'enteredHere', st.entered_here, 'exitedHere', st.exited_here,
                'totalClp', st.total_clp, 'paidClp', st.paid_clp, 'balanceClp', st.balance_clp,
                'voidReason', st.void_reason, 'duplicateReason', st.duplicate_reason,
                'payments', (select coalesce(jsonb_agg(jsonb_build_object(
                                 'paymentId', p.id, 'amountClp', p.amount_clp, 'methodName', p.method_name,
                                 'methodKind', p.method_kind, 'status', p.status, 'paidAt', p.paid_at,
                                 'thisShift', p.shift_ref = v_ref, 'reconciliation', (
                                     select y.result from public.payment_reconciliation y where y.payment_id = p.id
                                     order by y.reconciled_at desc, y.result limit 1))
                                 order by p.paid_at), '[]'::jsonb)
                             from public.payment p where p.stay_id = st.id)) as d
            from st limit 500) w),
        'reconciliation', jsonb_build_object(
            'cashConfirmedClp', (select coalesce(sum(amount_clp), 0) from pay where status = 'CONFIRMED' and method_kind = 'CASH'),
            'electronicConfirmedClp', (select coalesce(sum(amount_clp), 0) from pay where status = 'CONFIRMED' and method_kind = 'ELECTRONIC'),
            'electronicReceivedClp', (select coalesce(sum(amount_clp), 0) from pay
                                      where status = 'CONFIRMED' and method_kind = 'ELECTRONIC' and reconciliation = 'RECEIVED'),
            'electronicNotReceivedClp', (select coalesce(sum(amount_clp), 0) from pay
                                         where status = 'CONFIRMED' and method_kind = 'ELECTRONIC' and reconciliation = 'NOT_RECEIVED'),
            'electronicUnreconciledClp', (select coalesce(sum(amount_clp), 0) from pay
                                          where status = 'CONFIRMED' and method_kind = 'ELECTRONIC' and reconciliation is null),
            'unspecifiedClp', (select coalesce(sum(amount_clp), 0) from pay where status = 'CONFIRMED' and method_kind = 'UNSPECIFIED'),
            'voidedPaymentsClp', (select coalesce(sum(amount_clp), 0) from pay where status = 'VOIDED'),
            'depositsClp', v_sum.deposits_clp, 'adjustmentsClp', v_sum.adjustments_clp,
            'withdrawalsConfirmedClp', v_sum.withdrawals_confirmed_clp, 'expensesConfirmedClp', v_sum.expenses_confirmed_clp,
            'pendingReviewClp', v_sum.pending_review_clp,
            'approvedPendingExecutionClp', v_sum.approved_pending_execution_clp,
            'rejectedClp', v_sum.rejected_clp,
            'expectedCashClp', v_sum.expected_confirmed_clp,
            'expectedCashAtCloseClp', v_sum.expected_confirmed_at_close_clp,
            'changesAfterClose', v_sum.changes_after_close,
            'declaredCashClp', v_shift.declared_cash_clp,
            'differenceClp', v_sum.difference_vs_confirmed_clp,
            'phoneExpectedCashClp', v_shift.expected_cash_clp,
            'phoneDifferenceClp', v_shift.difference_clp,
            'formula', 'Fondo inicial + cobros en efectivo vigentes + ingresos + ajustes − retiros y gastos con salida confirmada. Lo que está en revisión o autorizado sin ejecutar se muestra aparte y no se resta.'),
        'movements', (select coalesce(jsonb_agg(jsonb_build_object(
                          'movementId', r.movement_id, 'type', r.type, 'amountClp', r.amount_clp, 'reason', r.reason,
                          'movedAt', r.moved_at, 'state', r.state) order by r.moved_at), '[]'::jsonb)
                      from app.cash_movement_state_rows() r where r.shift_id = p_shift_id),
        'attribution', 'Ingreso: caja en que se registró. Salida y cobro: caja que los procesó. Importe: instantánea de tarifa guardada al entrar.'
    ) into v_out;
    return v_out;
end $$;

-- ───────────────────────── Permisos ─────────────────────────

revoke all on function public.set_authorization_rule(text, boolean) from public, anon;
revoke all on function public.authorization_requests_view(uuid[]) from public, anon;
revoke all on function public.shift_close_report(uuid) from public, anon;
revoke all on function app.snapshot_value(text, text) from public;
grant execute on function public.set_authorization_rule(text, boolean) to authenticated;
grant execute on function public.authorization_requests_view(uuid[]) to authenticated;
revoke all on function public.authorization_requests_page(text, text, timestamptz, timestamptz, integer, integer) from public, anon;
grant execute on function public.authorization_requests_page(text, text, timestamptz, timestamptz, integer, integer) to authenticated;
grant execute on function public.shift_close_report(uuid) to authenticated;
