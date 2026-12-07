-- Fase 4 · 3/3: funciones de la API (RPC). Preparadas, aún sin cliente.
--
-- Son la única vía de escritura para estancias, cobros, operaciones,
-- solicitudes e incidencias. Corren como SECURITY DEFINER para poder escribir
-- en tablas que authenticated no puede tocar, y por eso:
-- - fijan siempre el autor con auth.uid(), nunca con un dato del cliente;
-- - exigen un perfil activo (app.current_member_role());
-- - usan search_path vacío y nombres calificados.
-- El contrato completo está en supabase/CONTRATO_SINCRONIZACION.md.

-- ───────────────────────── Dispositivos ─────────────────────────

create function public.register_device(p_device_id uuid, p_name text) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_existing public.device;
begin
    if app.current_member_role() is null then
        raise exception 'Cuenta sin acceso' using errcode = 'insufficient_privilege';
    end if;
    select * into v_existing from public.device where id = p_device_id;
    if found then
        if not v_existing.active then
            raise exception 'Dispositivo desactivado' using errcode = 'insufficient_privilege';
        end if;
        return jsonb_build_object('deviceId', p_device_id, 'status', 'ALREADY_REGISTERED');
    end if;
    insert into public.device (id, name, registered_by) values (p_device_id, btrim(p_name), v_uid);
    return jsonb_build_object('deviceId', p_device_id, 'status', 'REGISTERED');
end $$;

-- ───────────────────────── Ingesta de operaciones ─────────────────────────

create function app.incident(p_type text, p_stay uuid, p_payment uuid, p_op uuid, p_text text) returns void
    language sql security definer set search_path = '' as $$
    insert into public.incident (type, stay_id, payment_id, operation_id, description)
    values (p_type, p_stay, p_payment, p_op, p_text)
$$;

-- Procesa UNA operación ya validada en forma. Devuelve {operationId, status, note}.
-- status: ACCEPTED | DUPLICATE | CONFLICT | REJECTED (guardadas) o DEFERRED (no guardada: reintentar).
create function app.ingest_one(p_uid uuid, p_device uuid, p_op jsonb) returns jsonb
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

    -- 2. Autor: solo se acepta el usuario autenticado que envía. Una operación de
    --    otra persona espera a que esa persona sincronice; null = anterior a las cuentas.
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

    v_stay_id := (v_payload ->> 'stayUuid')::uuid;
    if v_stay_id is null then
        v_result := 'REJECTED'; v_note := coalesce(v_note, 'falta_stayUuid');
    end if;
    select * into v_stay from public.stay where id = v_stay_id;

    -- 4. Decidir el resultado antes de escribir (operation es inmutable).
    if v_result = 'ACCEPTED' then
        case v_type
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
                -- El teléfono no puede declarar un pago verificado ni contradecir su método.
                v_result := 'REJECTED'; v_note := 'verificacion_no_permitida';
            elsif v_stay.status = 'VOIDED' then
                v_result := 'CONFLICT'; v_note := 'cobro_de_estancia_anulada';
                v_incident := 'PAYMENT_ON_VOIDED_STAY';
            elsif exists (select 1 from public.payment p
                          where p.stay_id = v_stay.id and p.status = 'CONFIRMED' and p.device_id <> p_device) then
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
                -- Solo vale si el servidor tiene una solicitud autorizada para esa estancia.
                if not exists (select 1 from public.authorization_request r
                               where r.stay_id = v_stay.id and r.status = 'AUTHORIZED'
                                 and r.request_type = case v_type when 'STAY_VOIDED' then 'STAY_VOID'
                                                                  else 'STAY_PLATE_CORRECTION' end) then
                    v_result := 'REJECTED'; v_note := 'autorizacion_inexistente';
                end if;
            elsif v_auth = 'REQUIRED_NOT_REQUESTED' then
                -- Ya ocurrió en el teléfono sin flujo de autorización (fase 3): se
                -- registra tal cual, en conflicto y con incidencia para revisión.
                v_result := 'CONFLICT'; v_note := 'accion_sensible_sin_autorizacion';
                v_incident := case v_type when 'STAY_VOIDED' then 'UNAUTHORIZED_VOID'
                                          else 'UNAUTHORIZED_PLATE_CORRECTION' end;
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

        if v_result <> 'REJECTED' then
            case v_type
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
            end case;
        end if;

        if v_incident is not null then
            v_incident_text := format('Operación %s del teléfono %s: %s', v_type, p_device, v_note);
            perform app.incident(v_incident,
                                 case when v_result = 'REJECTED' then null else coalesce(v_stay.id, v_stay_id) end,
                                 case when v_type = 'PAYMENT_REGISTERED' then v_payment_id end,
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
revoke all on function app.ingest_one(uuid, uuid, jsonb) from public;
revoke all on function app.incident(text, uuid, uuid, uuid, text) from public;

-- Recibe un lote de la cola de un teléfono y responde por cada operación.
-- Cada operación se procesa por separado: una rechazada no detiene las demás.
create function public.ingest_operations(p_device_id uuid, p_operations jsonb) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_op jsonb;
    v_out jsonb := '[]'::jsonb;
begin
    if app.current_member_role() is null then
        raise exception 'Cuenta sin acceso' using errcode = 'insufficient_privilege';
    end if;
    if not exists (select 1 from public.device d where d.id = p_device_id and d.active) then
        raise exception 'Dispositivo no registrado o desactivado' using errcode = 'insufficient_privilege';
    end if;
    if jsonb_typeof(p_operations) <> 'array' or jsonb_array_length(p_operations) > 100 then
        raise exception 'Se espera una lista de 1 a 100 operaciones' using errcode = 'invalid_parameter_value';
    end if;

    for v_op in select value from jsonb_array_elements(p_operations) loop
        begin
            if (v_op ->> 'deviceId')::uuid is distinct from p_device_id then
                v_out := v_out || jsonb_build_object('operationId', v_op ->> 'operationId',
                                                     'status', 'REJECTED', 'note', 'dispositivo_distinto');
                continue;
            end if;
            v_out := v_out || app.ingest_one(v_uid, p_device_id, v_op);
        exception when invalid_text_representation or numeric_value_out_of_range or invalid_parameter_value
                       or not_null_violation or check_violation then
            -- Operación mal formada (p. ej. un UUID inválido): no se puede guardar.
            v_out := v_out || jsonb_build_object('operationId', v_op ->> 'operationId',
                                                 'status', 'REJECTED', 'note', left('mal_formada: ' || sqlerrm, 300));
        end;
    end loop;
    return v_out;
end $$;

-- ───────────────────────── Autorizaciones ─────────────────────────

-- Crea una solicitud a nombre de quien está autenticado. Idempotente por id.
create function public.request_authorization(
    p_id uuid, p_type text, p_stay_id uuid, p_payment_id uuid, p_reason text,
    p_payload jsonb default '{}'::jsonb, p_device_id uuid default null) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_prev public.authorization_request;
begin
    if app.current_member_role() is null then
        raise exception 'Cuenta sin acceso' using errcode = 'insufficient_privilege';
    end if;
    select * into v_prev from public.authorization_request where id = p_id;
    if found then
        if v_prev.requested_by <> v_uid then
            raise exception 'Identificador de solicitud ya usado' using errcode = 'unique_violation';
        end if;
        return jsonb_build_object('id', p_id, 'status', v_prev.status);
    end if;
    insert into public.authorization_request (id, request_type, stay_id, payment_id, reason, payload, requested_by, device_id)
    values (p_id, p_type, p_stay_id, p_payment_id, btrim(p_reason), coalesce(p_payload, '{}'::jsonb), v_uid, p_device_id);
    return jsonb_build_object('id', p_id, 'status', 'PENDING_AUTHORIZATION');
end $$;

-- Decide una solicitud. La decisión queda a nombre de auth.uid().
-- Dueño: cualquier tipo. Supervisora: solo los tipos que el dueño habilitó en
-- authorization_rule (vacía al inicio, decisión P7). Nadie decide lo que pidió.
create function public.decide_authorization(p_request_id uuid, p_decision text, p_note text default null) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_role text := app.current_member_role();
    v_req public.authorization_request;
begin
    if p_decision not in ('AUTHORIZED', 'REJECTED') then
        raise exception 'Decisión inválida' using errcode = 'invalid_parameter_value';
    end if;
    select * into v_req from public.authorization_request where id = p_request_id for update;
    if not found then
        raise exception 'Solicitud inexistente' using errcode = 'no_data_found';
    end if;
    if v_role is null or not (
        v_role = 'OWNER'
        or (v_role = 'SUPERVISOR' and exists (
                select 1 from public.authorization_rule r
                where r.request_type = v_req.request_type and r.supervisor_may_decide))) then
        raise exception 'Sin permiso para decidir solicitudes %', v_req.request_type using errcode = 'insufficient_privilege';
    end if;
    if v_req.requested_by = v_uid then
        raise exception 'Nadie puede decidir su propia solicitud' using errcode = 'insufficient_privilege';
    end if;
    update public.authorization_request
       set status = p_decision, decided_by = v_uid, decided_at = now(), decision_note = p_note
     where id = p_request_id;
    return jsonb_build_object('id', p_request_id, 'status', p_decision, 'decidedBy', v_uid);
end $$;

-- ───────────────────────── Incidencias ─────────────────────────

create function public.resolve_incident(p_incident_id uuid, p_resolution text) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
begin
    if not app.is_staff() then
        raise exception 'Solo supervisora o dueño resuelven incidencias' using errcode = 'insufficient_privilege';
    end if;
    if length(btrim(coalesce(p_resolution, ''))) < 3 then
        raise exception 'Falta la resolución' using errcode = 'invalid_parameter_value';
    end if;
    update public.incident
       set status = 'RESOLVED', resolved_by = v_uid, resolved_at = now(), resolution = btrim(p_resolution)
     where id = p_incident_id;
    if not found then
        raise exception 'Incidencia inexistente' using errcode = 'no_data_found';
    end if;
    return jsonb_build_object('id', p_incident_id, 'status', 'RESOLVED');
end $$;

-- ───────────────────────── Quién puede llamar a qué ─────────────────────────

revoke all on function public.register_device(uuid, text) from public, anon;
revoke all on function public.ingest_operations(uuid, jsonb) from public, anon;
revoke all on function public.request_authorization(uuid, text, uuid, uuid, text, jsonb, uuid) from public, anon;
revoke all on function public.decide_authorization(uuid, text, text) from public, anon;
revoke all on function public.resolve_incident(uuid, text) from public, anon;

grant execute on function public.register_device(uuid, text) to authenticated;
grant execute on function public.ingest_operations(uuid, jsonb) to authenticated;
grant execute on function public.request_authorization(uuid, text, uuid, uuid, text, jsonb, uuid) to authenticated;
grant execute on function public.decide_authorization(uuid, text, text) to authenticated;
grant execute on function public.resolve_incident(uuid, text) to authenticated;
