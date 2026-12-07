-- P19 (migración 20261028040000, aplicada en DEV el 28-10-2026; antes propuestas/20261028000600).
-- Va después de P17 y P18. Reversión: propuestas/revertir_p19.sql.
--
-- Problema (reglas aprobadas por el dueño el 28-10-2026):
--   - La aprobación y la ejecución física de un retiro o gasto son hechos distintos, y solo
--     una salida con ejecución confirmada cuenta como efectivo que salió. Hoy solo existe la
--     decisión APPROVED/REJECTED (P17): no hay dónde registrar la ejecución.
--   - Lo pendiente o rechazado se muestra aparte y no altera el efectivo confirmado. Hoy no
--     hay una regla única que diga en qué estado está cada movimiento.
--   - Un pago electrónico «no recibido» no puede provocar un nuevo cobro al cliente mientras
--     se investiga. Hoy el servidor acepta otro PAYMENT_REGISTERED de la misma estadía si
--     viene del mismo teléfono, y deja anular el pago investigado.
--   - La supervisora resuelve incidencias dentro de sus permisos y el dueño todas. Hoy
--     resolve_incident deja a cualquiera del personal resolver una incidencia sobre su propia
--     acción, y un reintento de la misma resolución (doble clic) falla en vez de devolver lo
--     guardado. (Reescribir una resolución ya lo impide app.guard_incident_update.)
--
-- Ajuste del 28-10-2026 (reglas confirmadas por el dueño antes de aplicar): la ejecución
-- se confirma también para lo que registran supervisora o dueño; tras un pago no recibido,
-- solo un nuevo intento habilitado explícitamente; si el pago se recibió, nunca; el arqueo
-- del servidor da también el efectivo confirmado al cierre.
--
-- Qué cambia (solo agrega; no borra ni modifica datos existentes):
--   0. payment_retry_authorization (solo inserciones, auditada) y
--      public.authorize_payment_retry(id, pago, nota): con el pago conciliado como NO
--      recibido (y nunca como recibido), supervisora o dueño habilitan UN nuevo intento de
--      cobro de esa estadía. La supervisora no lo hace sobre un cobro suyo. No resuelve la
--      incidencia.
--   1. cash_movement_execution (solo inserciones, auditada) y
--      public.confirm_cash_movement_execution(id, movimiento, nota): supervisora o dueño
--      activos confirman que un retiro o gasto autorizado (aprobado en la revisión, o
--      registrado por supervisora o dueño) salió de verdad. La supervisora no confirma lo
--      suyo; el dueño, todo. Idempotente por id; una segunda confirmación se rechaza.
--   2. Estado de cada movimiento (una sola regla, app.cash_movement_state_rows):
--        CONFIRMED                   ingreso o ajuste; retiro o gasto con ejecución confirmada.
--        PENDING_REVIEW              en CONFLICT sin revisión.
--        APPROVED_PENDING_EXECUTION  aprobado, o registrado por supervisora o dueño, sin
--                                    ejecución confirmada.
--        REJECTED                    no aprobado: se conserva con importe y motivo; no
--                                    descuenta nada a nadie.
--      Se leen con public.cash_movement_states y public.shift_cash_summary (arqueo del
--      servidor: efectivo confirmado ahora y al cierre, y aparte lo pendiente y lo rechazado).
--   3. public.my_operation_reviews suma el motivo de la revisión, la ejecución y la
--      conciliación de un cobro. Mismo nombre: el APK anterior lee por nombre de columna.
--   4. app.ingest_one_v2, si la estadía tiene un pago conciliado como NO recibido
--      (app.charge_block, según las conciliaciones, no según la incidencia):
--        - PAYMENT_REGISTERED queda en CONFLICT con incidencia POSSIBLE_DOUBLE_CHARGE ligada
--          al pago investigado, y el cobro NO se crea (la operación conserva el payload):
--          'cobro_con_pago_recibido' si después se recibió; 'cobro_con_pago_en_investigacion'
--          sin nuevo intento habilitado; 'reintento_ya_usado' si el intento ya se registró;
--        - PAYMENT_VOIDED de ese pago queda en CONFLICT 'cobro_en_investigacion' sin anular.
--      Vale para cualquier cliente: la regla está en el servidor, no en el teléfono.
--   5. public.resolve_incident: idempotente (la misma resolución de la misma persona devuelve
--      lo guardado; otra distinta se rechaza, como ya hacía el trigger) y la supervisora no
--      resuelve una incidencia sobre su propia operación o cobro. El dueño resuelve todas.
--      Resolver no aprueba, no ejecuta y no habilita cobros.
--
-- Qué NO cambia: aprobar no ejecuta y resolver una incidencia no aprueba ni ejecuta (son
-- tablas distintas); el registro original del pago y de cada movimiento; ningún permiso de
-- lectura ni política existente; el arqueo que envió el teléfono al cerrar (shift.*_cash_clp).
--
-- Reversión: supabase/propuestas/revertir_p19.sql.
-- Pruebas: supabase/propuestas/pruebas/p19_ejecucion_y_bloqueos.sql con
-- supabase/local/validar_propuesta_p19.sh.

-- ───────────────────────── 0. Pago en investigación y nuevo intento ─────────────────────────

-- Un hecho por pago: con el pago confirmado como no recibido, la supervisora o el dueño
-- habilitan explícitamente UN nuevo intento de cobro de esa estadía. Nunca se modifica ni se
-- borra. No resuelve la incidencia ni cambia el pago original.
create table public.payment_retry_authorization (
    id             uuid primary key,
    payment_id     uuid not null unique references public.payment (id) on delete restrict,
    note           text not null check (length(btrim(note)) between 3 and 500),
    authorized_by  uuid not null references public.profile (id),
    authorized_at  timestamptz not null default now()
);

revoke all on public.payment_retry_authorization from public, anon, authenticated;
grant select on public.payment_retry_authorization to authenticated;
alter table public.payment_retry_authorization enable row level security;
-- Igual que payment_reconciliation: personal, todas; los demás, las de sus cobros.
create policy payment_retry_authorization_select on public.payment_retry_authorization for select to authenticated
    using (app.is_staff()
           or (app.is_member() and exists (select 1 from public.payment p
                                           where p.id = payment_id and p.user_id = auth.uid())));

create trigger payment_retry_authorization_no_delete before delete on public.payment_retry_authorization
    for each row execute function app.forbid_delete();
create trigger payment_retry_authorization_no_truncate before truncate on public.payment_retry_authorization
    for each statement execute function app.forbid_delete();
create trigger payment_retry_authorization_immutable before update on public.payment_retry_authorization
    for each row execute function app.forbid_update();
create trigger payment_retry_authorization_audit after insert or update on public.payment_retry_authorization
    for each row execute function app.audit_row();

-- ¿Se puede cobrar de nuevo esta estadía? Devuelve el pago investigado y el motivo del
-- bloqueo, o nada si no hay bloqueo. Se basa en las conciliaciones (hechos), no en el estado
-- de la incidencia: resolverla no desbloquea nada.
--   cobro_con_pago_recibido          el pago se confirmó recibido (aunque sea tarde): no se
--                                    cobra de nuevo nunca.
--   cobro_con_pago_en_investigacion  no recibido y sin nuevo intento habilitado.
--   reintento_ya_usado               el nuevo intento habilitado ya se registró.
create function app.charge_block(p_stay uuid)
    returns table (payment_id uuid, note text)
    language sql stable security definer set search_path = '' as $$
    select p.id,
           case when exists (select 1 from public.payment_reconciliation r
                             where r.payment_id = p.id and r.result = 'RECEIVED') then 'cobro_con_pago_recibido'
                when a.id is null then 'cobro_con_pago_en_investigacion'
                when exists (select 1 from public.payment q
                             where q.stay_id = p_stay and q.id <> p.id and q.created_at >= a.authorized_at)
                     then 'reintento_ya_usado'
           end
    from public.payment p
    left join public.payment_retry_authorization a on a.payment_id = p.id
    where p.stay_id = p_stay and p.status = 'CONFIRMED'
      and exists (select 1 from public.payment_reconciliation r
                  where r.payment_id = p.id and r.result = 'NOT_RECEIVED')
      and (a.id is null
           or exists (select 1 from public.payment_reconciliation r
                      where r.payment_id = p.id and r.result = 'RECEIVED')
           or exists (select 1 from public.payment q
                      where q.stay_id = p_stay and q.id <> p.id and q.created_at >= a.authorized_at))
    order by p.created_at, p.id
    limit 1
$$;
revoke all on function app.charge_block(uuid) from public;

-- Habilita un nuevo intento de cobro de la estadía de un pago confirmado como NO recibido.
-- Supervisora o dueño activos; la supervisora no lo hace sobre un cobro suyo (el dueño sí).
-- Idempotente por p_id. No resuelve la incidencia: son hechos distintos.
create function public.authorize_payment_retry(p_id uuid, p_payment_id uuid, p_note text)
    returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_prev public.payment_retry_authorization;
    v_pay public.payment;
begin
    if not app.is_staff() then
        raise exception 'Solo supervisora o dueño habilitan un nuevo cobro' using errcode = 'insufficient_privilege';
    end if;
    if p_id is null or p_payment_id is null then
        raise exception 'Faltan datos' using errcode = 'invalid_parameter_value';
    end if;
    if length(btrim(coalesce(p_note, ''))) < 3 then
        raise exception 'Falta el motivo' using errcode = 'invalid_parameter_value';
    end if;

    select * into v_prev from public.payment_retry_authorization where id = p_id;
    if found then
        if v_prev.payment_id = p_payment_id and v_prev.authorized_by = v_uid then
            return jsonb_build_object('id', v_prev.id, 'paymentId', v_prev.payment_id,
                                      'authorizedAt', v_prev.authorized_at, 'duplicate', true);
        end if;
        raise exception 'Identificador reutilizado' using errcode = 'unique_violation';
    end if;

    select * into v_pay from public.payment where id = p_payment_id for update;
    if not found then
        raise exception 'Pago inexistente' using errcode = 'no_data_found';
    end if;
    if not app.is_owner() and v_pay.user_id = v_uid then
        raise exception 'Un cobro tuyo lo habilita otra persona o el dueño' using errcode = 'insufficient_privilege';
    end if;
    if not exists (select 1 from public.payment_reconciliation r
                   where r.payment_id = p_payment_id and r.result = 'NOT_RECEIVED') then
        raise exception 'Solo se habilita un nuevo cobro si el pago se confirmó como no recibido' using errcode = 'check_violation';
    end if;
    if exists (select 1 from public.payment_reconciliation r
               where r.payment_id = p_payment_id and r.result = 'RECEIVED') then
        raise exception 'El pago se recibió: no se cobra de nuevo' using errcode = 'check_violation';
    end if;
    if exists (select 1 from public.payment_retry_authorization a where a.payment_id = p_payment_id) then
        raise exception 'El nuevo cobro ya fue habilitado' using errcode = 'check_violation';
    end if;

    insert into public.payment_retry_authorization (id, payment_id, note, authorized_by)
    values (p_id, p_payment_id, btrim(p_note), v_uid);
    return jsonb_build_object('id', p_id, 'paymentId', p_payment_id, 'authorizedAt', now(), 'duplicate', false);
end $$;

-- ───────────────────────── 1. Ingesta ─────────────────────────

-- Cuerpo de P17 (20261028000400) más las líneas marcadas «P19».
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
            elsif nullif(v_payload ->> 'duplicateReason', '') is null and exists (
                    select 1 from public.stay s where s.plate = v_payload ->> 'plate' and s.status = 'ACTIVE') then
                v_result := 'CONFLICT'; v_note := 'patente_ya_activa';
                v_incident := 'DUPLICATE_ACTIVE_PLATE';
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
                if not exists (select 1 from public.authorization_request r
                               where r.stay_id = v_stay.id and r.status = 'AUTHORIZED'
                                 and r.request_type = case v_type when 'STAY_VOIDED' then 'STAY_VOID'
                                                                  else 'STAY_PLATE_CORRECTION' end) then
                    v_result := 'REJECTED'; v_note := 'autorizacion_inexistente';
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
            elsif v_auth = 'AUTHORIZED' then
                if not exists (select 1 from public.authorization_request r
                               where r.payment_id = v_pay.id and r.status = 'AUTHORIZED'
                                 and r.request_type = 'PAYMENT_VOID') then
                    v_result := 'REJECTED'; v_note := 'autorizacion_inexistente';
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
            elsif v_auth = 'REQUIRED_NOT_REQUESTED' then
                v_result := 'CONFLICT'; v_note := 'accion_sensible_sin_autorizacion';
                v_incident := 'UNAUTHORIZED_SPECIAL_TICKET_VOID';
            elsif v_auth = 'AUTHORIZED' then
                -- Aún no hay solicitudes de autorización para tickets en el servidor.
                v_result := 'REJECTED'; v_note := 'autorizacion_inexistente';
            else
                v_result := 'REJECTED'; v_note := 'accion_sensible_no_autorizada';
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
                if v_result = 'ACCEPTED' then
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

-- ───────────────────────── 2. Ejecución de retiros y gastos ─────────────────────────

-- Un hecho por movimiento: su salida física quedó confirmada. Nunca se modifica ni se borra.
create table public.cash_movement_execution (
    id           uuid primary key,
    movement_id  uuid not null unique references public.cash_movement (id) on delete restrict,
    note         text not null check (length(btrim(note)) between 3 and 500),
    executed_by  uuid not null references public.profile (id),
    executed_at  timestamptz not null default now()
);

revoke all on public.cash_movement_execution from public, anon, authenticated;
grant select on public.cash_movement_execution to authenticated;
alter table public.cash_movement_execution enable row level security;
-- Igual que cash_movement_review: personal, todas; los demás, las de sus movimientos.
create policy cash_movement_execution_select on public.cash_movement_execution for select to authenticated
    using (app.is_staff()
           or (app.is_member() and exists (select 1 from public.cash_movement m
                                           where m.id = movement_id and m.submitted_by = auth.uid())));

create trigger cash_movement_execution_no_delete before delete on public.cash_movement_execution
    for each row execute function app.forbid_delete();
create trigger cash_movement_execution_no_truncate before truncate on public.cash_movement_execution
    for each statement execute function app.forbid_delete();
create trigger cash_movement_execution_immutable before update on public.cash_movement_execution
    for each row execute function app.forbid_update();
create trigger cash_movement_execution_audit after insert or update on public.cash_movement_execution
    for each row execute function app.audit_row();

-- Confirma que un retiro o gasto autorizado salió de verdad. Autorizado es: aprobado en la
-- revisión (lo registró un empleado) o registrado por supervisora o dueño (ACCEPTED). Ni
-- una cosa ni la otra demuestra la salida: son dos hechos, también para el personal.
-- Solo supervisora o dueño activos; la supervisora no confirma su propio movimiento (lo
-- confirma otra supervisora o el dueño); el dueño, todo.
-- Idempotente por p_id: repetir la misma llamada devuelve lo guardado.
create function public.confirm_cash_movement_execution(p_id uuid, p_movement_id uuid, p_note text)
    returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_prev public.cash_movement_execution;
    v_move public.cash_movement;
    v_result text;
    v_decision text;
begin
    if not app.is_staff() then
        raise exception 'Solo supervisora o dueño confirman la ejecución' using errcode = 'insufficient_privilege';
    end if;
    if p_id is null or p_movement_id is null then
        raise exception 'Faltan datos' using errcode = 'invalid_parameter_value';
    end if;
    if length(btrim(coalesce(p_note, ''))) < 3 then
        raise exception 'Falta la nota de la ejecución' using errcode = 'invalid_parameter_value';
    end if;

    select * into v_prev from public.cash_movement_execution where id = p_id;
    if found then
        if v_prev.movement_id = p_movement_id and v_prev.executed_by = v_uid then
            return jsonb_build_object('id', v_prev.id, 'movementId', v_prev.movement_id,
                                      'executedAt', v_prev.executed_at, 'duplicate', true);
        end if;
        raise exception 'Identificador de ejecución reutilizado' using errcode = 'unique_violation';
    end if;

    -- Bloquea el movimiento: dos confirmaciones simultáneas se ordenan.
    select * into v_move from public.cash_movement where id = p_movement_id for update;
    if not found then
        raise exception 'Movimiento inexistente' using errcode = 'no_data_found';
    end if;
    if v_move.type not in ('WITHDRAWAL', 'EXPENSE') then
        raise exception 'Solo retiros y gastos se confirman' using errcode = 'check_violation';
    end if;
    select o.result into v_result from public.operation o where o.id = v_move.operation_id;
    if v_result = 'CONFLICT' then
        select r.decision into v_decision from public.cash_movement_review r where r.movement_id = p_movement_id;
        if v_decision is null then
            raise exception 'El movimiento aún no está aprobado' using errcode = 'check_violation';
        end if;
        if v_decision <> 'APPROVED' then
            raise exception 'Un movimiento no aprobado no se ejecuta' using errcode = 'check_violation';
        end if;
    elsif v_result is distinct from 'ACCEPTED' then
        raise exception 'El movimiento no está autorizado' using errcode = 'check_violation';
    end if;
    if not app.is_owner() and (v_move.submitted_by = v_uid or v_move.user_id = v_uid) then
        raise exception 'Tu propio movimiento lo confirma otra persona o el dueño' using errcode = 'insufficient_privilege';
    end if;
    if exists (select 1 from public.cash_movement_execution e where e.movement_id = p_movement_id) then
        raise exception 'La ejecución ya fue confirmada' using errcode = 'check_violation';
    end if;

    insert into public.cash_movement_execution (id, movement_id, note, executed_by)
    values (p_id, p_movement_id, btrim(p_note), v_uid);
    return jsonb_build_object('id', p_id, 'movementId', p_movement_id, 'executedAt', now(), 'duplicate', false);
end $$;

-- ───────────────────────── 3. Estado de cada movimiento y arqueo ─────────────────────────

-- La regla única del estado. Sin filtro de quién mira: solo la usan las funciones de abajo.
create function app.cash_movement_state_rows()
    returns table (movement_id uuid, shift_id uuid, type text, amount_clp bigint, reason text,
                   moved_at timestamptz, user_id uuid, submitted_by uuid, operation_result text,
                   operation_note text, state text, review_decision text, review_note text,
                   reviewed_by uuid, reviewed_at timestamptz, executed_by uuid, executed_at timestamptz,
                   execution_note text)
    language sql stable security definer set search_path = '' as $$
    select m.id, m.shift_id, m.type, m.amount_clp, m.reason, m.moved_at, m.user_id, m.submitted_by,
           o.result, o.result_note,
           -- Un retiro o gasto solo es efectivo que salió con su ejecución confirmada.
           case when m.type not in ('WITHDRAWAL', 'EXPENSE') then 'CONFIRMED'
                when r.decision = 'REJECTED' then 'REJECTED'
                when e.id is not null then 'CONFIRMED'
                when o.result = 'ACCEPTED' or r.decision = 'APPROVED' then 'APPROVED_PENDING_EXECUTION'
                else 'PENDING_REVIEW' end,
           r.decision, r.note, r.reviewed_by, r.reviewed_at, e.executed_by, e.executed_at, e.note
    from public.cash_movement m
    left join public.operation o on o.id = m.operation_id
    left join public.cash_movement_review r on r.movement_id = m.id
    left join public.cash_movement_execution e on e.movement_id = m.id
$$;
revoke all on function app.cash_movement_state_rows() from public;

-- Estado de los movimientos que quien consulta puede ver (mismas reglas que cash_movement):
-- personal, todos; los demás, los que enviaron. Con p_shift_ids, solo de esas cajas
-- (como mucho 200); sin él, los 500 más recientes.
create function public.cash_movement_states(p_shift_ids uuid[] default null)
    returns table (movement_id uuid, shift_id uuid, type text, amount_clp bigint, reason text,
                   moved_at timestamptz, user_id uuid, submitted_by uuid, operation_result text,
                   operation_note text, state text, review_decision text, review_note text,
                   reviewed_by uuid, reviewed_at timestamptz, executed_by uuid, executed_at timestamptz,
                   execution_note text)
    language sql stable security definer set search_path = '' as $$
    select s.* from app.cash_movement_state_rows() s
    where (app.is_staff() or (app.is_member() and s.submitted_by = auth.uid()))
      and (p_shift_ids is null or s.shift_id = any ((p_shift_ids)[1:200]))
    order by s.moved_at desc, s.movement_id
    limit 500
$$;

-- Arqueo del servidor de cada caja visible (personal, todas; los demás, las que abrieron o
-- cerraron): efectivo confirmado y, aparte, lo pendiente y lo rechazado, con las revisiones
-- y ejecuciones que existan al consultar. Para una caja cerrada también da el efectivo
-- confirmado tal como estaba cuando el servidor recibió el cierre (solo ejecuciones hasta
-- entonces) y cuántas
-- revisiones y ejecuciones llegaron después: el panel distingue el cierre histórico de lo
-- posterior. El arqueo que envió el teléfono al cerrar se devuelve tal cual (phone_*).
create function public.shift_cash_summary(p_shift_ids uuid[])
    returns table (shift_id uuid, status text, closed_at timestamptz, opening_float_clp bigint, cash_sales_clp bigint,
                   deposits_clp bigint, adjustments_clp bigint,
                   withdrawals_confirmed_clp bigint, expenses_confirmed_clp bigint,
                   pending_review_clp bigint, approved_pending_execution_clp bigint, rejected_clp bigint,
                   expected_confirmed_clp bigint, declared_cash_clp bigint, difference_vs_confirmed_clp bigint,
                   expected_confirmed_at_close_clp bigint, changes_after_close integer,
                   phone_expected_cash_clp bigint, phone_difference_clp bigint)
    language sql stable security definer set search_path = '' as $$
    with sh as (
        -- cut: cuando el servidor recibió el cierre. Revisiones y ejecuciones ocurren en el
        -- servidor, así que se comparan con su reloj, no con el del teléfono.
        select s.*, (select o.received_at from public.operation o where o.id = s.close_operation_id) as cut
        from public.shift s
        where s.id = any ((coalesce(p_shift_ids, '{}'::uuid[]))[1:200])
          and (app.is_staff()
               or (app.is_member() and (s.open_submitted_by = auth.uid() or s.close_submitted_by = auth.uid())))
    ), mv as (
        select r.shift_id,
               coalesce(sum(r.amount_clp) filter (where r.type = 'DEPOSIT'), 0) as deposits,
               coalesce(sum(r.amount_clp) filter (where r.type = 'ADJUSTMENT'), 0) as adjustments,
               coalesce(sum(r.amount_clp) filter (where r.type = 'WITHDRAWAL' and r.state = 'CONFIRMED'), 0) as w_ok,
               coalesce(sum(r.amount_clp) filter (where r.type = 'EXPENSE' and r.state = 'CONFIRMED'), 0) as e_ok,
               coalesce(sum(r.amount_clp) filter (where r.state = 'PENDING_REVIEW'), 0) as pending,
               coalesce(sum(r.amount_clp) filter (where r.state = 'APPROVED_PENDING_EXECUTION'), 0) as approved,
               coalesce(sum(r.amount_clp) filter (where r.state = 'REJECTED'), 0) as rejected,
               -- Al cierre: solo lo ejecutado hasta entonces.
               coalesce(sum(r.amount_clp) filter (where r.type in ('WITHDRAWAL', 'EXPENSE')
                                                     and r.executed_at <= sh.cut), 0) as out_at_close,
               count(*) filter (where r.reviewed_at > sh.cut)
                 + count(*) filter (where r.executed_at > sh.cut) as after_close
        from app.cash_movement_state_rows() r
        join sh on sh.id = r.shift_id
        group by r.shift_id, sh.cut
    ), pay as (
        select p.shift_ref, coalesce(sum(p.amount_clp), 0) as cash
        from public.payment p
        where p.status = 'CONFIRMED' and p.method_kind = 'CASH'
          and p.shift_ref in (select id::text from sh)
        group by p.shift_ref
    )
    select sh.id, sh.status, sh.closed_at, sh.opening_float_clp, coalesce(pay.cash, 0),
           coalesce(mv.deposits, 0), coalesce(mv.adjustments, 0), coalesce(mv.w_ok, 0), coalesce(mv.e_ok, 0),
           coalesce(mv.pending, 0), coalesce(mv.approved, 0), coalesce(mv.rejected, 0),
           x.base - coalesce(mv.w_ok, 0) - coalesce(mv.e_ok, 0), sh.declared_cash_clp,
           sh.declared_cash_clp - (x.base - coalesce(mv.w_ok, 0) - coalesce(mv.e_ok, 0)),
           case when sh.cut is not null then x.base - coalesce(mv.out_at_close, 0) end,
           coalesce(mv.after_close, 0)::integer,
           sh.expected_cash_clp, sh.difference_clp
    from sh
    left join mv on mv.shift_id = sh.id
    left join pay on pay.shift_ref = sh.id::text
    cross join lateral (select sh.opening_float_clp + coalesce(pay.cash, 0) + coalesce(mv.deposits, 0)
                               + coalesce(mv.adjustments, 0) as base) x
    order by sh.opened_at
$$;

-- ───────────────────────── 4. Estado para el teléfono ─────────────────────────

-- Igual que en P17 más: motivo de la revisión, ejecución confirmada y, si es un cobro, su
-- última conciliación. El APK anterior lee por nombre y no ve las columnas nuevas.
drop function public.my_operation_reviews(uuid[]);
create function public.my_operation_reviews(p_operation_ids uuid[])
    returns table (operation_id uuid, result text, note text, incident_type text, incident_status text,
                   incident_resolved_at timestamptz, review_decision text, reviewed_at timestamptz,
                   review_note text, executed_at timestamptz, reconciliation_result text)
    language sql stable security definer set search_path = '' as $$
    select o.id, o.result, o.result_note, i.type, i.status, i.resolved_at, r.decision, r.reviewed_at,
           r.note, e.executed_at, pr.result
    from public.operation o
    left join lateral (select x.type, x.status, x.resolved_at from public.incident x
                       where x.operation_id = o.id order by x.created_at limit 1) i on true
    left join public.cash_movement m on m.operation_id = o.id
    left join public.cash_movement_review r on r.movement_id = m.id
    left join public.cash_movement_execution e on e.movement_id = m.id
    left join lateral (select y.result from public.payment p
                       join public.payment_reconciliation y on y.payment_id = p.id
                       where p.operation_id = o.id
                       order by y.reconciled_at desc, y.result limit 1) pr on true
    where app.is_member()
      and o.submitted_by = auth.uid()
      and o.id = any ((coalesce(p_operation_ids, '{}'::uuid[]))[1:200])
$$;

-- ───────────────────────── 5. Resolver incidencias ─────────────────────────

-- ¿La incidencia trata de algo que hizo p_uid? (su operación, su cobro o su movimiento)
create function app.incident_involves(p_incident public.incident, p_uid uuid) returns boolean
    language sql stable security definer set search_path = '' as $$
    select exists (select 1 from public.operation o
                   where o.id = p_incident.operation_id and (o.submitted_by = p_uid or o.actor_user_id = p_uid))
        or exists (select 1 from public.payment p where p.id = p_incident.payment_id and p.user_id = p_uid)
$$;
revoke all on function app.incident_involves(public.incident, uuid) from public;

create or replace function public.resolve_incident(p_incident_id uuid, p_resolution text) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_inc public.incident;
begin
    if not app.is_staff() then
        raise exception 'Solo supervisora o dueño resuelven incidencias' using errcode = 'insufficient_privilege';
    end if;
    if length(btrim(coalesce(p_resolution, ''))) < 3 then
        raise exception 'Falta la resolución' using errcode = 'invalid_parameter_value';
    end if;
    select * into v_inc from public.incident where id = p_incident_id for update;
    if not found then
        raise exception 'Incidencia inexistente' using errcode = 'no_data_found';
    end if;
    -- P19: idempotente. La misma resolución devuelve lo guardado; nada la reescribe.
    if v_inc.status = 'RESOLVED' then
        if v_inc.resolved_by = v_uid and v_inc.resolution = btrim(p_resolution) then
            return jsonb_build_object('id', p_incident_id, 'status', 'RESOLVED', 'duplicate', true);
        end if;
        raise exception 'La incidencia ya fue resuelta' using errcode = 'check_violation';
    end if;
    -- P19: la supervisora no resuelve lo que trata de ella misma; el dueño, todo.
    if not app.is_owner() and app.incident_involves(v_inc, v_uid) then
        raise exception 'Una incidencia sobre algo tuyo la resuelve otra persona o el dueño'
            using errcode = 'insufficient_privilege';
    end if;
    update public.incident
       set status = 'RESOLVED', resolved_by = v_uid, resolved_at = now(), resolution = btrim(p_resolution)
     where id = p_incident_id;
    return jsonb_build_object('id', p_incident_id, 'status', 'RESOLVED', 'duplicate', false);
end $$;

-- ───────────────────────── Quién puede llamar a qué ─────────────────────────

revoke all on function public.confirm_cash_movement_execution(uuid, uuid, text) from public, anon;
revoke all on function public.authorize_payment_retry(uuid, uuid, text) from public, anon;
revoke all on function public.cash_movement_states(uuid[]) from public, anon;
revoke all on function public.shift_cash_summary(uuid[]) from public, anon;
revoke all on function public.my_operation_reviews(uuid[]) from public, anon;
grant execute on function public.confirm_cash_movement_execution(uuid, uuid, text) to authenticated;
grant execute on function public.authorize_payment_retry(uuid, uuid, text) to authenticated;
grant execute on function public.cash_movement_states(uuid[]) to authenticated;
grant execute on function public.shift_cash_summary(uuid[]) to authenticated;
grant execute on function public.my_operation_reviews(uuid[]) to authenticated;
