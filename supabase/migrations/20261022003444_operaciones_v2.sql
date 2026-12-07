-- Fase 7: operaciones v2 (servidor v2 de SyncCompatibility.SERVER_V2).
--
-- El teléfono ya produce seis tipos de operación que el servidor v1 no acepta y
-- que hoy quedan en su cola (PENDING):
--   PAYMENT_VOIDED, SHIFT_OPENED, SHIFT_CLOSED, CASH_MOVEMENT_REGISTERED,
--   SPECIAL_TICKET_ISSUED, SPECIAL_TICKET_VOIDED.
-- Esta migración:
-- - amplía los CHECK de operation (tipo y entityType) e incident (tipos nuevos);
-- - crea turnos, movimientos de caja, anulaciones de cobro y emisiones de
--   tickets especiales, con las mismas reglas que el resto: nada se borra, lo
--   histórico no cambia, RLS por rol y solo se escriben mediante la ingesta;
-- - reemplaza app.ingest_one con los seis tipos nuevos. Los cinco tipos v1 se
--   procesan exactamente igual que antes (mismo código, mismas notas).
--
-- Formatos de payload: domain/sync/OperationPayloads.kt. Estas operaciones (salvo
-- PAYMENT_VOIDED) no llevan stayUuid. Las claves desconocidas se toleran y quedan
-- guardadas en operation.payload; las conocidas se validan con rigor.
-- Contrato: supabase/CONTRATO_SINCRONIZACION.md §10.

-- ───────────────────────── Tipos permitidos ─────────────────────────

alter table public.operation drop constraint operation_type_check;
alter table public.operation add constraint operation_type_check check (type in (
    'STAY_ENTRY_REGISTERED', 'STAY_CLOSED', 'PAYMENT_REGISTERED', 'STAY_VOIDED', 'STAY_PLATE_CORRECTED',
    'PAYMENT_VOIDED', 'SHIFT_OPENED', 'SHIFT_CLOSED', 'CASH_MOVEMENT_REGISTERED',
    'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET_VOIDED'));

alter table public.operation drop constraint operation_entity_type_check;
alter table public.operation add constraint operation_entity_type_check check (entity_type in (
    'STAY', 'PAYMENT', 'SHIFT', 'CASH_MOVEMENT', 'SPECIAL_TICKET'));

alter table public.incident drop constraint incident_type_check;
alter table public.incident add constraint incident_type_check check (type in (
    'DUPLICATE_PUBLIC_CODE', 'DUPLICATE_ACTIVE_PLATE', 'POSSIBLE_DOUBLE_CHARGE',
    'DOUBLE_CLOSE', 'CLOSE_AFTER_VOID', 'UNAUTHORIZED_VOID',
    'UNAUTHORIZED_PLATE_CORRECTION', 'PLATE_CORRECTION_MISMATCH', 'PAYMENT_ON_VOIDED_STAY',
    'MANUAL',
    -- Fase 7
    'UNAUTHORIZED_PAYMENT_VOID', 'UNAUTHORIZED_SPECIAL_TICKET_VOID', 'SHIFT_OVERLAP'));

-- ───────────────────────── Turnos y caja ─────────────────────────

-- Turno de caja de UN teléfono. Nace con SHIFT_OPENED y se cierra una sola vez
-- con SHIFT_CLOSED desde el mismo teléfono. Los *_submitted_by son la sesión
-- que envió la operación (auth.uid()); opened_by/closed_by, el autor declarado
-- solo si coincide con esa sesión (null = desconocido, como en stay).
create table public.shift (
    id                  uuid primary key,
    device_id           uuid not null references public.device (id),
    status              text not null default 'OPEN' check (status in ('OPEN', 'CLOSED')),
    opened_at           timestamptz not null,
    opening_float_clp   bigint not null check (opening_float_clp >= 0),
    opened_by           uuid references public.profile (id),
    open_submitted_by   uuid not null references public.profile (id),
    open_operation_id   uuid not null unique references public.operation (id),
    closed_at           timestamptz check (closed_at is null or closed_at >= opened_at),
    -- Arqueo tal como lo calculó el teléfono. diferencia = contado − esperado (negativa = falta dinero).
    expected_cash_clp   bigint,
    declared_cash_clp   bigint check (declared_cash_clp >= 0),
    difference_clp      bigint,
    close_note          text check (length(close_note) <= 500),
    closed_by           uuid references public.profile (id),
    close_submitted_by  uuid references public.profile (id),
    close_operation_id  uuid unique references public.operation (id),
    created_at          timestamptz not null default now(),
    updated_at          timestamptz not null default now(),
    constraint shift_closed_has_count check (
        (status = 'CLOSED') = (closed_at is not null and expected_cash_clp is not null and declared_cash_clp is not null
                               and difference_clp is not null and close_submitted_by is not null
                               and close_operation_id is not null)),
    constraint shift_difference check (difference_clp is null or difference_clp = declared_cash_clp - expected_cash_clp)
);
create index shift_device_status_idx on public.shift (device_id, status);
create index shift_opened_at_idx on public.shift (opened_at);
create index shift_open_submitted_by_idx on public.shift (open_submitted_by);

-- Ingreso, retiro o ajuste manual de efectivo dentro de un turno abierto.
create table public.cash_movement (
    id            uuid primary key,
    shift_id      uuid not null references public.shift (id) on delete restrict,
    type          text not null check (type in ('DEPOSIT', 'WITHDRAWAL', 'ADJUSTMENT')),
    -- Positivo; solo un ajuste puede ser negativo. Nunca 0.
    amount_clp    bigint not null check (amount_clp <> 0),
    reason        text not null check (length(btrim(reason)) between 1 and 500),
    moved_at      timestamptz not null,
    device_id     uuid not null references public.device (id),
    user_id       uuid references public.profile (id),
    submitted_by  uuid not null references public.profile (id),
    operation_id  uuid not null unique references public.operation (id),
    created_at    timestamptz not null default now(),
    constraint cash_movement_sign check (type = 'ADJUSTMENT' or amount_clp > 0)
);
create index cash_movement_shift_idx on public.cash_movement (shift_id);
create index cash_movement_submitted_by_idx on public.cash_movement (submitted_by, moved_at);

-- ───────────────────────── Anulación de cobros ─────────────────────────

-- Hecho de anulación de un cobro: una fila por cobro (payment_id único), inmutable.
-- id = operationId de la anulación (app.audit_row identifica las filas por id).
-- Además payment.status pasa a VOIDED (transición que ya permite guard_payment_update).
-- stay.paid_clp/balance_clp NO se recalculan en el servidor (una estancia cerrada
-- no cambia sus importes): lo vigente es la suma de cobros CONFIRMED.
create table public.payment_void (
    id                    uuid primary key,
    payment_id            uuid not null unique references public.payment (id) on delete restrict,
    stay_id               uuid not null references public.stay (id) on delete restrict,
    amount_clp            bigint not null check (amount_clp > 0),
    reason                text not null check (length(btrim(reason)) between 5 and 500),
    voided_at             timestamptz not null,
    authorization_status  text not null,
    device_id             uuid not null references public.device (id),
    user_id               uuid references public.profile (id),
    submitted_by          uuid not null references public.profile (id),
    shift_ref             text,
    operation_id          uuid not null unique references public.operation (id),
    created_at            timestamptz not null default now(),
    constraint payment_void_id_is_operation check (id = operation_id)
);
create index payment_void_stay_idx on public.payment_void (stay_id);
create index payment_void_submitted_by_idx on public.payment_void (submitted_by, voided_at);

-- ───────────────────────── Tickets especiales emitidos ─────────────────────────

-- Emisión de un ticket especial (talón con código propio). El servidor solo
-- conoce emisión y anulación: los usos se cuentan en el teléfono (sin operación
-- de sincronización todavía), por eso aquí no hay EXHAUSTED ni EXPIRED.
create table public.special_ticket_issue (
    id                    uuid primary key,
    code                  text not null check (code ~ '^[A-HJ-NP-Z2-9]{8}$'),
    name                  text not null check (length(btrim(name)) between 1 and 80),
    mode                  text not null check (mode in ('FLAT_PRICE', 'FREE', 'PERCENT_DISCOUNT')),
    -- FLAT_PRICE: pesos; FREE: 0; PERCENT_DISCOUNT: puntos básicos (10000 = 100 %).
    value                 bigint not null,
    max_duration_minutes  integer check (max_duration_minutes >= 1),
    max_uses              integer check (max_uses >= 1),
    valid_from            timestamptz not null,
    valid_to              timestamptz check (valid_to is null or valid_to >= valid_from),
    issued_at             timestamptz not null,
    status                text not null default 'ACTIVE' check (status in ('ACTIVE', 'VOIDED')),
    issue_device_id       uuid not null references public.device (id),
    issued_by             uuid references public.profile (id),
    issue_submitted_by    uuid not null references public.profile (id),
    issue_operation_id    uuid not null unique references public.operation (id),
    voided_at             timestamptz,
    void_reason           text check (length(btrim(void_reason)) between 5 and 500),
    void_device_id        uuid references public.device (id),
    voided_by             uuid references public.profile (id),
    void_submitted_by     uuid references public.profile (id),
    void_operation_id     uuid unique references public.operation (id),
    created_at            timestamptz not null default now(),
    updated_at            timestamptz not null default now(),
    -- Mismas reglas que SpecialTicketTerms.validationError() en el teléfono.
    constraint special_ticket_mode_value check (
        (mode = 'FLAT_PRICE' and value >= 0)
        or (mode = 'FREE' and value = 0)
        or (mode = 'PERCENT_DISCOUNT' and value between 1 and 10000 and max_duration_minutes is null)),
    constraint special_ticket_voided check (
        (status = 'VOIDED') = (voided_at is not null and void_reason is not null and void_device_id is not null
                               and void_submitted_by is not null and void_operation_id is not null))
);
-- Igual que stay.public_code: único por teléfono; entre teléfonos, conflicto con incidencia.
create unique index special_ticket_device_code_uq on public.special_ticket_issue (issue_device_id, code);
create index special_ticket_code_idx on public.special_ticket_issue (code);
create index special_ticket_issue_submitted_by_idx on public.special_ticket_issue (issue_submitted_by);

-- ───────────────────────── Permisos y RLS ─────────────────────────

-- Denegar por defecto (la migración 2/3 ya quita los privilegios por defecto, pero
-- se repite explícito): anon nada; authenticated solo lee y RLS filtra.
revoke all on public.shift, public.cash_movement, public.payment_void, public.special_ticket_issue
    from public, anon, authenticated;
grant select on public.shift, public.cash_movement, public.payment_void, public.special_ticket_issue
    to authenticated;

alter table public.shift                enable row level security;
alter table public.cash_movement        enable row level security;
alter table public.payment_void         enable row level security;
alter table public.special_ticket_issue enable row level security;

-- Caja y anulaciones son información financiera: igual que payment y operation
-- (decisión P14 pendiente), cada uno ve lo que él envió y el dueño ve todo.
create policy shift_select on public.shift for select to authenticated
    using (app.is_owner()
           or (app.is_member() and (open_submitted_by = auth.uid() or close_submitted_by = auth.uid())));

create policy cash_movement_select on public.cash_movement for select to authenticated
    using (app.is_owner() or (app.is_member() and submitted_by = auth.uid()));

create policy payment_void_select on public.payment_void for select to authenticated
    using (app.is_owner() or (app.is_member() and submitted_by = auth.uid()));

create policy special_ticket_issue_select on public.special_ticket_issue for select to authenticated
    using (app.is_owner()
           or (app.is_member() and (issue_submitted_by = auth.uid() or void_submitted_by = auth.uid())));

-- ───────────────────────── Nada se borra, lo histórico no cambia ─────────────────────────

do $$
declare t text;
begin
    foreach t in array array['shift', 'cash_movement', 'payment_void', 'special_ticket_issue']
    loop
        execute format('create trigger %I before delete on public.%I for each row execute function app.forbid_delete()',
                       t || '_no_delete', t);
        execute format('create trigger %I before truncate on public.%I for each statement execute function app.forbid_delete()',
                       t || '_no_truncate', t);
        execute format('create trigger %I after insert or update on public.%I for each row execute function app.audit_row()',
                       t || '_audit', t);
    end loop;
end $$;

-- Movimientos y anulaciones de cobro son hechos: no se modifican nunca.
create trigger cash_movement_immutable before update on public.cash_movement
    for each row execute function app.forbid_update();
create trigger payment_void_immutable before update on public.payment_void
    for each row execute function app.forbid_update();

-- shift: la apertura nunca cambia; solo OPEN → CLOSED, una vez; un turno cerrado es final.
create function app.guard_shift_update() returns trigger
    language plpgsql set search_path = '' as $$
begin
    if (new.id, new.device_id, new.opened_at, new.opening_float_clp, new.opened_by, new.open_submitted_by,
        new.open_operation_id, new.created_at)
       is distinct from
       (old.id, old.device_id, old.opened_at, old.opening_float_clp, old.opened_by, old.open_submitted_by,
        old.open_operation_id, old.created_at) then
        raise exception 'Los datos de apertura de un turno no se modifican' using errcode = 'insufficient_privilege';
    end if;
    if old.status = 'CLOSED' then
        raise exception 'Un turno cerrado no se modifica' using errcode = 'insufficient_privilege';
    end if;
    if new.status <> 'CLOSED' then
        raise exception 'Un turno abierto solo puede pasar a cerrado' using errcode = 'check_violation';
    end if;
    new.updated_at := now();
    return new;
end $$;
create trigger shift_guard before update on public.shift
    for each row execute function app.guard_shift_update();

-- special_ticket_issue: la emisión nunca cambia; solo ACTIVE → VOIDED, una vez.
create function app.guard_special_ticket_issue_update() returns trigger
    language plpgsql set search_path = '' as $$
begin
    if (new.id, new.code, new.name, new.mode, new.value, new.max_duration_minutes, new.max_uses, new.valid_from,
        new.valid_to, new.issued_at, new.issue_device_id, new.issued_by, new.issue_submitted_by,
        new.issue_operation_id, new.created_at)
       is distinct from
       (old.id, old.code, old.name, old.mode, old.value, old.max_duration_minutes, old.max_uses, old.valid_from,
        old.valid_to, old.issued_at, old.issue_device_id, old.issued_by, old.issue_submitted_by,
        old.issue_operation_id, old.created_at) then
        raise exception 'Los datos de emisión de un ticket especial no se modifican' using errcode = 'insufficient_privilege';
    end if;
    if old.status = 'VOIDED' then
        raise exception 'Un ticket especial anulado no se modifica' using errcode = 'insufficient_privilege';
    end if;
    if new.status <> 'VOIDED' then
        raise exception 'Un ticket especial activo solo puede pasar a anulado' using errcode = 'check_violation';
    end if;
    new.updated_at := now();
    return new;
end $$;
create trigger special_ticket_issue_guard before update on public.special_ticket_issue
    for each row execute function app.guard_special_ticket_issue_update();

-- ───────────────────────── Validación de payloads v2 ─────────────────────────

-- Lectores estrictos de un campo del payload. Los predicados devuelven false
-- (nunca null) si el campo falta, es null o tiene otro tipo, y ninguno lanza
-- excepción: lo mal formado queda REJECTED con una nota clara en lugar de un
-- error de conversión. Las conversiones van siempre dentro de un CASE, que
-- garantiza que no se evalúan sobre un valor sin validar.
create function app.j_uuid(p jsonb, k text) returns boolean
    language sql immutable set search_path = '' as $$
    select coalesce(jsonb_typeof(p -> k) = 'string'
       and (p ->> k) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$', false)
$$;
-- Entero JSON (sin decimales ni exponente) que cabe en bigint con holgura; null si no lo es.
create function app.j_bigint(p jsonb, k text) returns bigint
    language sql immutable set search_path = '' as $$
    select case when jsonb_typeof(p -> k) = 'number' and (p ->> k) ~ '^-?[0-9]{1,15}$'
                then (p ->> k)::bigint end
$$;
create function app.j_between(p jsonb, k text, lo bigint, hi bigint) returns boolean
    language sql immutable set search_path = '' as $$
    select coalesce(app.j_bigint(p, k) between lo and hi, false)
$$;
create function app.j_null(p jsonb, k text) returns boolean
    language sql immutable set search_path = '' as $$
    select coalesce(jsonb_typeof(p -> k), 'null') = 'null'
$$;
create function app.j_text(p jsonb, k text, min_len int, max_len int) returns boolean
    language sql immutable set search_path = '' as $$
    select coalesce(jsonb_typeof(p -> k) = 'string' and length(btrim(p ->> k)) between min_len and max_len, false)
$$;
-- Instante en milisegundos Unix: entero positivo.
create function app.j_millis(p jsonb, k text) returns boolean
    language sql immutable set search_path = '' as $$
    select app.j_between(p, k, 1, 999999999999999)
$$;

-- Primer problema de forma de una operación v2, como nota '<campo>_invalido', o null si está bien.
-- Solo mira el payload y el sobre; las reglas que dependen de la base van en ingest_one.
-- Reglas de rango iguales a las del teléfono (ShiftCalculator, PaymentVoidRules,
-- SpecialTicketTerms, SpecialTicketRules, Validity).
create function app.payload_v2_error(p_type text, p_op jsonb, p jsonb) returns text
    language plpgsql immutable set search_path = '' as $$
declare
    c_max constant bigint := 999999999999999;
    v_entity text := lower(p_op ->> 'entityUuid');
    v_mode text;
    v_value bigint;
    v_diff bigint;
begin
    case p_type
    when 'PAYMENT_VOIDED' then
        if p_op ->> 'entityType' is distinct from 'PAYMENT' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'paymentUuid') or lower(p ->> 'paymentUuid') is distinct from v_entity then
            return 'paymentUuid_invalido'; end if;
        if not app.j_uuid(p, 'stayUuid') then return 'stayUuid_invalido'; end if;
        if not app.j_between(p, 'amountClp', 1, c_max) then return 'amountClp_invalido'; end if;
        if not app.j_millis(p, 'voidedAt') then return 'voidedAt_invalido'; end if;
        if not app.j_text(p, 'reason', 5, 500) then return 'reason_invalido'; end if;

    when 'SHIFT_OPENED' then
        if p_op ->> 'entityType' is distinct from 'SHIFT' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'shiftUuid') or lower(p ->> 'shiftUuid') is distinct from v_entity then
            return 'shiftUuid_invalido'; end if;
        if not app.j_millis(p, 'openedAt') then return 'openedAt_invalido'; end if;
        if not app.j_between(p, 'openingFloatClp', 0, c_max) then return 'openingFloatClp_invalido'; end if;

    when 'SHIFT_CLOSED' then
        if p_op ->> 'entityType' is distinct from 'SHIFT' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'shiftUuid') or lower(p ->> 'shiftUuid') is distinct from v_entity then
            return 'shiftUuid_invalido'; end if;
        if not app.j_millis(p, 'closedAt') then return 'closedAt_invalido'; end if;
        if app.j_bigint(p, 'expectedCashClp') is null then return 'expectedCashClp_invalido'; end if;
        if not app.j_between(p, 'declaredCashClp', 0, c_max) then return 'declaredCashClp_invalido'; end if;
        -- diferencia = contado − esperado (ShiftCalculator.difference).
        v_diff := app.j_bigint(p, 'differenceClp');
        if v_diff is null
           or v_diff <> app.j_bigint(p, 'declaredCashClp') - app.j_bigint(p, 'expectedCashClp') then
            return 'differenceClp_invalido'; end if;
        -- Como ShiftCalculator.closeError: con diferencia de caja, la nota es obligatoria.
        if not (app.j_null(p, 'note') or app.j_text(p, 'note', 0, 500))
           or (v_diff <> 0 and not app.j_text(p, 'note', 1, 500)) then
            return 'note_invalido'; end if;

    when 'CASH_MOVEMENT_REGISTERED' then
        if p_op ->> 'entityType' is distinct from 'CASH_MOVEMENT' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'movementUuid') or lower(p ->> 'movementUuid') is distinct from v_entity then
            return 'movementUuid_invalido'; end if;
        if not app.j_uuid(p, 'shiftUuid') then return 'shiftUuid_invalido'; end if;
        if jsonb_typeof(p -> 'type') is distinct from 'string'
           or p ->> 'type' not in ('DEPOSIT', 'WITHDRAWAL', 'ADJUSTMENT') then return 'type_invalido'; end if;
        -- Nunca 0; solo un ajuste puede ser negativo (ShiftCalculator.movementError).
        v_value := app.j_bigint(p, 'amountClp');
        if v_value is null or v_value = 0 or (p ->> 'type' <> 'ADJUSTMENT' and v_value < 0) then
            return 'amountClp_invalido'; end if;
        if not app.j_text(p, 'reason', 1, 500) then return 'reason_invalido'; end if;
        if not app.j_millis(p, 'at') then return 'at_invalido'; end if;

    when 'SPECIAL_TICKET_ISSUED' then
        if p_op ->> 'entityType' is distinct from 'SPECIAL_TICKET' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'issueUuid') or lower(p ->> 'issueUuid') is distinct from v_entity then
            return 'issueUuid_invalido'; end if;
        if jsonb_typeof(p -> 'code') is distinct from 'string' or (p ->> 'code') !~ '^[A-HJ-NP-Z2-9]{8}$' then
            return 'code_invalido'; end if;
        if not app.j_text(p, 'name', 1, 80) then return 'name_invalido'; end if;
        v_mode := case when jsonb_typeof(p -> 'mode') = 'string' then p ->> 'mode' end;
        if v_mode is null or v_mode not in ('FLAT_PRICE', 'FREE', 'PERCENT_DISCOUNT') then return 'mode_invalido'; end if;
        v_value := app.j_bigint(p, 'value');
        if v_value is null
           or (v_mode = 'FLAT_PRICE' and v_value < 0)
           or (v_mode = 'FREE' and v_value <> 0)
           or (v_mode = 'PERCENT_DISCOUNT' and v_value not between 1 and 10000) then
            return 'value_invalido'; end if;
        if not (app.j_null(p, 'maxDurationMinutes')
                or (v_mode <> 'PERCENT_DISCOUNT' and app.j_between(p, 'maxDurationMinutes', 1, 2147483647))) then
            return 'maxDurationMinutes_invalido'; end if;
        if not (app.j_null(p, 'maxUses') or app.j_between(p, 'maxUses', 1, 2147483647)) then
            return 'maxUses_invalido'; end if;
        if not app.j_millis(p, 'validFrom') then return 'validFrom_invalido'; end if;
        if not (app.j_null(p, 'validTo') or app.j_between(p, 'validTo', app.j_bigint(p, 'validFrom'), c_max)) then
            return 'validTo_invalido'; end if;
        if not app.j_millis(p, 'issuedAt') then return 'issuedAt_invalido'; end if;

    when 'SPECIAL_TICKET_VOIDED' then
        if p_op ->> 'entityType' is distinct from 'SPECIAL_TICKET' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'issueUuid') or lower(p ->> 'issueUuid') is distinct from v_entity then
            return 'issueUuid_invalido'; end if;
        if not app.j_millis(p, 'voidedAt') then return 'voidedAt_invalido'; end if;
        if not app.j_text(p, 'reason', 5, 500) then return 'reason_invalido'; end if;

    else
        return null;
    end case;
    return null;
end $$;

revoke all on function app.j_uuid(jsonb, text), app.j_bigint(jsonb, text), app.j_between(jsonb, text, bigint, bigint),
    app.j_null(jsonb, text), app.j_text(jsonb, text, int, int), app.j_millis(jsonb, text),
    app.payload_v2_error(text, jsonb, jsonb), app.guard_shift_update(), app.guard_special_ticket_issue_update()
    from public;

-- ───────────────────────── Ingesta v2 ─────────────────────────

-- Misma firma, mismo contrato. Los bloques marcados «v1» son copia literal de la
-- migración 3/3; los tipos nuevos se añaden como ramas del mismo CASE.
create or replace function app.ingest_one(p_uid uuid, p_device uuid, p_op jsonb) returns jsonb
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
                           where o.entity_id = v_payment_id and o.type = 'PAYMENT_REGISTERED' and o.result = 'REJECTED') then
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
                                 case when v_type in ('PAYMENT_REGISTERED', 'PAYMENT_VOIDED') then v_payment_id end,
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
