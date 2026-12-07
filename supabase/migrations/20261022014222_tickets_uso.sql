-- Migración 20261022000200_tickets_uso: uso de tickets especiales (SERVER_V3).
--
-- Agrega SPECIAL_TICKET_USED: el teléfono informa cada vez que aplica un ticket
-- especial a una estancia. Hasta ahora el contador de usos vivía solo en el
-- teléfono. Mismo RPC (`ingest_operations`), misma envoltura, misma idempotencia.
--
-- Diseño: la función v2 `app.ingest_one` no se toca por dentro; se renombra a
-- `app.ingest_one_v2` y la nueva `app.ingest_one` atiende solo el tipo nuevo y
-- delega todo lo demás, así lo v1 y lo v2 siguen siendo exactamente lo mismo.
--
-- El uso ya ocurrió en el teléfono (el cliente ya pagó con ese ticket): nunca se
-- rechaza por reglas de negocio. Si el servidor ve un problema (ticket anulado
-- antes del uso o usos por encima del máximo), lo guarda en CONFLICT con una
-- incidencia para revisión, igual que las anulaciones sin autorización.

-- ───────────────────────── Tipos permitidos ─────────────────────────

alter table public.operation drop constraint operation_type_check;
alter table public.operation add constraint operation_type_check check (type in (
    'STAY_ENTRY_REGISTERED', 'STAY_CLOSED', 'PAYMENT_REGISTERED', 'STAY_VOIDED', 'STAY_PLATE_CORRECTED',
    'PAYMENT_VOIDED', 'SHIFT_OPENED', 'SHIFT_CLOSED', 'CASH_MOVEMENT_REGISTERED',
    'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET_VOIDED',
    -- v3
    'SPECIAL_TICKET_USED'));

alter table public.incident drop constraint incident_type_check;
alter table public.incident add constraint incident_type_check check (type in (
    'DUPLICATE_PUBLIC_CODE', 'DUPLICATE_ACTIVE_PLATE', 'POSSIBLE_DOUBLE_CHARGE',
    'DOUBLE_CLOSE', 'CLOSE_AFTER_VOID', 'UNAUTHORIZED_VOID',
    'UNAUTHORIZED_PLATE_CORRECTION', 'PLATE_CORRECTION_MISMATCH', 'PAYMENT_ON_VOIDED_STAY',
    'MANUAL',
    'UNAUTHORIZED_PAYMENT_VOID', 'UNAUTHORIZED_SPECIAL_TICKET_VOID', 'SHIFT_OVERLAP',
    -- v3
    'SPECIAL_TICKET_USED_AFTER_VOID', 'SPECIAL_TICKET_OVERUSED'));

-- ───────────────────────── Usos de tickets especiales ─────────────────────────

-- Un uso por (ticket, estancia), igual que en el teléfono. Es un hecho: no cambia.
create table public.special_ticket_use (
    id            uuid primary key,
    ticket_id     uuid not null references public.special_ticket_issue (id) on delete restrict,
    stay_id       uuid not null references public.stay (id) on delete restrict,
    used_at       timestamptz not null,
    device_id     uuid not null references public.device (id),
    user_id       uuid references public.profile (id),
    submitted_by  uuid not null references public.profile (id),
    shift_ref     text,
    operation_id  uuid not null unique references public.operation (id),
    created_at    timestamptz not null default now(),
    unique (ticket_id, stay_id)
);
create index special_ticket_use_ticket_idx on public.special_ticket_use (ticket_id);
create index special_ticket_use_submitted_by_idx on public.special_ticket_use (submitted_by, used_at);

revoke all on public.special_ticket_use from public, anon, authenticated;
grant select on public.special_ticket_use to authenticated;
alter table public.special_ticket_use enable row level security;
create policy special_ticket_use_select on public.special_ticket_use for select to authenticated
    using (app.is_owner() or (app.is_member() and submitted_by = auth.uid()));

create trigger special_ticket_use_no_delete before delete on public.special_ticket_use
    for each row execute function app.forbid_delete();
create trigger special_ticket_use_no_truncate before truncate on public.special_ticket_use
    for each statement execute function app.forbid_delete();
create trigger special_ticket_use_immutable before update on public.special_ticket_use
    for each row execute function app.forbid_update();
create trigger special_ticket_use_audit after insert or update on public.special_ticket_use
    for each row execute function app.audit_row();

-- ───────────────────────── Ingesta v3 ─────────────────────────

alter function app.ingest_one(uuid, uuid, jsonb) rename to ingest_one_v2;
revoke all on function app.ingest_one_v2(uuid, uuid, jsonb) from public;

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
    v_result text := 'ACCEPTED';
    v_note text;
    v_incident text;
    v_use_id uuid;
    v_ticket public.special_ticket_issue;
    v_stay public.stay;
    v_used_at timestamptz;
    v_uses bigint;
begin
    if v_type is distinct from 'SPECIAL_TICKET_USED' then
        return app.ingest_one_v2(p_uid, p_device, p_op);
    end if;

    -- Mismo tratamiento del payload, del hash y de la idempotencia que v1/v2.
    v_payload := case jsonb_typeof(p_op -> 'payload')
                     when 'string' then (p_op ->> 'payload')::jsonb
                     else p_op -> 'payload' end;
    if v_payload is null or jsonb_typeof(v_payload) <> 'object' then
        return jsonb_build_object('operationId', v_id, 'status', 'REJECTED', 'note', 'payload_invalido');
    end if;
    v_hash := md5((p_op - 'payload' || jsonb_build_object('payload', v_payload))::text);

    select * into v_prev from public.operation where id = v_id;
    if found then
        if v_prev.payload_hash = v_hash and v_prev.device_id = p_device then
            return jsonb_build_object('operationId', v_id,
                'status', case v_prev.result when 'ACCEPTED' then 'DUPLICATE' else v_prev.result end,
                'note', v_prev.result_note);
        end if;
        return jsonb_build_object('operationId', v_id, 'status', 'REJECTED', 'note', 'operation_id_reutilizado');
    end if;

    if v_claimed is null then
        v_actor := null;
    elsif v_claimed = p_uid::text then
        v_actor := p_uid;
    else
        return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'autor_distinto_de_la_sesion');
    end if;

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

    -- Forma del payload, antes de convertir nada.
    if v_result = 'ACCEPTED' then
        if p_op ->> 'entityType' is distinct from 'SPECIAL_TICKET' then
            v_result := 'REJECTED'; v_note := 'entityType_invalido';
        elsif not app.j_uuid(v_payload, 'useUuid')
              or lower(v_payload ->> 'useUuid') is distinct from lower(p_op ->> 'entityUuid') then
            v_result := 'REJECTED'; v_note := 'useUuid_invalido';
        elsif not app.j_uuid(v_payload, 'issueUuid') then
            v_result := 'REJECTED'; v_note := 'issueUuid_invalido';
        elsif not app.j_uuid(v_payload, 'stayUuid')
              or lower(v_payload ->> 'stayUuid') is distinct from lower(p_op ->> 'stayUuid') then
            v_result := 'REJECTED'; v_note := 'stayUuid_invalido';
        elsif not app.j_millis(v_payload, 'usedAt') then
            v_result := 'REJECTED'; v_note := 'usedAt_invalido';
        end if;
    end if;

    if v_result = 'ACCEPTED' then
        v_use_id := (v_payload ->> 'useUuid')::uuid;
        v_used_at := to_timestamp((v_payload ->> 'usedAt')::bigint / 1000.0);
        select * into v_ticket from public.special_ticket_issue where id = (v_payload ->> 'issueUuid')::uuid;
        select * into v_stay from public.stay where id = (v_payload ->> 'stayUuid')::uuid;
        if v_ticket.id is null then
            if exists (select 1 from public.operation o
                       where o.entity_id = (v_payload ->> 'issueUuid')::uuid
                         and o.type = 'SPECIAL_TICKET_ISSUED' and o.result = 'REJECTED') then
                v_result := 'REJECTED'; v_note := 'ticket_rechazado';
            else
                -- La emisión llegará después (p. ej. diferida): reintentar.
                return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'ticket_aun_no_recibido');
            end if;
        elsif v_stay.id is null then
            return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'estancia_aun_no_recibida');
        elsif exists (select 1 from public.special_ticket_use u where u.id = v_use_id) then
            v_result := 'REJECTED'; v_note := 'uso_ya_existe';
        elsif exists (select 1 from public.special_ticket_use u
                      where u.ticket_id = v_ticket.id and u.stay_id = v_stay.id) then
            v_result := 'REJECTED'; v_note := 'ticket_ya_usado_en_esta_estancia';
        elsif v_ticket.status = 'VOIDED' and v_ticket.voided_at <= v_used_at then
            v_result := 'CONFLICT'; v_note := 'uso_de_ticket_anulado';
            v_incident := 'SPECIAL_TICKET_USED_AFTER_VOID';
        else
            select count(*) into v_uses from public.special_ticket_use u where u.ticket_id = v_ticket.id;
            if v_ticket.max_uses is not null and v_uses >= v_ticket.max_uses then
                v_result := 'CONFLICT'; v_note := 'usos_por_encima_del_maximo';
                v_incident := 'SPECIAL_TICKET_OVERUSED';
            end if;
        end if;
    end if;

    begin
        insert into public.operation (
            id, device_id, client_seq, type, entity_type, entity_id, stay_id, causation_operation_id,
            submitted_by, actor_user_id, client_actor_ref, client_shift_ref, authorization_status,
            schema_version, payload, payload_hash, occurred_at, result, result_note)
        values (
            v_id, p_device, (p_op ->> 'seq')::bigint, v_type, p_op ->> 'entityType', (p_op ->> 'entityUuid')::uuid,
            v_stay.id, (p_op ->> 'causationOperationId')::uuid,
            p_uid, v_actor, v_claimed, nullif(p_op ->> 'shiftRef', ''), v_auth,
            (p_op ->> 'schemaVersion')::int, v_payload, v_hash,
            to_timestamp((p_op ->> 'createdAt')::bigint / 1000.0), v_result, v_note);

        -- El uso se registra también en conflicto: ya ocurrió y debe contarse.
        if v_result <> 'REJECTED' then
            insert into public.special_ticket_use (
                id, ticket_id, stay_id, used_at, device_id, user_id, submitted_by, shift_ref, operation_id)
            values (
                v_use_id, v_ticket.id, v_stay.id, v_used_at, p_device, v_actor, p_uid,
                nullif(p_op ->> 'shiftRef', ''), v_id);
        end if;

        if v_incident is not null then
            perform app.incident(v_incident, v_stay.id, null, v_id,
                                 format('Operación %s del teléfono %s: %s', v_type, p_device, v_note));
        end if;
    exception when others then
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
