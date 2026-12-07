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
