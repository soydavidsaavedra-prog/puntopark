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
