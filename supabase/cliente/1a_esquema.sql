-- Generado por tools/cliente/aplicar.py desde cliente/cliente.json. No editar a mano.
-- PARTE 1 DE 3 del esquema para un proyecto de Supabase NUEVO y VACÍO.
-- Pegar el archivo COMPLETO en Supabase → SQL Editor → New query → Run.
-- Es una sola transacción: si algo falla no queda nada a medias y se puede volver a pegar.
-- Incluye: 20261020155301_esquema_base, 20261020155350_seguridad_rls, 20261020155454_funciones_api, 20261022003444_operaciones_v2, 20261022014222_tickets_uso, 20261027205043_cierre_caja_solo_supervision, 20261027205054_roles_sin_nulos

begin;

do $plantilla$ begin
  if to_regclass('public.profile') is not null then
    raise exception 'Esta base ya tiene el esquema (public.profile existe). Este archivo es solo para un proyecto NUEVO.';
  end if;
end $plantilla$;

-- ═════════════ 20261020155301_esquema_base.sql ═════════════
-- Fase 4 · 1/3: esquema base del backend de desarrollo.
--
-- Convenciones (compatibles con Room, ver app/.../data/db/Entities.kt):
-- - Identidad global: uuid generado en el teléfono (stay.uuid, payment.uuid,
--   sync_operation.operationId). Aquí es la clave primaria `id`.
-- - Importes en pesos chilenos enteros (bigint, sufijo _clp). Nunca decimales.
-- - Instantes en timestamptz. El teléfono envía milisegundos Unix UTC.
-- - Los estados se guardan con los mismos nombres que los enum de Kotlin
--   (texto con CHECK) para que el contrato sea literal.
-- - Nada se borra: las tablas financieras y de auditoría bloquean DELETE
--   (migración 2/3). Las correcciones se registran como operaciones nuevas.
-- - Fuera de esta fase (reglas pendientes, ver supabase/README.md): turnos,
--   caja, arqueos, convenios y tickets especiales. Las columnas *_shift_ref
--   guardan la referencia que mande el teléfono sin clave foránea; la FK se
--   añadirá cuando exista la tabla de turnos.

-- ───────────────────────── Personas y dispositivos ─────────────────────────

-- Perfil de cada cuenta de Supabase Auth. El rol vive aquí, en el servidor:
-- nunca se toma del teléfono ni de un claim editable por el usuario.
create table public.profile (
    id           uuid primary key references auth.users (id) on delete restrict,
    display_name text not null check (length(btrim(display_name)) between 1 and 80),
    role         text not null check (role in ('EMPLOYEE', 'SUPERVISOR', 'OWNER')),
    active       boolean not null default true,
    created_at   timestamptz not null default now(),
    updated_at   timestamptz not null default now()
);
comment on table public.profile is 'Cuenta y rol. Solo el dueño la crea o modifica.';

-- Teléfono registrado. device.id es el device_id que genera la app (app_setting.device_id).
create table public.device (
    id            uuid primary key,
    name          text not null check (length(btrim(name)) between 1 and 80),
    registered_by uuid not null references public.profile (id),
    registered_at timestamptz not null default now(),
    active        boolean not null default true
);

-- ───────────────────────── Configuración del negocio ─────────────────────────

-- Tarifa: identidad estable. Sus parámetros viven en versiones inmutables.
create table public.tariff (
    id         uuid primary key default gen_random_uuid(),
    name       text not null check (length(btrim(name)) between 1 and 80),
    active     boolean not null default true,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

-- Cada cambio de tarifa es una versión nueva; las estancias guardan la que usaron.
create table public.tariff_version (
    id                 uuid primary key default gen_random_uuid(),
    tariff_id          uuid not null references public.tariff (id) on delete restrict,
    version            integer not null check (version >= 1),
    mode               text not null check (mode in ('PER_MINUTE', 'PER_BLOCK', 'FLAT')),
    unit_price_clp     bigint not null check (unit_price_clp >= 0),
    unit_minutes       integer not null check (unit_minutes >= 1),
    fraction_minutes   integer not null check (fraction_minutes >= 1),
    grace_minutes      integer not null check (grace_minutes >= 0),
    grace_mode         text not null check (grace_mode in ('FREE_WITHIN_THEN_FULL', 'ALWAYS_DEDUCTED')),
    max_amount_clp     bigint check (max_amount_clp >= 0),
    max_window_minutes integer check (max_window_minutes >= 1),
    rounding_step      bigint not null check (rounding_step >= 1),
    rounding           text not null check (rounding in ('UP', 'HALF_UP', 'DOWN')),
    valid_from         timestamptz not null,
    valid_to           timestamptz check (valid_to is null or valid_to > valid_from),
    created_by         uuid not null references public.profile (id),
    created_at         timestamptz not null default now(),
    unique (tariff_id, version)
);

create table public.payment_method (
    id         uuid primary key default gen_random_uuid(),
    name       text not null unique check (length(btrim(name)) between 1 and 40),
    kind       text not null default 'UNSPECIFIED' check (kind in ('CASH', 'ELECTRONIC', 'UNSPECIFIED')),
    active     boolean not null default true,
    sort_order integer not null default 0,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

-- ───────────────────────── Operaciones recibidas (outbox del servidor) ─────────────────────────

-- Una fila por operación aceptada, en conflicto o rechazada. operation.id es el
-- operationId del teléfono: la clave primaria hace idempotente cualquier reenvío.
create table public.operation (
    id                     uuid primary key,
    device_id              uuid not null references public.device (id),
    client_seq             bigint check (client_seq >= 1),
    type                   text not null check (type in (
                               'STAY_ENTRY_REGISTERED', 'STAY_CLOSED', 'PAYMENT_REGISTERED',
                               'STAY_VOIDED', 'STAY_PLATE_CORRECTED')),
    entity_type            text not null check (entity_type in ('STAY', 'PAYMENT')),
    entity_id              uuid not null,
    stay_id                uuid,
    causation_operation_id uuid,
    -- Quién la envió: siempre auth.uid() del servidor, nunca un dato del teléfono.
    submitted_by           uuid not null references public.profile (id),
    -- Autor de la acción. Solo se llena si el teléfono declaró al mismo usuario
    -- autenticado que la envía; null = desconocido (operaciones anteriores a las cuentas).
    actor_user_id          uuid references public.profile (id),
    client_actor_ref       text,
    client_shift_ref       text,
    authorization_status   text not null check (authorization_status in (
                               'NOT_REQUIRED', 'REQUIRED_NOT_REQUESTED', 'REQUESTED_LOCAL',
                               'PENDING_AUTHORIZATION', 'AUTHORIZED', 'REJECTED', 'EXPIRED', 'CANCELLED')),
    schema_version         integer not null check (schema_version >= 1),
    payload                jsonb not null,
    payload_hash           text not null,
    occurred_at            timestamptz not null,
    received_at            timestamptz not null default now(),
    result                 text not null check (result in ('ACCEPTED', 'CONFLICT', 'REJECTED')),
    result_note            text
);
create unique index operation_device_seq_uq on public.operation (device_id, client_seq) where client_seq is not null;
create index operation_stay_idx on public.operation (stay_id);
create index operation_submitted_by_idx on public.operation (submitted_by, received_at);
create index operation_result_idx on public.operation (result) where result <> 'ACCEPTED';

-- ───────────────────────── Estancias y cobros ─────────────────────────

create table public.stay (
    id                 uuid primary key,
    public_code        text not null check (public_code ~ '^[A-HJ-NP-Z2-9]{8}$'),
    plate              text not null check (length(plate) between 1 and 12),
    plate_raw          text not null,
    entry_at           timestamptz not null,
    exit_at            timestamptz check (exit_at is null or exit_at >= entry_at),
    type               text not null default 'NORMAL' check (type in ('NORMAL', 'AGREEMENT', 'SPECIAL_TICKET')),
    status             text not null default 'ACTIVE' check (status in ('ACTIVE', 'CLOSED', 'VOIDED')),
    -- Tarifa con la que entró. La instantánea es la fuente de verdad del cobro;
    -- tariff_version_id se llenará cuando las tarifas vengan del servidor.
    tariff_version_id  uuid references public.tariff_version (id),
    tariff_version     integer not null check (tariff_version >= 1),
    tariff_snapshot    text not null,
    duplicate_reason   text,
    total_clp          bigint check (total_clp >= 0),
    paid_clp           bigint not null default 0 check (paid_clp >= 0),
    balance_clp        bigint,
    charge_breakdown   text,
    void_reason        text,
    voided_at          timestamptz,
    entry_device_id    uuid not null references public.device (id),
    entry_user_id      uuid references public.profile (id),
    entry_shift_ref    text,
    exit_device_id     uuid references public.device (id),
    exit_user_id       uuid references public.profile (id),
    exit_shift_ref     text,
    entry_operation_id uuid not null references public.operation (id),
    close_operation_id uuid references public.operation (id),
    created_at         timestamptz not null default now(),
    updated_at         timestamptz not null default now(),
    -- Un cierre trae siempre salida e importes; una activa no los tiene.
    constraint stay_closed_has_totals check (
        (status = 'CLOSED') = (exit_at is not null and total_clp is not null and close_operation_id is not null)
        or (status = 'VOIDED')),
    constraint stay_voided_has_reason check ((status = 'VOIDED') = (voided_at is not null))
);
-- El código lo genera cada teléfono (32^7 combinaciones): único por dispositivo.
-- Una coincidencia entre teléfonos distintos se acepta y genera una incidencia.
create unique index stay_device_code_uq on public.stay (entry_device_id, public_code);
create index stay_public_code_idx on public.stay (public_code);
create index stay_plate_status_idx on public.stay (plate, status);
create index stay_status_idx on public.stay (status);
create index stay_entry_at_idx on public.stay (entry_at);
create index stay_entry_user_idx on public.stay (entry_user_id);
create index stay_exit_user_idx on public.stay (exit_user_id);

create table public.payment (
    id                uuid primary key,
    stay_id           uuid not null references public.stay (id) on delete restrict,
    amount_clp        bigint not null check (amount_clp > 0),
    payment_method_id uuid references public.payment_method (id),
    method_name       text not null,
    method_kind       text not null check (method_kind in ('CASH', 'ELECTRONIC', 'UNSPECIFIED')),
    -- Qué se sabe del dinero. El teléfono nunca puede enviar VERIFIED ni DISCREPANT.
    verification      text not null check (verification in (
                          'CASH_RECEIVED', 'DECLARED_UNVERIFIED', 'VERIFIED', 'DISCREPANT', 'UNCLASSIFIED')),
    -- Vigencia del registro, no verificación del dinero (igual que PaymentStatus en Kotlin).
    status            text not null default 'CONFIRMED' check (status in ('CONFIRMED', 'VOIDED')),
    reference         text,
    paid_at           timestamptz not null,
    idempotency_key   text not null unique,
    device_id         uuid not null references public.device (id),
    user_id           uuid references public.profile (id),
    shift_ref         text,
    operation_id      uuid not null unique references public.operation (id),
    created_at        timestamptz not null default now()
);
create index payment_stay_idx on public.payment (stay_id);
create index payment_user_idx on public.payment (user_id, paid_at);
create index payment_paid_at_idx on public.payment (paid_at);
create index payment_verification_idx on public.payment (verification)
    where verification in ('DECLARED_UNVERIFIED', 'DISCREPANT', 'UNCLASSIFIED');

alter table public.operation
    add constraint operation_stay_fk foreign key (stay_id) references public.stay (id) deferrable initially deferred;

-- ───────────────────────── Autorizaciones e incidencias ─────────────────────────

-- Qué tipos de solicitud puede decidir la supervisora. Vacía al inicio: hasta que
-- el dueño defina la lista (decisión P7) solo el dueño decide. Denegar por defecto.
create table public.authorization_rule (
    request_type      text primary key check (request_type in (
                          'STAY_VOID', 'STAY_PLATE_CORRECTION', 'PAYMENT_VOID', 'EXIT_WITH_BALANCE')),
    supervisor_may_decide boolean not null default false,
    updated_by        uuid not null references public.profile (id),
    updated_at        timestamptz not null default now()
);

create table public.authorization_request (
    id             uuid primary key,
    request_type   text not null check (request_type in (
                       'STAY_VOID', 'STAY_PLATE_CORRECTION', 'PAYMENT_VOID', 'EXIT_WITH_BALANCE')),
    stay_id        uuid references public.stay (id),
    payment_id     uuid references public.payment (id),
    reason         text not null check (length(btrim(reason)) between 3 and 500),
    payload        jsonb not null default '{}'::jsonb,
    requested_by   uuid not null references public.profile (id),
    requested_at   timestamptz not null default now(),
    device_id      uuid references public.device (id),
    status         text not null default 'PENDING_AUTHORIZATION' check (status in (
                       'PENDING_AUTHORIZATION', 'AUTHORIZED', 'REJECTED', 'EXPIRED', 'CANCELLED')),
    -- Identidad autenticada que decidió (auth.uid() en decide_authorization).
    decided_by     uuid references public.profile (id),
    decided_at     timestamptz,
    decision_note  text,
    constraint auth_request_target check (stay_id is not null or payment_id is not null),
    constraint auth_request_decision check (
        (status in ('AUTHORIZED', 'REJECTED')) = (decided_by is not null and decided_at is not null)),
    constraint auth_request_not_self check (decided_by is null or decided_by <> requested_by)
);
create index auth_request_status_idx on public.authorization_request (status, requested_at);
create index auth_request_requested_by_idx on public.authorization_request (requested_by);

create table public.incident (
    id           uuid primary key default gen_random_uuid(),
    type         text not null check (type in (
                     'DUPLICATE_PUBLIC_CODE', 'DUPLICATE_ACTIVE_PLATE', 'POSSIBLE_DOUBLE_CHARGE',
                     'DOUBLE_CLOSE', 'CLOSE_AFTER_VOID', 'UNAUTHORIZED_VOID',
                     'UNAUTHORIZED_PLATE_CORRECTION', 'PLATE_CORRECTION_MISMATCH', 'PAYMENT_ON_VOIDED_STAY',
                     'MANUAL')),
    stay_id      uuid references public.stay (id),
    payment_id   uuid references public.payment (id),
    operation_id uuid references public.operation (id),
    description  text not null,
    status       text not null default 'OPEN' check (status in ('OPEN', 'RESOLVED')),
    -- null = generada por el servidor al recibir una operación.
    reported_by  uuid references public.profile (id),
    created_at   timestamptz not null default now(),
    resolved_by  uuid references public.profile (id),
    resolved_at  timestamptz,
    resolution   text,
    constraint incident_resolution check ((status = 'RESOLVED') = (resolved_by is not null and resolved_at is not null))
);
create index incident_status_idx on public.incident (status, created_at);
create index incident_stay_idx on public.incident (stay_id);

-- ───────────────────────── Auditoría ─────────────────────────

-- Cada inserción o cambio en las tablas de negocio, con quién lo hizo según el
-- servidor. Solo inserción: no se modifica ni se borra (migración 2/3).
create table public.audit_log (
    id         bigint generated always as identity primary key,
    at         timestamptz not null default now(),
    actor_id   uuid,
    db_role    text not null default current_user,
    table_name text not null,
    row_id     text not null,
    action     text not null check (action in ('INSERT', 'UPDATE')),
    old_row    jsonb,
    new_row    jsonb
);
create index audit_log_row_idx on public.audit_log (table_name, row_id);
create index audit_log_at_idx on public.audit_log (at);

-- ═════════════ 20261020155350_seguridad_rls.sql ═════════════
-- Fase 4 · 2/3: permisos por rol, RLS, inmutabilidad y auditoría.
--
-- Principios:
-- - Denegar por defecto: anon no tiene ningún privilegio; authenticated solo
--   los que se conceden aquí, y RLS filtra cada fila.
-- - El rol se lee de public.profile con auth.uid() (identidad verificada por
--   Supabase Auth). Nada de lo que mande el teléfono decide permisos.
-- - Estancias, cobros y operaciones no se escriben directamente por la API:
--   solo a través de las funciones de la migración 3/3, que fijan el autor.
-- - Nada se borra y lo histórico no se modifica: lo impiden triggers que
--   aplican incluso a service_role y al panel de Supabase.

-- ───────────────────────── Funciones auxiliares (esquema no expuesto) ─────────────────────────

create schema app;
revoke all on schema app from public;
grant usage on schema app to authenticated, service_role;

-- Rol de la cuenta autenticada, solo si su perfil está activo. null = sin acceso.
create function app.current_member_role() returns text
    language sql stable security definer set search_path = '' as $$
    select p.role from public.profile p where p.id = auth.uid() and p.active
$$;
create function app.is_member() returns boolean
    language sql stable set search_path = '' as $$ select app.current_member_role() is not null $$;
create function app.is_staff() returns boolean
    language sql stable set search_path = '' as $$ select app.current_member_role() in ('SUPERVISOR', 'OWNER') $$;
create function app.is_owner() returns boolean
    language sql stable set search_path = '' as $$ select app.current_member_role() = 'OWNER' $$;

revoke all on all functions in schema app from public;
grant execute on function app.current_member_role(), app.is_member(), app.is_staff(), app.is_owner()
    to authenticated, service_role;

-- ───────────────────────── Privilegios de tabla ─────────────────────────

-- Supabase concede por defecto todo a anon y authenticated en public: se revoca.
revoke all on all tables in schema public from anon, authenticated;
revoke all on all sequences in schema public from anon, authenticated;
alter default privileges in schema public revoke all on tables from anon, authenticated;
alter default privileges in schema public revoke all on sequences from anon, authenticated;
alter default privileges in schema public revoke execute on functions from public, anon, authenticated;

grant select on public.profile, public.device, public.tariff, public.tariff_version,
    public.payment_method, public.operation, public.stay, public.payment,
    public.authorization_rule, public.authorization_request, public.incident, public.audit_log
    to authenticated;

-- Escrituras directas: solo configuración, y RLS las limita al dueño.
grant insert (id, display_name, role, active) on public.profile to authenticated;
grant update (display_name, role, active) on public.profile to authenticated;
grant update (name, active) on public.device to authenticated;
grant insert (id, name, active) on public.tariff to authenticated;
grant update (name, active) on public.tariff to authenticated;
grant insert (id, tariff_id, version, mode, unit_price_clp, unit_minutes, fraction_minutes, grace_minutes,
              grace_mode, max_amount_clp, max_window_minutes, rounding_step, rounding, valid_from, valid_to,
              created_by) on public.tariff_version to authenticated;
grant insert (id, name, kind, active, sort_order) on public.payment_method to authenticated;
grant update (name, kind, active, sort_order) on public.payment_method to authenticated;
grant insert (request_type, supervisor_may_decide, updated_by) on public.authorization_rule to authenticated;
grant update (supervisor_may_decide, updated_by) on public.authorization_rule to authenticated;

-- ───────────────────────── Row Level Security ─────────────────────────

alter table public.profile               enable row level security;
alter table public.device                enable row level security;
alter table public.tariff                enable row level security;
alter table public.tariff_version        enable row level security;
alter table public.payment_method        enable row level security;
alter table public.operation             enable row level security;
alter table public.stay                  enable row level security;
alter table public.payment               enable row level security;
alter table public.authorization_rule    enable row level security;
alter table public.authorization_request enable row level security;
alter table public.incident              enable row level security;
alter table public.audit_log             enable row level security;

-- profile: cada uno ve el suyo; supervisora y dueño ven todos; solo el dueño escribe.
create policy profile_select on public.profile for select to authenticated
    using (id = auth.uid() or app.is_staff());
create policy profile_insert on public.profile for insert to authenticated
    with check (app.is_owner());
create policy profile_update on public.profile for update to authenticated
    using (app.is_owner()) with check (app.is_owner());

-- device: lo ven los miembros activos; el registro va por register_device(); el dueño lo desactiva.
create policy device_select on public.device for select to authenticated using (app.is_member());
create policy device_update on public.device for update to authenticated
    using (app.is_owner()) with check (app.is_owner());

-- Configuración: la leen los miembros activos (la app la necesita para cobrar); la escribe el dueño.
create policy tariff_select on public.tariff for select to authenticated using (app.is_member());
create policy tariff_insert on public.tariff for insert to authenticated with check (app.is_owner());
create policy tariff_update on public.tariff for update to authenticated
    using (app.is_owner()) with check (app.is_owner());

create policy tariff_version_select on public.tariff_version for select to authenticated using (app.is_member());
create policy tariff_version_insert on public.tariff_version for insert to authenticated
    with check (app.is_owner() and created_by = auth.uid());

create policy payment_method_select on public.payment_method for select to authenticated using (app.is_member());
create policy payment_method_insert on public.payment_method for insert to authenticated with check (app.is_owner());
create policy payment_method_update on public.payment_method for update to authenticated
    using (app.is_owner()) with check (app.is_owner());

-- operation: cada uno ve lo que envió; el dueño ve todo.
-- La supervisora ve solo lo suyo hasta que se defina su acceso financiero (decisión P14).
create policy operation_select on public.operation for select to authenticated
    using (app.is_owner() or (app.is_member() and submitted_by = auth.uid()));

-- stay: cualquier miembro ve las activas (para dar salida a un auto que entró por
-- otro teléfono) y las que él registró o cerró. Supervisora: además las que
-- tienen una solicitud de autorización. Dueño: todas.
create policy stay_select on public.stay for select to authenticated
    using (
        app.is_owner()
        or (app.is_member() and (status = 'ACTIVE' or entry_user_id = auth.uid() or exit_user_id = auth.uid()))
        or (app.is_staff() and exists (
                select 1 from public.authorization_request r where r.stay_id = stay.id))
    );

-- payment: cada uno ve los cobros que hizo; supervisora, los ligados a una
-- solicitud de autorización; dueño, todos.
create policy payment_select on public.payment for select to authenticated
    using (
        app.is_owner()
        or (app.is_member() and user_id = auth.uid())
        or (app.is_staff() and exists (
                select 1 from public.authorization_request r
                where r.payment_id = payment.id or r.stay_id = payment.stay_id))
    );

create policy authorization_rule_select on public.authorization_rule for select to authenticated
    using (app.is_staff());
create policy authorization_rule_insert on public.authorization_rule for insert to authenticated
    with check (app.is_owner() and updated_by = auth.uid());
create policy authorization_rule_update on public.authorization_rule for update to authenticated
    using (app.is_owner()) with check (app.is_owner() and updated_by = auth.uid());

create policy authorization_request_select on public.authorization_request for select to authenticated
    using (app.is_staff() or (app.is_member() and requested_by = auth.uid()));

create policy incident_select on public.incident for select to authenticated
    using (app.is_staff() or (app.is_member() and reported_by = auth.uid()));

create policy audit_log_select on public.audit_log for select to authenticated using (app.is_owner());

-- ───────────────────────── Nada se borra ─────────────────────────

create function app.forbid_delete() returns trigger
    language plpgsql set search_path = '' as $$
begin
    raise exception 'No se permite borrar registros de %: se corrigen con una operación nueva', tg_table_name
        using errcode = 'insufficient_privilege';
end $$;

create function app.forbid_update() returns trigger
    language plpgsql set search_path = '' as $$
begin
    raise exception 'Los registros de % son inmutables', tg_table_name
        using errcode = 'insufficient_privilege';
end $$;

do $$
declare t text;
begin
    foreach t in array array['profile', 'device', 'tariff', 'tariff_version', 'payment_method', 'operation',
                             'stay', 'payment', 'authorization_rule', 'authorization_request', 'incident', 'audit_log']
    loop
        execute format('create trigger %I before delete on public.%I for each row execute function app.forbid_delete()',
                       t || '_no_delete', t);
        execute format('create trigger %I before truncate on public.%I for each statement execute function app.forbid_delete()',
                       t || '_no_truncate', t);
    end loop;
end $$;

create trigger operation_immutable before update on public.operation
    for each row execute function app.forbid_update();
create trigger audit_log_immutable before update on public.audit_log
    for each row execute function app.forbid_update();
create trigger tariff_version_immutable before update on public.tariff_version
    for each row execute function app.forbid_update();

-- ───────────────────────── Históricos que no cambian ─────────────────────────

-- stay: lo del ingreso nunca cambia (salvo la patente, que se corrige con
-- operación y queda auditada). Un cierre no se modifica. Una anulada es final.
create function app.guard_stay_update() returns trigger
    language plpgsql set search_path = '' as $$
begin
    if (new.id, new.public_code, new.entry_at, new.type, new.tariff_version_id, new.tariff_version,
        new.tariff_snapshot, new.duplicate_reason, new.entry_device_id, new.entry_user_id,
        new.entry_shift_ref, new.entry_operation_id, new.created_at)
       is distinct from
       (old.id, old.public_code, old.entry_at, old.type, old.tariff_version_id, old.tariff_version,
        old.tariff_snapshot, old.duplicate_reason, old.entry_device_id, old.entry_user_id,
        old.entry_shift_ref, old.entry_operation_id, old.created_at) then
        raise exception 'Los datos de ingreso de una estancia no se modifican' using errcode = 'insufficient_privilege';
    end if;
    if old.status = 'VOIDED' then
        raise exception 'Una estancia anulada no se modifica' using errcode = 'insufficient_privilege';
    end if;
    if old.status = 'CLOSED' and (
        new.exit_at, new.total_clp, new.paid_clp, new.balance_clp, new.charge_breakdown,
        new.exit_device_id, new.exit_user_id, new.exit_shift_ref, new.close_operation_id)
       is distinct from (
        old.exit_at, old.total_clp, old.paid_clp, old.balance_clp, old.charge_breakdown,
        old.exit_device_id, old.exit_user_id, old.exit_shift_ref, old.close_operation_id) then
        raise exception 'Los importes y la salida de una estancia cerrada no se modifican' using errcode = 'insufficient_privilege';
    end if;
    if not ((old.status = new.status)
            or (old.status = 'ACTIVE' and new.status in ('CLOSED', 'VOIDED'))
            or (old.status = 'CLOSED' and new.status = 'VOIDED')) then
        raise exception 'Cambio de estado no permitido: % → %', old.status, new.status using errcode = 'check_violation';
    end if;
    new.updated_at := now();
    return new;
end $$;
create trigger stay_guard before update on public.stay
    for each row execute function app.guard_stay_update();

-- payment: el monto, la estancia, la fecha y el autor no cambian nunca.
-- Solo pueden avanzar la vigencia (anulación) y la verificación del dinero.
create function app.guard_payment_update() returns trigger
    language plpgsql set search_path = '' as $$
begin
    if (new.id, new.stay_id, new.amount_clp, new.method_name, new.method_kind, new.reference, new.paid_at,
        new.idempotency_key, new.device_id, new.user_id, new.shift_ref, new.operation_id, new.created_at)
       is distinct from
       (old.id, old.stay_id, old.amount_clp, old.method_name, old.method_kind, old.reference, old.paid_at,
        old.idempotency_key, old.device_id, old.user_id, old.shift_ref, old.operation_id, old.created_at) then
        raise exception 'Los datos de un cobro no se modifican' using errcode = 'insufficient_privilege';
    end if;
    if old.payment_method_id is not null and new.payment_method_id is distinct from old.payment_method_id then
        raise exception 'El método de un cobro no se modifica' using errcode = 'insufficient_privilege';
    end if;
    if old.status = 'VOIDED' and new.status <> 'VOIDED' then
        raise exception 'Un cobro anulado no se reactiva' using errcode = 'check_violation';
    end if;
    if new.verification is distinct from old.verification and not (
        (old.verification = 'DECLARED_UNVERIFIED' and new.verification in ('VERIFIED', 'DISCREPANT'))
        or (old.verification = 'DISCREPANT' and new.verification = 'VERIFIED')
        or (old.verification = 'UNCLASSIFIED' and new.verification in ('CASH_RECEIVED', 'DECLARED_UNVERIFIED'))) then
        raise exception 'Cambio de verificación no permitido: % → %', old.verification, new.verification
            using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger payment_guard before update on public.payment
    for each row execute function app.guard_payment_update();

-- Una solicitud solo se decide una vez y su contenido no cambia.
create function app.guard_authorization_request_update() returns trigger
    language plpgsql set search_path = '' as $$
begin
    if (new.id, new.request_type, new.stay_id, new.payment_id, new.reason, new.payload, new.requested_by,
        new.requested_at, new.device_id)
       is distinct from
       (old.id, old.request_type, old.stay_id, old.payment_id, old.reason, old.payload, old.requested_by,
        old.requested_at, old.device_id) then
        raise exception 'El contenido de una solicitud no se modifica' using errcode = 'insufficient_privilege';
    end if;
    if old.status <> 'PENDING_AUTHORIZATION' then
        raise exception 'La solicitud ya fue decidida o cerrada (%)', old.status using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger authorization_request_guard before update on public.authorization_request
    for each row execute function app.guard_authorization_request_update();

create function app.guard_incident_update() returns trigger
    language plpgsql set search_path = '' as $$
begin
    if (new.id, new.type, new.stay_id, new.payment_id, new.operation_id, new.description, new.reported_by, new.created_at)
       is distinct from
       (old.id, old.type, old.stay_id, old.payment_id, old.operation_id, old.description, old.reported_by, old.created_at) then
        raise exception 'El contenido de una incidencia no se modifica' using errcode = 'insufficient_privilege';
    end if;
    if old.status = 'RESOLVED' then
        raise exception 'La incidencia ya está resuelta' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger incident_guard before update on public.incident
    for each row execute function app.guard_incident_update();

-- Siempre queda al menos un dueño activo (si no, nadie podría administrar).
create function app.guard_last_owner() returns trigger
    language plpgsql set search_path = '' as $$
begin
    if old.role = 'OWNER' and old.active and not (new.role = 'OWNER' and new.active)
       and not exists (select 1 from public.profile p
                       where p.id <> old.id and p.role = 'OWNER' and p.active) then
        raise exception 'Debe quedar al menos un dueño activo' using errcode = 'check_violation';
    end if;
    if new.id is distinct from old.id then
        raise exception 'El id de un perfil no cambia' using errcode = 'insufficient_privilege';
    end if;
    new.updated_at := now();
    return new;
end $$;
create trigger profile_guard before update on public.profile
    for each row execute function app.guard_last_owner();

create function app.touch_updated_at() returns trigger
    language plpgsql set search_path = '' as $$
begin
    new.updated_at := now();
    return new;
end $$;
create trigger tariff_touch before update on public.tariff
    for each row execute function app.touch_updated_at();
create trigger payment_method_touch before update on public.payment_method
    for each row execute function app.touch_updated_at();

-- ───────────────────────── Auditoría automática ─────────────────────────

create function app.audit_row() returns trigger
    language plpgsql security definer set search_path = '' as $$
declare
    row_key text;
begin
    row_key := coalesce(to_jsonb(new) ->> 'id', to_jsonb(new) ->> 'request_type');
    insert into public.audit_log (actor_id, table_name, row_id, action, old_row, new_row)
    values (auth.uid(), tg_table_name, row_key, tg_op,
            case when tg_op = 'UPDATE' then to_jsonb(old) end, to_jsonb(new));
    return null;
end $$;
revoke all on function app.audit_row() from public;

do $$
declare t text;
begin
    foreach t in array array['profile', 'device', 'tariff', 'tariff_version', 'payment_method', 'stay',
                             'payment', 'authorization_rule', 'authorization_request', 'incident']
    loop
        execute format('create trigger %I after insert or update on public.%I for each row execute function app.audit_row()',
                       t || '_audit', t);
    end loop;
end $$;

-- ═════════════ 20261020155454_funciones_api.sql ═════════════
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

-- ═════════════ 20261022003444_operaciones_v2.sql ═════════════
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

-- ═════════════ 20261022014222_tickets_uso.sql ═════════════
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

-- ═════════════ 20261027205043_cierre_caja_solo_supervision.sql ═════════════
-- PROPUESTA, NO APLICADA. Fuera de supabase/migrations a propósito: ni la CLI ni
-- la CI la ejecutan como migración. Igual que las migraciones, no lleva
-- begin/commit. Se convierte en migración copiándola a supabase/migrations con una
-- fecha nueva, solo con autorización expresa del dueño.
--
-- Problema: el servidor acepta SHIFT_CLOSED de cualquier cuenta. La regla «la caja
-- la cierra la supervisora o el dueño» solo vive en la app desde el 27-10-2026, y
-- un teléfono con un APK anterior puede cerrar con una cuenta de empleado (en dev,
-- un cierre así quedó ACCEPTED el 24-10-2026).
--
-- Qué cambia: si la sesión que envía SHIFT_CLOSED no es un perfil activo
-- SUPERVISOR u OWNER, la operación queda en CONFLICT
-- ('cierre_de_caja_sin_permiso') con una incidencia UNAUTHORIZED_SHIFT_CLOSE. El
-- cierre se guarda igual: ya ocurrió en el teléfono y el arqueo no se debe perder
-- (misma regla que una anulación sin autorización). La supervisora o el dueño lo
-- revisa y resuelve la incidencia en el panel.
--
-- Qué NO cambia:
--   - Las demás validaciones del cierre (turno desconocido, de otro teléfono, ya
--     cerrado, fecha inválida) van antes y siguen igual.
--   - Ningún otro tipo de operación, tabla, permiso ni política.
--   - La app: CONFLICT ya es un estado final que muestra «requiere atención».
--
-- app.ingest_one_v2 se reemplaza en el mismo lugar con el cuerpo de
-- 20261022000100_operaciones_v2.sql (que la migración 20261022000200 renombró de
-- app.ingest_one a app.ingest_one_v2) más las líneas marcadas «P15». Para revisar:
--   diff <(sed -n '410,836p' supabase/migrations/20261022000100_operaciones_v2.sql) \
--        <(sed -n '/^create or replace function app.ingest_one_v2/,/^end \$\$;/p' <este archivo>)
--
-- De dónde sale el rol: de public.profile para p_uid, que ingest_operations toma de
-- auth.uid() (el JWT que firmó Supabase Auth). Nada del lote decide el rol: el
-- teléfono no envía un rol, y si enviara 'role' o 'authorization' se ignoran. El
-- autor declarado (actorUserRef) ya debe coincidir con esa sesión o la operación
-- queda DEFERRED. Solo el dueño puede escribir profile (RLS y profile_guard).
-- Cuenta: el rol al momento de recibir el envío, no al momento del cierre en el
-- teléfono (el servidor no guarda historial de roles).
--
-- Atomicidad: es el mismo bloque begin … exception de siempre. El registro del
-- envío, el cierre del turno y la incidencia se guardan juntos; si cualquiera
-- falla, no queda ninguno y el envío queda REJECTED con el error.
--
-- Pruebas: supabase/propuestas/pruebas/p15_cierre_caja.sql con
-- supabase/local/validar_propuesta_p15.sh. Al convertirla en migración hay que
-- ajustar dos líneas de supabase/tests/02_operaciones_v2.sql, que hoy esperan
-- ACCEPTED para el cierre de un empleado:
--   git apply supabase/propuestas/pruebas/p15_ajuste_tests_02.diff
--
-- Cómo aplicarla en dev cuando se autorice: ver supabase/propuestas/README.md.
-- No usar `supabase db push`: las versiones registradas en dev no coinciden con
-- los nombres de archivo y la CLI intentaría aplicar de nuevo las cinco migraciones.

alter table public.incident drop constraint incident_type_check;
alter table public.incident add constraint incident_type_check check (type in (
    'DUPLICATE_PUBLIC_CODE', 'DUPLICATE_ACTIVE_PLATE', 'POSSIBLE_DOUBLE_CHARGE',
    'DOUBLE_CLOSE', 'CLOSE_AFTER_VOID', 'UNAUTHORIZED_VOID',
    'UNAUTHORIZED_PLATE_CORRECTION', 'PLATE_CORRECTION_MISMATCH', 'PAYMENT_ON_VOIDED_STAY',
    'MANUAL',
    'UNAUTHORIZED_PAYMENT_VOID', 'UNAUTHORIZED_SPECIAL_TICKET_VOID', 'SHIFT_OVERLAP',
    'SPECIAL_TICKET_USED_AFTER_VOID', 'SPECIAL_TICKET_OVERUSED',
    -- P15
    'UNAUTHORIZED_SHIFT_CLOSE'));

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
revoke all on function app.ingest_one_v2(uuid, uuid, jsonb) from public;

-- ═════════════ 20261027205054_roles_sin_nulos.sql ═════════════
-- PROPUESTA, NO APLICADA. Fuera de supabase/migrations a propósito: ni la CLI ni
-- la CI la ejecutan como migración. Sin begin/commit, como las migraciones. Se
-- convierte en migración copiándola a supabase/migrations con una fecha nueva, solo
-- con autorización expresa del dueño.
--
-- Problema: app.is_staff() y app.is_owner() devuelven NULL (no false) cuando la
-- sesión no tiene un perfil activo: `NULL in (...)` es NULL. En RLS da igual (NULL
-- niega), pero public.resolve_incident() hace `if not app.is_staff() then raise`,
-- y `not NULL` tampoco entra al if. Resultado, comprobado en PostgreSQL local: una
-- supervisora DESACTIVADA que conozca el id de una incidencia la puede marcar como
-- resuelta. Una cuenta sin perfil también pasa esa barrera y solo la detiene la
-- clave foránea de resolved_by.
--
-- Qué cambia: las dos funciones devuelven false en vez de NULL. Misma firma, mismos
-- permisos (create or replace los conserva).
--
-- Qué NO cambia: ninguna política, tabla, dato ni otra función. En RLS, NULL y
-- false significan lo mismo (se niega), así que nadie gana ni pierde acceso; solo se
-- cierra la barrera de resolve_incident. app.is_member() ya devolvía false.
--
-- Pruebas: supabase/propuestas/pruebas/p16_roles_sin_nulos.sql con
-- supabase/local/validar_propuesta_p16.sh.

create or replace function app.is_staff() returns boolean
    language sql stable set search_path = '' as $$
    select coalesce(app.current_member_role() in ('SUPERVISOR', 'OWNER'), false)
$$;
create or replace function app.is_owner() returns boolean
    language sql stable set search_path = '' as $$
    select coalesce(app.current_member_role() = 'OWNER', false)
$$;

commit;
