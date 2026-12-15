-- Generado por tools/cliente/aplicar.py desde cliente/cliente.json. No editar a mano.
-- PARTE 3 DE 3 del esquema para un proyecto de Supabase NUEVO y VACÍO.
-- Pegar el archivo COMPLETO en Supabase → SQL Editor → New query → Run.
-- Es una sola transacción: si algo falla no queda nada a medias y se puede volver a pegar.
-- Incluye: 20261029000100_autorizaciones_y_reporte_cierre, 20261029000200_evaluacion_y_bonos, 20261029000300_vigencia_autorizaciones, 20261215000100_dueno_acceso_total

begin;

do $plantilla$ begin
  if to_regclass('public.profile') is null then
    raise exception 'Primero hay que pegar 1b_esquema.sql.';
  end if;
end $plantilla$;

-- ═════════════ 20261029000100_autorizaciones_y_reporte_cierre.sql ═════════════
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

-- ═════════════ 20261029000200_evaluacion_y_bonos.sql ═════════════
-- P22 (migración 20261029000200, aplicada en DEV el 29-10-2026): evaluación de desempeño y bonos configurables.
-- Va después de P19 (usa shift_cash_summary), P20 y P21. Revertir: propuestas/revertir_p22.sql.
--
-- Qué hay antes de P22 (auditado el 2026-10-29): ninguna tabla, función ni pantalla de
-- evaluación, metas o bonos. Sí hay eventos atribuibles a una persona, que P22 solo lee:
--   - shift.opened_by / open_submitted_by, opened_at, closed_at: turnos y horas.
--   - stay.entry_user_id + entry_at, stay.exit_user_id + exit_at: ingresos y salidas.
--   - payment.user_id + paid_at + method_kind + status: cobros por método (anulados aparte).
--   - payment_reconciliation: electrónicos recibidos, no recibidos y sin conciliar.
--   - shift_cash_summary (P19): diferencia de caja al cierre según el servidor.
--   - operation.actor_user_id + result: envíos con conflicto o rechazo.
--   - incident (vía operation.actor_user_id) y authorization_request.requested_by.
-- No hay metas guardadas en ningún lado: las define el dueño en un plan (sección 2).
--
-- Contenido:
--   1. app.performance_metrics(persona, desde, hasta): métricas del periodo [desde, hasta),
--      cada una con su evento y fecha. Nada se cuenta dos veces: cada fila de stay/payment
--      existe una vez aunque el teléfono reenvíe la operación.
--      public.employee_performance(persona, desde, hasta, tramo): métricas y evolución por
--      día, semana o mes (hora de Santiago). public.team_performance(desde, hasta): una fila
--      por persona. Dueño: todos; supervisora: empleados y ella; empleado: solo él.
--   2. Planes de bono versionados: bonus_plan (nombre, roles elegibles, activo) y
--      bonus_plan_version (inmutable: montos, umbral, tope, componentes). Solo el dueño.
--      Sin valores por defecto: cada campo se exige.
--   3. Fórmula explícita (app.bonus_result), igual para la vista previa y la evaluación.
--   4. bonus_evaluation: periodo cerrado, persona, versión usada, métricas congeladas y
--      resultado. Estados: CALCULATED → REVIEWED → APPROVED | REJECTED. Un pago aprobado se
--      registra aparte en bonus_payment; calcular o aprobar no lo marca pagado. Nada de esto
--      toca la caja operativa.
--   5. Permisos, auditoría (audit_log) e inmutabilidad.
--
-- No se penaliza automáticamente: anulaciones pedidas por la propia persona, envíos con
-- conflicto (pueden ser fallas técnicas) ni incidencias (pueden ser ajenas). Se muestran como
-- información y no se pueden usar en un plan. Tampoco el faltante de caja (decisión del dueño,
-- 29-10-2026): sin una atribución justa y verificable de quién lo causó no castiga a nadie;
-- se ve en el reporte de cierre y aquí como información. La fórmula conserva el caso «menos es
-- mejor» (con tolerancia) para cuando exista una métrica que lo permita.

-- ───────────────────────── 0. Zona horaria del negocio ─────────────────────────

create function app.operating_timezone() returns text
    language sql immutable set search_path = '' as $$ select 'America/Santiago' $$;

-- ───────────────────────── 1. Métricas ─────────────────────────

-- Catálogo: qué métrica existe, de qué evento sale, si más es mejor y si un plan la puede usar.
create function app.performance_metric_catalog()
    returns table (key text, label text, unit text, better text, bonus_allowed boolean, revenue boolean, source text)
    language sql immutable set search_path = '' as $$
    values
        ('shifts', 'Turnos abiertos', 'turnos', 'HIGHER', true, false, 'shift: abierto por la persona, por fecha de apertura'),
        ('hoursWorked', 'Horas de turno', 'horas', 'HIGHER', true, false, 'shift cerrados: cierre − apertura'),
        ('shiftsStillOpen', 'Turnos sin cerrar', 'turnos', 'INFO', false, false, 'shift abiertos'),
        ('entries', 'Ingresos registrados', 'vehículos', 'HIGHER', true, false, 'stay.entry_user_id, por fecha de entrada, sin anuladas'),
        ('entriesVoided', 'Ingresos luego anulados', 'vehículos', 'INFO', false, false, 'stay anuladas que la persona registró'),
        ('exits', 'Salidas procesadas', 'vehículos', 'HIGHER', true, false, 'stay.exit_user_id, por fecha de salida'),
        ('operations', 'Ingresos + salidas', 'operaciones', 'HIGHER', true, false, 'entries + exits'),
        ('operationsPerShift', 'Operaciones por turno', 'operaciones', 'HIGHER', true, false, 'operations / shifts'),
        ('revenueCashClp', 'Cobros en efectivo', 'CLP', 'HIGHER', true, true, 'payment vigentes, por fecha de pago'),
        ('revenueElectronicClp', 'Cobros electrónicos', 'CLP', 'HIGHER', true, true, 'payment vigentes, por fecha de pago'),
        ('revenueUnspecifiedClp', 'Cobros sin clasificar', 'CLP', 'INFO', false, true, 'payment vigentes, por fecha de pago'),
        ('revenueTotalClp', 'Cobros vigentes', 'CLP', 'HIGHER', true, true, 'payment vigentes, por fecha de pago'),
        ('voidedPaymentsClp', 'Cobros anulados', 'CLP', 'INFO', false, false, 'payment anulados que la persona cobró'),
        ('electronicReceivedClp', 'Electrónicos recibidos', 'CLP', 'INFO', false, true, 'payment_reconciliation RECEIVED'),
        ('electronicNotReceivedClp', 'Electrónicos no recibidos', 'CLP', 'INFO', false, false, 'payment_reconciliation NOT_RECEIVED'),
        ('electronicUnreconciledClp', 'Electrónicos sin conciliar', 'CLP', 'INFO', false, false, 'electrónicos sin conciliación'),
        ('cashShortageClp', 'Faltante de caja al cierre', 'CLP', 'INFO', false, false, 'shift_cash_summary al cierre, cajas que abrió'),
        ('cashOverageClp', 'Sobrante de caja al cierre', 'CLP', 'INFO', false, false, 'shift_cash_summary al cierre, cajas que abrió'),
        ('stayVoids', 'Anulaciones de estadía hechas', 'operaciones', 'INFO', false, false, 'operation STAY_VOIDED aceptadas'),
        ('authorizationRequests', 'Autorizaciones pedidas', 'solicitudes', 'INFO', false, false, 'authorization_request.requested_by'),
        ('unauthorizedActions', 'Acciones sin autorización pedida', 'operaciones', 'INFO', false, false, 'operation REQUIRED_NOT_REQUESTED'),
        ('syncProblems', 'Envíos con conflicto o rechazo', 'operaciones', 'INFO', false, false, 'operation CONFLICT o REJECTED'),
        ('incidentsLinked', 'Incidencias ligadas a sus envíos', 'incidencias', 'INFO', false, false, 'incident.operation → actor')
$$;

create function app.performance_metrics(p_user uuid, p_from timestamptz, p_to timestamptz) returns jsonb
    language plpgsql stable security definer set search_path = '' as $$
declare
    v jsonb;
    v_ids uuid[];
    v_short bigint;
    v_over bigint;
begin
    select array_agg(s.id) into v_ids from public.shift s
     where coalesce(s.opened_by, s.open_submitted_by) = p_user and s.closed_at >= p_from and s.closed_at < p_to;
    select coalesce(sum(greatest(-(c.declared_cash_clp - c.expected_confirmed_at_close_clp), 0)), 0),
           coalesce(sum(greatest(c.declared_cash_clp - c.expected_confirmed_at_close_clp, 0)), 0)
      into v_short, v_over
      from public.shift_cash_summary(coalesce(v_ids, '{}')) c
     where c.declared_cash_clp is not null and c.expected_confirmed_at_close_clp is not null;

    with sh as (
        select * from public.shift s
         where coalesce(s.opened_by, s.open_submitted_by) = p_user and s.opened_at >= p_from and s.opened_at < p_to
    ), ent as (
        select status from public.stay where entry_user_id = p_user and entry_at >= p_from and entry_at < p_to
    ), ex as (
        select id from public.stay where exit_user_id = p_user and exit_at >= p_from and exit_at < p_to and status = 'CLOSED'
    ), pay as (
        select p.*, (select y.result from public.payment_reconciliation y where y.payment_id = p.id
                     order by y.reconciled_at desc, y.result limit 1) as rec
          from public.payment p where p.user_id = p_user and p.paid_at >= p_from and p.paid_at < p_to
    ), ops as (
        select * from public.operation o where o.actor_user_id = p_user and o.occurred_at >= p_from and o.occurred_at < p_to
    )
    select jsonb_build_object(
        'shifts', (select count(*) from sh),
        'hoursWorked', (select coalesce(round(sum(extract(epoch from (closed_at - opened_at))) / 3600.0, 2), 0)
                        from sh where closed_at is not null),
        'shiftsStillOpen', (select count(*) from sh where status = 'OPEN'),
        'entries', (select count(*) from ent where status <> 'VOIDED'),
        'entriesVoided', (select count(*) from ent where status = 'VOIDED'),
        'exits', (select count(*) from ex),
        'revenueCashClp', (select coalesce(sum(amount_clp), 0) from pay where status = 'CONFIRMED' and method_kind = 'CASH'),
        'revenueElectronicClp', (select coalesce(sum(amount_clp), 0) from pay where status = 'CONFIRMED' and method_kind = 'ELECTRONIC'),
        'revenueUnspecifiedClp', (select coalesce(sum(amount_clp), 0) from pay where status = 'CONFIRMED' and method_kind = 'UNSPECIFIED'),
        'revenueTotalClp', (select coalesce(sum(amount_clp), 0) from pay where status = 'CONFIRMED'),
        'voidedPaymentsClp', (select coalesce(sum(amount_clp), 0) from pay where status = 'VOIDED'),
        'electronicReceivedClp', (select coalesce(sum(amount_clp), 0) from pay
                                  where status = 'CONFIRMED' and method_kind = 'ELECTRONIC' and rec = 'RECEIVED'),
        'electronicNotReceivedClp', (select coalesce(sum(amount_clp), 0) from pay
                                     where status = 'CONFIRMED' and method_kind = 'ELECTRONIC' and rec = 'NOT_RECEIVED'),
        'electronicUnreconciledClp', (select coalesce(sum(amount_clp), 0) from pay
                                      where status = 'CONFIRMED' and method_kind = 'ELECTRONIC' and rec is null),
        'cashShortageClp', v_short,
        'cashOverageClp', v_over,
        'stayVoids', (select count(*) from ops where type = 'STAY_VOIDED' and result = 'ACCEPTED'),
        'unauthorizedActions', (select count(*) from ops where authorization_status = 'REQUIRED_NOT_REQUESTED'),
        'syncProblems', (select count(*) from ops where result in ('CONFLICT', 'REJECTED')),
        'incidentsLinked', (select count(*) from public.incident i join public.operation o on o.id = i.operation_id
                            where o.actor_user_id = p_user and i.created_at >= p_from and i.created_at < p_to),
        'authorizationRequests', (select count(*) from public.authorization_request r
                                  where r.requested_by = p_user and r.requested_at >= p_from and r.requested_at < p_to)
    ) into v;
    v := v || jsonb_build_object('operations', (v ->> 'entries')::int + (v ->> 'exits')::int);
    return v || jsonb_build_object('operationsPerShift',
        case when (v ->> 'shifts')::int > 0
             then round(((v ->> 'operations')::numeric / (v ->> 'shifts')::int), 2) end);
end $$;
revoke all on function app.performance_metrics(uuid, timestamptz, timestamptz) from public;

-- ¿Quien mira puede ver las métricas de [p_user]? Dueño: todos. Supervisora: empleados y ella.
-- Empleado: solo él. Nadie inactivo.
create function app.may_view_performance(p_user uuid) returns boolean
    language sql stable security definer set search_path = '' as $$
    select app.is_owner()
        or (app.is_member() and p_user = auth.uid())
        or (app.current_member_role() = 'SUPERVISOR'
            and exists (select 1 from public.profile p where p.id = p_user and p.role = 'EMPLOYEE'))
$$;
revoke all on function app.may_view_performance(uuid) from public;

create function app.check_period(p_from timestamptz, p_to timestamptz) returns void
    language plpgsql immutable set search_path = '' as $$
begin
    if p_from is null or p_to is null or p_to <= p_from then
        raise exception 'El periodo necesita inicio y fin, con el fin posterior al inicio' using errcode = '22023';
    end if;
    if p_to - p_from > interval '400 days' then
        raise exception 'El periodo admite hasta 400 días' using errcode = '22023';
    end if;
end $$;

-- Métricas de una persona en [p_from, p_to) y, si se pide, su evolución por tramo
-- ('day', 'week' o 'month', cortados con la hora de Santiago).
create function public.employee_performance(p_user uuid, p_from timestamptz, p_to timestamptz, p_bucket text default null)
    returns jsonb
    language plpgsql stable security definer set search_path = '' as $$
declare
    v_series jsonb := '[]';
    v_tz text := app.operating_timezone();
    v_start timestamptz;
    v_end timestamptz;
    v_n int := 0;
begin
    perform app.check_period(p_from, p_to);
    if not app.may_view_performance(p_user) then
        raise exception 'Sin permiso para ver el desempeño de esa persona' using errcode = '42501';
    end if;
    if p_bucket is not null then
        if p_bucket not in ('day', 'week', 'month') then
            raise exception 'Tramo desconocido: %', p_bucket using errcode = '22023';
        end if;
        v_start := date_trunc(p_bucket, p_from at time zone v_tz) at time zone v_tz;
        while v_start < p_to loop
            v_n := v_n + 1;
            if v_n > 400 then
                raise exception 'Demasiados tramos; elige un tramo más largo' using errcode = '22023';
            end if;
            v_end := ((v_start at time zone v_tz) + ('1 ' || p_bucket)::interval) at time zone v_tz;
            v_series := v_series || jsonb_build_object(
                'start', greatest(v_start, p_from), 'end', least(v_end, p_to),
                'metrics', app.performance_metrics(p_user, greatest(v_start, p_from), least(v_end, p_to)));
            v_start := v_end;
        end loop;
    end if;
    return jsonb_build_object(
        'employeeId', p_user,
        'employeeName', (select display_name from public.profile where id = p_user),
        'role', (select role from public.profile where id = p_user),
        'from', p_from, 'to', p_to, 'timezone', v_tz,
        'metrics', app.performance_metrics(p_user, p_from, p_to),
        'series', v_series);
end $$;

-- Una fila por persona que quien mira puede ver (sin dueños salvo para el dueño).
create function public.team_performance(p_from timestamptz, p_to timestamptz)
    returns table (employee_id uuid, display_name text, role text, active boolean, metrics jsonb)
    language plpgsql stable security definer set search_path = '' as $$
begin
    perform app.check_period(p_from, p_to);
    if not app.is_staff() then
        raise exception 'Solo el personal ve el desempeño del equipo' using errcode = '42501';
    end if;
    return query
    select p.id, p.display_name, p.role, p.active, app.performance_metrics(p.id, p_from, p_to)
      from public.profile p
     where app.may_view_performance(p.id)
     order by p.display_name, p.id;
end $$;

-- ───────────────────────── 2. Planes de bono versionados ─────────────────────────

create table public.bonus_plan (
    id             uuid primary key,
    name           text not null unique check (length(btrim(name)) between 3 and 80),
    eligible_roles text[] not null check (cardinality(eligible_roles) between 1 and 2
                                          and eligible_roles <@ array['EMPLOYEE', 'SUPERVISOR']),
    active         boolean not null,
    created_by     uuid not null references public.profile (id),
    created_at     timestamptz not null default now(),
    updated_by     uuid not null references public.profile (id),
    updated_at     timestamptz not null default now()
);

create table public.bonus_plan_version (
    id              uuid primary key,
    plan_id         uuid not null references public.bonus_plan (id) on delete restrict,
    version         integer not null check (version >= 1),
    -- Monto si el puntaje de metas es 1 (100 %). Se paga proporcional al puntaje.
    base_amount_clp bigint not null check (base_amount_clp >= 0),
    -- Puntaje mínimo (0 a 1) para recibir la parte por metas.
    min_score       numeric(5, 4) not null check (min_score between 0 and 1),
    -- Tope del bono total del periodo.
    max_amount_clp  bigint not null check (max_amount_clp > 0),
    -- Turnos mínimos en el periodo para ser elegible.
    min_shifts      integer not null check (min_shifts >= 0),
    components      jsonb not null,
    note            text not null check (length(btrim(note)) between 3 and 500),
    created_by      uuid not null references public.profile (id),
    created_at      timestamptz not null default now(),
    unique (plan_id, version)
);

-- Valida los componentes: sin valores por defecto, solo métricas permitidas, no solo ingresos.
-- GOAL:     {"kind":"GOAL","metric":k,"weight":>0,"goal":>0,"cap":1..2}            (más es mejor)
--           {"kind":"GOAL","metric":k,"weight":>0,"goal":>=0,"tolerance":>0}         (menos es mejor)
-- PER_UNIT: {"kind":"PER_UNIT","metric":k,"amountPerUnitClp":>0,"maxClp":>0}  (turnos, ingresos, salidas, operaciones)
create function app.bonus_components_error(p jsonb) returns text
    language plpgsql stable set search_path = '' as $$
declare
    c jsonb;
    m record;
    v_keys text[] := '{}';
    v_non_revenue boolean := false;
    v_goals int := 0;
begin
    if jsonb_typeof(p) is distinct from 'array' or jsonb_array_length(p) not between 1 and 12 then
        return 'Indica de 1 a 12 componentes';
    end if;
    for c in select * from jsonb_array_elements(p) loop
        if jsonb_typeof(c) <> 'object' then return 'Cada componente es un objeto'; end if;
        select * into m from app.performance_metric_catalog() k where k.key = c ->> 'metric';
        if not found then return format('Métrica desconocida: %s', c ->> 'metric'); end if;
        if not m.bonus_allowed then
            return format('«%s» no se puede usar en un bono (es informativa)', m.label);
        end if;
        if (c ->> 'kind' || ':' || m.key) = any (v_keys) then
            return format('«%s» está repetida', m.label);
        end if;
        v_keys := v_keys || (c ->> 'kind' || ':' || m.key);
        if not m.revenue then v_non_revenue := true; end if;
        if c ->> 'kind' = 'GOAL' then
            v_goals := v_goals + 1;
            if jsonb_typeof(c -> 'weight') <> 'number' or (c ->> 'weight')::numeric <= 0 then
                return format('«%s»: el peso debe ser mayor que 0', m.label);
            end if;
            if jsonb_typeof(c -> 'goal') <> 'number' then return format('«%s»: falta la meta', m.label); end if;
            if m.better = 'HIGHER' then
                if (c ->> 'goal')::numeric <= 0 then return format('«%s»: la meta debe ser mayor que 0', m.label); end if;
                if jsonb_typeof(c -> 'cap') <> 'number' or (c ->> 'cap')::numeric not between 1 and 2 then
                    return format('«%s»: el tope de cumplimiento va de 1 a 2', m.label);
                end if;
                if c ? 'tolerance' then return format('«%s»: la tolerancia es solo para «menos es mejor»', m.label); end if;
            else
                if (c ->> 'goal')::numeric < 0 then return format('«%s»: la meta no puede ser negativa', m.label); end if;
                if jsonb_typeof(c -> 'tolerance') <> 'number' or (c ->> 'tolerance')::numeric <= 0 then
                    return format('«%s»: falta la tolerancia (mayor que 0)', m.label);
                end if;
                if c ? 'cap' then return format('«%s»: el tope de cumplimiento es solo para «más es mejor»', m.label); end if;
            end if;
            if (select count(*) from jsonb_object_keys(c)) <> 5 then
                return format('«%s»: campos de más o de menos', m.label);
            end if;
        elsif c ->> 'kind' = 'PER_UNIT' then
            if m.key not in ('shifts', 'entries', 'exits', 'operations') then
                return format('«%s»: el pago por unidad es solo para turnos, ingresos, salidas u operaciones', m.label);
            end if;
            if jsonb_typeof(c -> 'amountPerUnitClp') <> 'number' or (c ->> 'amountPerUnitClp')::numeric <= 0
               or (c ->> 'amountPerUnitClp')::numeric <> trunc((c ->> 'amountPerUnitClp')::numeric) then
                return format('«%s»: el monto por unidad es un entero mayor que 0', m.label);
            end if;
            if jsonb_typeof(c -> 'maxClp') <> 'number' or (c ->> 'maxClp')::numeric <= 0 then
                return format('«%s»: falta el tope en pesos', m.label);
            end if;
            if (select count(*) from jsonb_object_keys(c)) <> 4 then
                return format('«%s»: campos de más o de menos', m.label);
            end if;
        else
            return 'Tipo de componente desconocido (GOAL o PER_UNIT)';
        end if;
    end loop;
    if not v_non_revenue then
        return 'Un plan no puede medir solo ingresos: agrega una meta que no sea de cobros';
    end if;
    return null;
end $$;

-- ───────────────────────── 3. Fórmula ─────────────────────────
--
-- Para cada GOAL i:
--   más es mejor:  cumplimiento_i = min(valor / meta, tope_i)
--   menos es mejor: cumplimiento_i = 1 si valor <= meta; si no, max(0, 1 − (valor − meta) / tolerancia)
-- puntaje = Σ peso_i × min(cumplimiento_i, 1) / Σ peso_i   (0 a 1; sin GOAL, 0)
--   (el tope > 1 deja ver el sobrecumplimiento, pero el puntaje no pasa de 1 por métrica)
-- parte por metas = round(monto base × puntaje) si puntaje >= umbral; si no, 0
-- parte por unidad = Σ min(floor(valor) × monto por unidad, tope del componente)
-- bono = min(parte por metas + parte por unidad, tope del plan); 0 si no es elegible.
create function app.bonus_result(p_version public.bonus_plan_version, p_eligible boolean, p_why text, p_metrics jsonb)
    returns jsonb
    language plpgsql immutable set search_path = '' as $$
declare
    c jsonb;
    v_rows jsonb := '[]';
    v_value numeric;
    v_att numeric;
    v_amount bigint;
    v_wsum numeric := 0;
    v_wacc numeric := 0;
    v_score numeric := 0;
    v_goal_amount bigint := 0;
    v_unit_amount bigint := 0;
    v_total bigint;
    v_better text;
begin
    for c in select * from jsonb_array_elements(p_version.components) loop
        v_value := coalesce((p_metrics ->> (c ->> 'metric'))::numeric, 0);
        select k.better into v_better from app.performance_metric_catalog() k where k.key = c ->> 'metric';
        if c ->> 'kind' = 'GOAL' then
            if v_better = 'HIGHER' then
                v_att := least(v_value / (c ->> 'goal')::numeric, (c ->> 'cap')::numeric);
            elsif v_value <= (c ->> 'goal')::numeric then
                v_att := 1;
            else
                v_att := greatest(0, 1 - (v_value - (c ->> 'goal')::numeric) / (c ->> 'tolerance')::numeric);
            end if;
            v_att := round(v_att, 4);
            v_wsum := v_wsum + (c ->> 'weight')::numeric;
            v_wacc := v_wacc + (c ->> 'weight')::numeric * least(v_att, 1);
            v_rows := v_rows || jsonb_build_object('kind', 'GOAL', 'metric', c ->> 'metric', 'value', v_value,
                'goal', (c -> 'goal'), 'weight', (c -> 'weight'), 'attainment', v_att);
        else
            v_amount := least(floor(v_value)::bigint * (c ->> 'amountPerUnitClp')::bigint, (c ->> 'maxClp')::bigint);
            v_unit_amount := v_unit_amount + v_amount;
            v_rows := v_rows || jsonb_build_object('kind', 'PER_UNIT', 'metric', c ->> 'metric', 'value', v_value,
                'amountPerUnitClp', (c -> 'amountPerUnitClp'), 'amountClp', v_amount);
        end if;
    end loop;
    if v_wsum > 0 then
        v_score := round(v_wacc / v_wsum, 4);
    end if;
    if v_score >= p_version.min_score and v_wsum > 0 then
        v_goal_amount := round(p_version.base_amount_clp * v_score);
    end if;
    v_total := case when p_eligible then least(v_goal_amount + v_unit_amount, p_version.max_amount_clp) else 0 end;
    return jsonb_build_object(
        'planVersionId', p_version.id, 'version', p_version.version,
        'eligible', p_eligible, 'notEligibleReason', p_why,
        'components', v_rows, 'score', v_score, 'minScore', p_version.min_score,
        'goalAmountClp', v_goal_amount, 'perUnitAmountClp', v_unit_amount,
        'maxAmountClp', p_version.max_amount_clp, 'capped', p_eligible and v_goal_amount + v_unit_amount > p_version.max_amount_clp,
        'totalClp', v_total,
        'formula', 'Puntaje = Σ peso × min(cumplimiento, 1) / Σ pesos. Metas = monto base × puntaje si puntaje ≥ umbral. '
                || 'Por unidad = unidades × monto, con su tope. Bono = min(metas + por unidad, tope del plan).');
end $$;

-- Elegibilidad de una persona para una versión con las métricas del periodo. null = elegible.
create function app.bonus_ineligible(p_plan public.bonus_plan, p_version public.bonus_plan_version, p_user uuid, p_metrics jsonb)
    returns text
    language sql stable security definer set search_path = '' as $$
    select case
        when p.id is null then 'La persona no existe'
        when not p.active then 'Cuenta inactiva'
        when not (p.role = any (p_plan.eligible_roles)) then 'Su rol no participa en este plan'
        when (p_metrics ->> 'shifts')::int < p_version.min_shifts then
            format('Menos de %s turnos en el periodo', p_version.min_shifts)
        end
      from (select 1) x left join public.profile p on p.id = p_user
$$;

-- ───────────────────────── 4. Evaluaciones y pagos ─────────────────────────

create table public.bonus_evaluation (
    id               uuid primary key,
    plan_id          uuid not null references public.bonus_plan (id) on delete restrict,
    plan_version_id  uuid not null references public.bonus_plan_version (id) on delete restrict,
    employee_id      uuid not null references public.profile (id),
    period_start     timestamptz not null,
    period_end       timestamptz not null check (period_end > period_start),
    metrics          jsonb not null,
    result           jsonb not null,
    estimated_clp    bigint not null check (estimated_clp >= 0),
    status           text not null check (status in ('CALCULATED', 'REVIEWED', 'APPROVED', 'REJECTED')),
    calculated_by    uuid not null references public.profile (id),
    calculated_at    timestamptz not null default now(),
    reviewed_by      uuid references public.profile (id),
    reviewed_at      timestamptz,
    review_note      text,
    decided_by       uuid references public.profile (id),
    decided_at       timestamptz,
    decision_note    text,
    final_amount_clp bigint check (final_amount_clp >= 0),
    unique (plan_id, employee_id, period_start, period_end),
    constraint bonus_evaluation_review check ((reviewed_by is null) = (reviewed_at is null)),
    constraint bonus_evaluation_decision check ((status in ('APPROVED', 'REJECTED')) = (decided_by is not null and decided_at is not null)),
    constraint bonus_evaluation_final check ((status = 'APPROVED') = (final_amount_clp is not null))
);
create index bonus_evaluation_employee_idx on public.bonus_evaluation (employee_id, period_start);

-- Registro de que un bono aprobado se pagó. No mueve la caja operativa.
create table public.bonus_payment (
    id             uuid primary key,
    evaluation_id  uuid not null unique references public.bonus_evaluation (id) on delete restrict,
    amount_clp     bigint not null check (amount_clp > 0),
    paid_at        timestamptz not null,
    reference      text check (length(reference) <= 120),
    note           text check (length(note) <= 500),
    registered_by  uuid not null references public.profile (id),
    registered_at  timestamptz not null default now()
);

-- Solo cambios de estado hacia adelante; métricas y resultado se congelan al revisar.
create function app.guard_bonus_evaluation_update() returns trigger
    language plpgsql set search_path = '' as $$
begin
    if new.id <> old.id or new.plan_id <> old.plan_id or new.employee_id <> old.employee_id
       or new.period_start <> old.period_start or new.period_end <> old.period_end then
        raise exception 'La identidad de una evaluación no cambia' using errcode = '42501';
    end if;
    if old.status <> 'CALCULATED'
       and (new.metrics <> old.metrics or new.result <> old.result or new.plan_version_id <> old.plan_version_id
            or new.estimated_clp <> old.estimated_clp) then
        raise exception 'Una evaluación revisada o decidida no se recalcula' using errcode = '23514';
    end if;
    if old.status in ('APPROVED', 'REJECTED') then
        raise exception 'La evaluación ya fue decidida (%)', old.status using errcode = '23514';
    end if;
    if not ((old.status = new.status)
            or (old.status = 'CALCULATED' and new.status in ('REVIEWED', 'REJECTED'))
            or (old.status = 'REVIEWED' and new.status in ('APPROVED', 'REJECTED'))) then
        raise exception 'Cambio de estado no permitido: % → %', old.status, new.status using errcode = '23514';
    end if;
    return new;
end $$;

create function app.guard_bonus_plan_update() returns trigger
    language plpgsql set search_path = '' as $$
begin
    if new.id <> old.id or new.created_by <> old.created_by or new.created_at <> old.created_at then
        raise exception 'La identidad de un plan no cambia' using errcode = '42501';
    end if;
    return new;
end $$;

-- ───────────────────────── 5. Funciones (las únicas que escriben) ─────────────────────────

create function app.require_owner() returns uuid
    language plpgsql stable security definer set search_path = '' as $$
begin
    if not app.is_owner() then
        raise exception 'Solo el dueño configura y autoriza bonos' using errcode = '42501';
    end if;
    return auth.uid();
end $$;

-- Crea un plan (idempotente por id con los mismos datos) o cambia su nombre, roles o si está activo.
create function public.save_bonus_plan(p_id uuid, p_name text, p_eligible_roles text[], p_active boolean) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := app.require_owner();
    v_plan public.bonus_plan;
begin
    if p_id is null or p_active is null then
        raise exception 'Faltan datos del plan' using errcode = '22023';
    end if;
    insert into public.bonus_plan (id, name, eligible_roles, active, created_by, updated_by)
    values (p_id, btrim(p_name), p_eligible_roles, p_active, v_uid, v_uid)
    on conflict (id) do update
        set name = excluded.name, eligible_roles = excluded.eligible_roles, active = excluded.active,
            updated_by = v_uid, updated_at = now()
        where (bonus_plan.name, bonus_plan.eligible_roles, bonus_plan.active)
              is distinct from (excluded.name, excluded.eligible_roles, excluded.active)
    returning * into v_plan;
    select * into v_plan from public.bonus_plan where id = p_id;
    return to_jsonb(v_plan);
end $$;

-- Publica una versión nueva (la siguiente). Las anteriores no cambian; las evaluaciones guardan la suya.
create function public.publish_bonus_plan_version(p_id uuid, p_plan_id uuid, p_base_amount_clp bigint, p_min_score numeric,
                                                  p_max_amount_clp bigint, p_min_shifts integer, p_components jsonb, p_note text)
    returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := app.require_owner();
    v_err text;
    v_row public.bonus_plan_version;
begin
    select * into v_row from public.bonus_plan_version where id = p_id;
    if found then
        if v_row.plan_id = p_plan_id and v_row.components = p_components and v_row.base_amount_clp = p_base_amount_clp
           and v_row.min_score = p_min_score and v_row.max_amount_clp = p_max_amount_clp and v_row.min_shifts = p_min_shifts then
            return to_jsonb(v_row);
        end if;
        raise exception 'Ese id ya es otra versión' using errcode = '23505';
    end if;
    if not exists (select 1 from public.bonus_plan where id = p_plan_id) then
        raise exception 'El plan no existe' using errcode = 'P0002';
    end if;
    if p_base_amount_clp is null or p_min_score is null or p_max_amount_clp is null or p_min_shifts is null then
        raise exception 'Faltan montos, umbral, tope o turnos mínimos (no hay valores por defecto)' using errcode = '22023';
    end if;
    v_err := app.bonus_components_error(p_components);
    if v_err is not null then
        raise exception '%', v_err using errcode = '22023';
    end if;
    if exists (select 1 from jsonb_array_elements(p_components) c where c ->> 'kind' = 'GOAL') and p_base_amount_clp = 0 then
        raise exception 'Con metas, el monto base debe ser mayor que 0' using errcode = '22023';
    end if;
    -- Una versión a la vez por plan.
    perform 1 from public.bonus_plan where id = p_plan_id for update;
    insert into public.bonus_plan_version (id, plan_id, version, base_amount_clp, min_score, max_amount_clp, min_shifts,
                                           components, note, created_by)
    values (p_id, p_plan_id,
            coalesce((select max(version) from public.bonus_plan_version where plan_id = p_plan_id), 0) + 1,
            p_base_amount_clp, p_min_score, p_max_amount_clp, p_min_shifts, p_components, btrim(coalesce(p_note, '')), v_uid)
    returning * into v_row;
    return to_jsonb(v_row);
end $$;

-- Vista previa (estimado): no guarda nada; sirve también para un periodo en curso.
create function public.preview_bonus(p_version_id uuid, p_user uuid, p_from timestamptz, p_to timestamptz) returns jsonb
    language plpgsql stable security definer set search_path = '' as $$
declare
    v_version public.bonus_plan_version;
    v_plan public.bonus_plan;
    v_metrics jsonb;
begin
    perform app.require_owner();
    perform app.check_period(p_from, p_to);
    select * into v_version from public.bonus_plan_version where id = p_version_id;
    if not found then raise exception 'La versión no existe' using errcode = 'P0002'; end if;
    select * into v_plan from public.bonus_plan where id = v_version.plan_id;
    v_metrics := app.performance_metrics(p_user, p_from, p_to);
    return jsonb_build_object('estimate', true, 'periodOpen', p_to > now(), 'metrics', v_metrics,
        'result', app.bonus_result(v_version, app.bonus_ineligible(v_plan, v_version, p_user, v_metrics) is null,
                                   app.bonus_ineligible(v_plan, v_version, p_user, v_metrics), v_metrics));
end $$;

-- Calcula y guarda la evaluación de un periodo cerrado. Idempotente por id; mientras está
-- CALCULATED se puede recalcular (p. ej. con una versión nueva o datos que llegaron tarde).
create function public.calculate_bonus_evaluation(p_id uuid, p_version_id uuid, p_user uuid,
                                                  p_from timestamptz, p_to timestamptz) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := app.require_owner();
    v_version public.bonus_plan_version;
    v_plan public.bonus_plan;
    v_metrics jsonb;
    v_why text;
    v_result jsonb;
    v_old public.bonus_evaluation;
    v_row public.bonus_evaluation;
begin
    perform app.check_period(p_from, p_to);
    if p_to > now() then
        raise exception 'El periodo aún no termina: usa la vista previa para ver el estimado' using errcode = '22023';
    end if;
    if p_user = v_uid then
        raise exception 'Nadie calcula su propio bono' using errcode = '42501';
    end if;
    select * into v_version from public.bonus_plan_version where id = p_version_id;
    if not found then raise exception 'La versión no existe' using errcode = 'P0002'; end if;
    select * into v_plan from public.bonus_plan where id = v_version.plan_id;
    if not v_plan.active then raise exception 'El plan está inactivo' using errcode = '23514'; end if;
    v_metrics := app.performance_metrics(p_user, p_from, p_to);
    v_why := app.bonus_ineligible(v_plan, v_version, p_user, v_metrics);
    v_result := app.bonus_result(v_version, v_why is null, v_why, v_metrics);

    select * into v_old from public.bonus_evaluation where id = p_id for update;
    if found then
        if v_old.plan_id <> v_plan.id or v_old.employee_id <> p_user or v_old.period_start <> p_from or v_old.period_end <> p_to then
            raise exception 'Ese id ya es otra evaluación' using errcode = '23505';
        end if;
        update public.bonus_evaluation
           set plan_version_id = v_version.id, metrics = v_metrics, result = v_result,
               estimated_clp = (v_result ->> 'totalClp')::bigint, calculated_by = v_uid, calculated_at = now()
         where id = p_id
           and (plan_version_id, metrics, result) is distinct from (v_version.id, v_metrics, v_result)
        returning * into v_row;
        select * into v_row from public.bonus_evaluation where id = p_id;
        return to_jsonb(v_row);
    end if;
    insert into public.bonus_evaluation (id, plan_id, plan_version_id, employee_id, period_start, period_end, metrics,
                                         result, estimated_clp, status, calculated_by)
    values (p_id, v_plan.id, v_version.id, p_user, p_from, p_to, v_metrics, v_result,
            (v_result ->> 'totalClp')::bigint, 'CALCULATED', v_uid)
    returning * into v_row;
    return to_jsonb(v_row);
end $$;

-- Revisión: el dueño o la supervisora (de evaluaciones de empleados). Nadie revisa la suya.
create function public.review_bonus_evaluation(p_id uuid, p_note text) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_row public.bonus_evaluation;
begin
    select * into v_row from public.bonus_evaluation where id = p_id for update;
    if not found then raise exception 'La evaluación no existe' using errcode = 'P0002'; end if;
    if not (app.is_owner()
            or (app.current_member_role() = 'SUPERVISOR'
                and exists (select 1 from public.profile p where p.id = v_row.employee_id and p.role = 'EMPLOYEE'))) then
        raise exception 'Sin permiso para revisar esta evaluación' using errcode = '42501';
    end if;
    if v_row.employee_id = auth.uid() then
        raise exception 'Nadie revisa su propia evaluación' using errcode = '42501';
    end if;
    if length(btrim(coalesce(p_note, ''))) not between 3 and 500 then
        raise exception 'Escribe la revisión (3 a 500 caracteres)' using errcode = '22023';
    end if;
    if v_row.status <> 'CALCULATED' then
        raise exception 'La evaluación ya fue revisada o decidida (%)', v_row.status using errcode = '23514';
    end if;
    update public.bonus_evaluation
       set status = 'REVIEWED', reviewed_by = auth.uid(), reviewed_at = now(), review_note = btrim(p_note)
     where id = p_id returning * into v_row;
    return to_jsonb(v_row);
end $$;

-- Decisión del dueño. Aprobar exige revisión previa; el monto final puede diferir del
-- estimado solo con nota. Aprobar no es pagar.
create function public.decide_bonus_evaluation(p_id uuid, p_decision text, p_final_amount_clp bigint, p_note text) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := app.require_owner();
    v_row public.bonus_evaluation;
    v_note text := nullif(btrim(coalesce(p_note, '')), '');
begin
    select * into v_row from public.bonus_evaluation where id = p_id for update;
    if not found then raise exception 'La evaluación no existe' using errcode = 'P0002'; end if;
    if v_row.employee_id = v_uid then
        raise exception 'Nadie decide su propio bono' using errcode = '42501';
    end if;
    if p_decision not in ('APPROVED', 'REJECTED') then
        raise exception 'Decisión desconocida: %', p_decision using errcode = '22023';
    end if;
    if length(coalesce(v_note, '')) > 500 then
        raise exception 'La nota admite hasta 500 caracteres' using errcode = '22023';
    end if;
    if p_decision = 'APPROVED' then
        if v_row.status <> 'REVIEWED' then
            raise exception 'Primero hay que revisar la evaluación (estado %)', v_row.status using errcode = '23514';
        end if;
        if p_final_amount_clp is null or p_final_amount_clp < 0 then
            raise exception 'Indica el monto final' using errcode = '22023';
        end if;
        if p_final_amount_clp <> v_row.estimated_clp and length(coalesce(v_note, '')) < 5 then
            raise exception 'Un monto distinto del calculado necesita una nota (5 caracteres o más)' using errcode = '22023';
        end if;
    elsif v_row.status not in ('CALCULATED', 'REVIEWED') then
        raise exception 'La evaluación ya fue decidida (%)', v_row.status using errcode = '23514';
    elsif length(coalesce(v_note, '')) < 3 then
        raise exception 'Escribe el motivo del rechazo' using errcode = '22023';
    end if;
    update public.bonus_evaluation
       set status = p_decision, decided_by = v_uid, decided_at = now(), decision_note = v_note,
           final_amount_clp = case when p_decision = 'APPROVED' then p_final_amount_clp end
     where id = p_id returning * into v_row;
    return to_jsonb(v_row);
end $$;

-- Registra el pago de un bono aprobado (una vez). No crea movimientos de caja.
create function public.register_bonus_payment(p_id uuid, p_evaluation_id uuid, p_paid_at timestamptz,
                                              p_reference text, p_note text) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := app.require_owner();
    v_eval public.bonus_evaluation;
    v_row public.bonus_payment;
begin
    select * into v_row from public.bonus_payment where id = p_id;
    if found then
        if v_row.evaluation_id = p_evaluation_id then return to_jsonb(v_row); end if;
        raise exception 'Ese id ya es otro pago' using errcode = '23505';
    end if;
    select * into v_eval from public.bonus_evaluation where id = p_evaluation_id for update;
    if not found then raise exception 'La evaluación no existe' using errcode = 'P0002'; end if;
    if v_eval.status <> 'APPROVED' then
        raise exception 'Solo se paga un bono aprobado (estado %)', v_eval.status using errcode = '23514';
    end if;
    if v_eval.final_amount_clp = 0 then
        raise exception 'El bono aprobado es $0: no hay pago que registrar' using errcode = '23514';
    end if;
    if p_paid_at is null or p_paid_at > now() + interval '5 minutes' then
        raise exception 'Indica cuándo se pagó (no en el futuro)' using errcode = '22023';
    end if;
    insert into public.bonus_payment (id, evaluation_id, amount_clp, paid_at, reference, note, registered_by)
    values (p_id, p_evaluation_id, v_eval.final_amount_clp, p_paid_at, nullif(btrim(p_reference), ''), nullif(btrim(p_note), ''), v_uid)
    returning * into v_row;
    return to_jsonb(v_row);
end $$;

-- ───────────────────────── 6. Permisos, RLS, auditoría ─────────────────────────

revoke all on public.bonus_plan, public.bonus_plan_version, public.bonus_evaluation, public.bonus_payment
    from public, anon, authenticated;
grant select on public.bonus_plan, public.bonus_plan_version, public.bonus_evaluation, public.bonus_payment to authenticated;
alter table public.bonus_plan enable row level security;
alter table public.bonus_plan_version enable row level security;
alter table public.bonus_evaluation enable row level security;
alter table public.bonus_payment enable row level security;

-- Reglas: el personal las lee; cada persona ve también las de sus evaluaciones.
create policy bonus_plan_select on public.bonus_plan for select to authenticated
    using (app.is_staff() or exists (select 1 from public.bonus_evaluation e
                                     where e.plan_id = bonus_plan.id and e.employee_id = auth.uid()));
create policy bonus_plan_version_select on public.bonus_plan_version for select to authenticated
    using (app.is_staff() or exists (select 1 from public.bonus_evaluation e
                                     where e.plan_version_id = bonus_plan_version.id and e.employee_id = auth.uid()));
-- Evaluaciones y pagos: el dueño, todas; la supervisora, las de empleados y las suyas; cada uno, las suyas.
create policy bonus_evaluation_select on public.bonus_evaluation for select to authenticated
    using (app.is_member() and app.may_view_performance(employee_id));
create policy bonus_payment_select on public.bonus_payment for select to authenticated
    using (exists (select 1 from public.bonus_evaluation e where e.id = bonus_payment.evaluation_id));

create trigger bonus_plan_guard before update on public.bonus_plan
    for each row execute function app.guard_bonus_plan_update();
create trigger bonus_plan_version_immutable before update on public.bonus_plan_version
    for each row execute function app.forbid_update();
create trigger bonus_evaluation_guard before update on public.bonus_evaluation
    for each row execute function app.guard_bonus_evaluation_update();
create trigger bonus_payment_immutable before update on public.bonus_payment
    for each row execute function app.forbid_update();

do $$
declare t text;
begin
    foreach t in array array['bonus_plan', 'bonus_plan_version', 'bonus_evaluation', 'bonus_payment'] loop
        execute format('create trigger %I before delete on public.%I for each row execute function app.forbid_delete()',
                       t || '_no_delete', t);
        execute format('create trigger %I before truncate on public.%I for each statement execute function app.forbid_delete()',
                       t || '_no_truncate', t);
        execute format('create trigger %I after insert or update on public.%I for each row execute function app.audit_row()',
                       t || '_audit', t);
    end loop;
end $$;

revoke all on function app.operating_timezone(), app.performance_metric_catalog(), app.check_period(timestamptz, timestamptz),
    app.bonus_components_error(jsonb), app.bonus_result(public.bonus_plan_version, boolean, text, jsonb),
    app.bonus_ineligible(public.bonus_plan, public.bonus_plan_version, uuid, jsonb), app.require_owner(),
    app.guard_bonus_evaluation_update(), app.guard_bonus_plan_update() from public;
-- Las políticas RLS de evaluaciones la usan con la sesión de quien lee.
grant execute on function app.may_view_performance(uuid) to authenticated;

revoke all on function public.employee_performance(uuid, timestamptz, timestamptz, text),
    public.team_performance(timestamptz, timestamptz),
    public.save_bonus_plan(uuid, text, text[], boolean),
    public.publish_bonus_plan_version(uuid, uuid, bigint, numeric, bigint, integer, jsonb, text),
    public.preview_bonus(uuid, uuid, timestamptz, timestamptz),
    public.calculate_bonus_evaluation(uuid, uuid, uuid, timestamptz, timestamptz),
    public.review_bonus_evaluation(uuid, text),
    public.decide_bonus_evaluation(uuid, text, bigint, text),
    public.register_bonus_payment(uuid, uuid, timestamptz, text, text) from public, anon;
grant execute on function public.employee_performance(uuid, timestamptz, timestamptz, text),
    public.team_performance(timestamptz, timestamptz),
    public.save_bonus_plan(uuid, text, text[], boolean),
    public.publish_bonus_plan_version(uuid, uuid, bigint, numeric, bigint, integer, jsonb, text),
    public.preview_bonus(uuid, uuid, timestamptz, timestamptz),
    public.calculate_bonus_evaluation(uuid, uuid, uuid, timestamptz, timestamptz),
    public.review_bonus_evaluation(uuid, text),
    public.decide_bonus_evaluation(uuid, text, bigint, text),
    public.register_bonus_payment(uuid, uuid, timestamptz, text, text) to authenticated;

-- ═════════════ 20261029000300_vigencia_autorizaciones.sql ═════════════
-- Vigencia de 24 horas de las autorizaciones (decisiones del dueño del 29-10-2026, 22:00 y 22:23).
--
-- Una autorizada que no se usa vence 24 horas después de autorizarla; una pendiente, 24 horas
-- después de pedirla. Plazos con la hora del servidor. Una operación que nombra una vencida no
-- la usa: la anulación o corrección se rechaza con incidencia EXPIRED_AUTHORIZATION_USE y la
-- salida con saldo queda en CONFLICT (nota «autorizacion_vencida»). Vencer no toca la estadía,
-- el saldo ni la caja. authorization_requests_view informa expires_at y server_now.
-- Detalle: docs/VIGENCIA_AUTORIZACIONES.md.
--
-- Va sobre 20261029000100 (P21) y 20261029000200 (P22). En DEV se aplicó el 29-10-2026 con
-- auditoria-2026-10-29/sql-para-dev/8_vigencia_24h.sql (mismo cuerpo, más guardas de huella).
-- Resultado: huella de funciones 71|4d74900e1398985ef3e871b11d62dda7.
-- Reversión: supabase/propuestas/revertir_vigencia.sql (deja P21 y P22 de antes de la vigencia).

-- 1. Tipo de incidencia nuevo: uso de una autorización vencida.
alter table public.incident drop constraint incident_type_check;
alter table public.incident add constraint incident_type_check CHECK ((type = ANY (ARRAY['DUPLICATE_PUBLIC_CODE'::text, 'DUPLICATE_ACTIVE_PLATE'::text, 'POSSIBLE_DOUBLE_CHARGE'::text, 'DOUBLE_CLOSE'::text, 'CLOSE_AFTER_VOID'::text, 'UNAUTHORIZED_VOID'::text, 'UNAUTHORIZED_PLATE_CORRECTION'::text, 'PLATE_CORRECTION_MISMATCH'::text, 'PAYMENT_ON_VOIDED_STAY'::text, 'MANUAL'::text, 'UNAUTHORIZED_PAYMENT_VOID'::text, 'UNAUTHORIZED_SPECIAL_TICKET_VOID'::text, 'SHIFT_OVERLAP'::text, 'SPECIAL_TICKET_USED_AFTER_VOID'::text, 'SPECIAL_TICKET_OVERUSED'::text, 'UNAUTHORIZED_SHIFT_CLOSE'::text, 'UNAUTHORIZED_CASH_WITHDRAWAL'::text, 'UNAUTHORIZED_CASH_EXPENSE'::text, 'ELECTRONIC_PAYMENT_NOT_RECEIVED'::text, 'UNAUTHORIZED_EXIT_WITH_BALANCE'::text, 'PAYMENT_VOID_AFTER_CLOSE'::text, 'AUTHORIZED_DUPLICATE_PLATE'::text, 'EXPIRED_AUTHORIZATION_USE'::text])));

-- 2. Plazo de cada solicitud y estado efectivo con la autorizada que vence.
CREATE OR REPLACE FUNCTION app.authorization_deadline(p_req authorization_request)
 RETURNS timestamp with time zone
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO ''
AS $function$
    select case
        when exists (select 1 from public.authorization_application a where a.id = p_req.id) then null
        when p_req.status in ('PENDING_AUTHORIZATION', 'EXPIRED') and p_req.decided_at is null
            then p_req.requested_at + app.authorization_ttl()
        when p_req.status in ('AUTHORIZED', 'EXPIRED') then p_req.decided_at + app.authorization_ttl()
        end
$function$;
CREATE OR REPLACE FUNCTION app.authorization_effective_status(p_req authorization_request)
 RETURNS text
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO ''
AS $function$
    select case
        when exists (select 1 from public.authorization_application a where a.id = p_req.id) then 'APPLIED'
        when p_req.status in ('PENDING_AUTHORIZATION', 'AUTHORIZED') and now() >= app.authorization_deadline(p_req) then 'EXPIRED'
        else p_req.status end
$function$;
revoke all on function app.authorization_deadline(public.authorization_request) from public;

-- 3. Una autorizada que vence conserva quién y cuándo la autorizó.
alter table public.authorization_request drop constraint auth_request_decision;
alter table public.authorization_request add constraint auth_request_decision CHECK (
CASE status
    WHEN 'AUTHORIZED'::text THEN ((decided_by IS NOT NULL) AND (decided_at IS NOT NULL))
    WHEN 'REJECTED'::text THEN ((decided_by IS NOT NULL) AND (decided_at IS NOT NULL))
    WHEN 'EXPIRED'::text THEN ((decided_by IS NULL) = (decided_at IS NULL))
    ELSE ((decided_by IS NULL) AND (decided_at IS NULL))
END);

-- 4. Guarda de cambios (AUTHORIZED → EXPIRED solo si venció) y barrido de vencidas.
CREATE OR REPLACE FUNCTION app.guard_authorization_request_update()
 RETURNS trigger
 LANGUAGE plpgsql
 SET search_path TO ''
AS $function$
begin
    if (new.id, new.request_type, new.stay_id, new.payment_id, new.reason, new.payload, new.requested_by,
        new.requested_at, new.device_id)
       is distinct from
       (old.id, old.request_type, old.stay_id, old.payment_id, old.reason, old.payload, old.requested_by,
        old.requested_at, old.device_id) then
        raise exception 'El contenido de una solicitud no se modifica' using errcode = 'insufficient_privilege';
    end if;
    if new.status = 'EXPIRED' and new.status is distinct from old.status
       and app.authorization_effective_status(old) <> 'EXPIRED' then
        raise exception 'La solicitud aún no vence' using errcode = 'check_violation';
    end if;
    if old.status = 'AUTHORIZED' and new.status = 'EXPIRED'
       and (new.decided_by, new.decided_at, new.decision_note) is not distinct from
           (old.decided_by, old.decided_at, old.decision_note) then
        return new;
    end if;
    if old.status <> 'PENDING_AUTHORIZATION' then
        raise exception 'La solicitud ya fue decidida o cerrada (%)', old.status using errcode = 'check_violation';
    end if;
    return new;
end $function$;
CREATE OR REPLACE FUNCTION app.expire_overdue_authorizations(p_id uuid DEFAULT NULL::uuid)
 RETURNS integer
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO ''
AS $function$
declare
    v_n integer;
begin
    update public.authorization_request r set status = 'EXPIRED'
     where r.status in ('PENDING_AUTHORIZATION', 'AUTHORIZED')
       and (p_id is null or r.id = p_id)
       and app.authorization_effective_status(r) = 'EXPIRED';
    get diagnostics v_n = row_count;
    return v_n;
end $function$;
revoke all on function app.expire_overdue_authorizations(uuid) from public;

-- 5. Pedir una autorización barre antes las vencidas.
CREATE OR REPLACE FUNCTION public.request_authorization(p_id uuid, p_type text, p_stay_id uuid, p_payment_id uuid, p_reason text, p_payload jsonb DEFAULT '{}'::jsonb, p_device_id uuid DEFAULT NULL::uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO ''
AS $function$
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
    -- Las vencidas quedan guardadas como EXPIRED (y en audit_log) antes de mirar nada.
    perform app.expire_overdue_authorizations();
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
end $function$;

-- 6. La vista agrega server_now y el plazo real (cambia la forma: se vuelve a crear).
drop function public.authorization_requests_view(uuid[]);
CREATE OR REPLACE FUNCTION public.authorization_requests_view(p_ids uuid[] DEFAULT NULL::uuid[])
 RETURNS TABLE(id uuid, request_type text, stay_id uuid, payment_id uuid, reason text, payload jsonb, requested_by uuid, requested_at timestamp with time zone, device_id uuid, status text, stored_status text, expires_at timestamp with time zone, decided_by uuid, decided_at timestamp with time zone, decision_note text, applied_at timestamp with time zone, applied_operation_id uuid, server_now timestamp with time zone)
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO ''
AS $function$
    select r.id, r.request_type, r.stay_id, r.payment_id, r.reason, r.payload, r.requested_by, r.requested_at,
           r.device_id, app.authorization_effective_status(r), r.status, app.authorization_deadline(r),
           r.decided_by, r.decided_at, r.decision_note, a.applied_at, a.operation_id, now()
    from public.authorization_request r
    left join public.authorization_application a on a.id = r.id
    where (app.is_staff() or (app.is_member() and r.requested_by = auth.uid()))
      and (p_ids is null or r.id = any ((p_ids)[1:200]))
    order by r.requested_at desc, r.id
    limit 200
$function$;
revoke all on function public.authorization_requests_view(uuid[]) from public, anon;
grant execute on function public.authorization_requests_view(uuid[]) to authenticated;
CREATE OR REPLACE FUNCTION public.authorization_requests_page(p_status text DEFAULT NULL::text, p_type text DEFAULT NULL::text, p_from timestamp with time zone DEFAULT NULL::timestamp with time zone, p_to timestamp with time zone DEFAULT NULL::timestamp with time zone, p_limit integer DEFAULT 50, p_offset integer DEFAULT 0)
 RETURNS TABLE(id uuid, request_type text, stay_id uuid, payment_id uuid, reason text, payload jsonb, requested_by uuid, requester_name text, requested_at timestamp with time zone, device_id uuid, status text, stored_status text, expires_at timestamp with time zone, decided_by uuid, decider_name text, decided_at timestamp with time zone, decision_note text, applied_at timestamp with time zone, applied_operation_id uuid, stay_plate text, stay_public_code text, payment_amount_clp bigint, payment_method_name text, total_count bigint)
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO ''
AS $function$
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
        select r.*, app.authorization_effective_status(r) as eff, app.authorization_deadline(r) as dl,
               a.applied_at as app_at, a.operation_id as app_op
          from public.authorization_request r
          left join public.authorization_application a on a.id = r.id
         where (p_from is null or r.requested_at >= p_from)
           and (p_to is null or r.requested_at < p_to)
           and (p_type is null or r.request_type = p_type)
    )
    select b.id, b.request_type, b.stay_id, b.payment_id, b.reason, b.payload, b.requested_by, rq.display_name,
           b.requested_at, b.device_id, b.eff, b.status, b.dl, b.decided_by,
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
$function$;

-- 7. Una operación que nombra una vencida no la usa (autorizacion_vencida + incidencia).
CREATE OR REPLACE FUNCTION app.authorization_error(p_payload jsonb, p_op_type text, p_stay uuid, p_payment uuid, p_device uuid, p_uid uuid)
 RETURNS text
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO ''
AS $function$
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
    elsif app.authorization_effective_status(v_req) = 'EXPIRED' then
        -- Vencida (24 h desde que se pidió o desde que se autorizó, hora del servidor): no se
        -- usa. Queda guardada como EXPIRED; la operación decide qué incidencia deja.
        perform app.expire_overdue_authorizations(v_req.id);
        return 'autorizacion_vencida';
    elsif v_req.status <> 'AUTHORIZED' then
        return 'autorizacion_no_vigente';
    elsif v_type = 'STAY_PLATE_CORRECTION' and v_req.payload ->> 'plateAfter' is distinct from p_payload ->> 'plateAfter' then
        return 'patente_distinta_a_la_autorizada';
    elsif v_type = 'EXIT_WITH_BALANCE'
          and (p_payload ->> 'balanceClp')::bigint > (v_req.payload ->> 'maxBalanceClp')::bigint then
        return 'saldo_mayor_al_autorizado';
    end if;
    return null;
end $function$;
CREATE OR REPLACE FUNCTION app.ingest_one_v2(p_uid uuid, p_device uuid, p_op jsonb)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO ''
AS $function$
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
                    if v_note = 'autorizacion_vencida' then v_incident := 'EXPIRED_AUTHORIZATION_USE'; end if;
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
                    if v_note = 'autorizacion_vencida' then v_incident := 'EXPIRED_AUTHORIZATION_USE'; end if;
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
end $function$;

-- ═════════════ 20261215000100_dueno_acceso_total.sql ═════════════
-- Dueño con acceso total a lo suyo (15-12-2026, pedido de David para PUNTO PARK).
-- El dueño decide sus propias solicitudes, revisa sus propios retiros y gastos y concilia
-- sus propios cobros electrónicos. Supervisora y empleado: sin cambios.
-- Para un proyecto ya instalado se pega supabase/cliente/3_dueno_acceso_total.sql.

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
