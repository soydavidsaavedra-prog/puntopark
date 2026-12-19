-- PUNTO PARK: TODO lo pendiente en un solo archivo (pasos 2, 3, 4 y 5).
-- ANTES: Supabase > Authentication > Users > Add user > Create new user
--   correo puntopark@gmail.com, contraseña fuerte, marcar "Auto Confirm User".
-- Luego: SQL Editor > New query > pegar TODO > Run.
-- Se puede pegar de nuevo sin riesgo: lo que ya está aplicado no se duplica.

-- ===== PASO 2 =====
begin;

do $plantilla$
declare
  v_id uuid;
begin
  if to_regclass('public.profile') is null then
    raise exception 'Falta el esquema: pegar antes 1a, 1b y 1c.';
  end if;
  select id into v_id from auth.users
   where lower(email) = 'puntopark@gmail.com' and email_confirmed_at is not null;
  if v_id is null then
    raise exception 'No existe el usuario puntopark@gmail.com confirmado. Crearlo en Authentication → Users → Add user (marcar Auto Confirm User).';
  end if;
  if exists (select 1 from public.profile where role = 'OWNER') then
    if exists (select 1 from public.profile where id = v_id and role = 'OWNER') then
      raise notice 'El dueño ya existía: no se cambia nada.';
      return;
    end if;
    raise exception 'Ya hay otro dueño en esta base. No se crea un segundo.';
  end if;
  insert into public.profile (id, display_name, role) values (v_id, 'Paulina', 'OWNER');
end $plantilla$;

insert into public.payment_method (name, kind, sort_order) values
    ('Efectivo', 'CASH', 1),
    ('Débito', 'ELECTRONIC', 2)
on conflict (name) do nothing;

select p.display_name as "dueño creado", u.email as correo, p.role as rol, p.active as activo,
       (select string_agg(name, ', ' order by sort_order) from public.payment_method) as medios_de_pago
  from public.profile p join auth.users u on u.id = p.id
 where p.role = 'OWNER';

commit;

-- ===== PASO 3 =====
begin;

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

    select * into v_prev from public.payment_reconciliation where id = p_id;
    if found then
        if v_prev.payment_id = p_payment_id and v_prev.result = p_result and v_prev.reconciled_by = v_uid then
            return jsonb_build_object('id', v_prev.id, 'paymentId', v_prev.payment_id, 'result', v_prev.result,
                                      'incidentId', v_prev.incident_id, 'duplicate', true);
        end if;
        raise exception 'Identificador de conciliación reutilizado' using errcode = 'unique_violation';
    end if;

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

-- ===== PASO 4 =====
begin;

do $plantilla$
begin
  if to_regclass('public.tariff_version') is null then
    raise exception 'Falta el esquema: pegar antes 1a, 1b y 1c.';
  end if;
  if not exists (select 1 from public.profile where role = 'OWNER' and active) then
    raise exception 'Falta el dueño: pegar antes el paso 2.';
  end if;
end $plantilla$;

create or replace function app.tiers_error(p_tiers jsonb) returns text
    language plpgsql immutable set search_path = '' as $$
declare
    v_item jsonb;
    v_prev_min integer := 0;
    v_prev_price bigint := -1;
    v_min integer;
    v_price bigint;
begin
    if p_tiers is null or jsonb_typeof(p_tiers) <> 'array' then
        return 'Los tramos deben ser una lista';
    end if;
    if jsonb_array_length(p_tiers) > 12 then
        return 'Máximo 12 tramos';
    end if;
    for v_item in select value from jsonb_array_elements(p_tiers) loop
        if jsonb_typeof(v_item) <> 'object'
           or jsonb_typeof(v_item -> 'up_to_minutes') <> 'number'
           or jsonb_typeof(v_item -> 'price_clp') <> 'number' then
            return 'Cada tramo necesita minutos y precio';
        end if;
        v_min := (v_item ->> 'up_to_minutes')::numeric;
        v_price := (v_item ->> 'price_clp')::numeric;
        if (v_item ->> 'up_to_minutes')::numeric <> v_min or (v_item ->> 'price_clp')::numeric <> v_price then
            return 'Minutos y precios van sin decimales';
        end if;
        if v_min <= 0 then return 'Cada tramo debe durar más de 0 minutos'; end if;
        if v_price < 0 then return 'El precio de un tramo no puede ser negativo'; end if;
        if v_min <= v_prev_min then return 'Los tramos deben ir de menor a mayor tiempo'; end if;
        if v_price < v_prev_price then return 'Un tramo no puede costar menos que el anterior'; end if;
        v_prev_min := v_min;
        v_prev_price := v_price;
    end loop;
    return null;
end $$;
revoke all on function app.tiers_error(jsonb) from public;
grant execute on function app.tiers_error(jsonb) to authenticated, service_role;

alter table public.tariff_version add column if not exists tiers jsonb not null default '[]'::jsonb;
alter table public.tariff_version drop constraint if exists tariff_version_tiers_check;
alter table public.tariff_version add constraint tariff_version_tiers_check check (
    app.tiers_error(tiers) is null
    and (jsonb_array_length(tiers) = 0 or (mode = 'PER_BLOCK' and max_window_minutes is null))
);
grant insert (tiers) on public.tariff_version to authenticated;

create or replace function public.save_tariff(
    p_tariff_id uuid,
    p_name text,
    p_unit_price_clp bigint,
    p_unit_minutes integer,
    p_grace_minutes integer,
    p_grace_mode text,
    p_tiers jsonb,
    p_active boolean default true
) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_tariff public.tariff;
    v_prev public.tariff_version;
    v_first_from timestamptz;
    v_new public.tariff_version;
    v_err text;
    v_name text := btrim(coalesce(p_name, ''));
begin
    if not app.is_owner() then
        raise exception 'Solo el dueño cambia las tarifas' using errcode = 'insufficient_privilege';
    end if;
    if length(v_name) not between 1 and 80 then
        raise exception 'El nombre de la tarifa es obligatorio (máximo 80 letras)' using errcode = 'check_violation';
    end if;
    if p_unit_price_clp is null or p_unit_price_clp < 0 then
        raise exception 'El precio no puede ser negativo' using errcode = 'check_violation';
    end if;
    if p_unit_minutes is null or p_unit_minutes < 1 or p_unit_minutes > 1440 then
        raise exception 'El bloque debe durar entre 1 y 1440 minutos' using errcode = 'check_violation';
    end if;
    if p_grace_minutes is null or p_grace_minutes < 0 or p_grace_minutes > 1440 then
        raise exception 'La cortesía debe estar entre 0 y 1440 minutos' using errcode = 'check_violation';
    end if;
    if p_grace_mode is null or p_grace_mode not in ('FREE_WITHIN_THEN_FULL', 'ALWAYS_DEDUCTED') then
        raise exception 'Tipo de cortesía desconocido' using errcode = 'invalid_parameter_value';
    end if;
    v_err := app.tiers_error(coalesce(p_tiers, '[]'::jsonb));
    if v_err is not null then
        raise exception '%', v_err using errcode = 'check_violation';
    end if;

    if p_tariff_id is null then
        if exists (select 1 from public.tariff t where lower(btrim(t.name)) = lower(v_name)) then
            raise exception 'Ya existe una tarifa con ese nombre' using errcode = 'unique_violation';
        end if;
        insert into public.tariff (name, active) values (v_name, coalesce(p_active, true)) returning * into v_tariff;
    else
        select * into v_tariff from public.tariff where id = p_tariff_id for update;
        if not found then
            raise exception 'La tarifa no existe' using errcode = 'no_data_found';
        end if;
        if exists (select 1 from public.tariff t where t.id <> v_tariff.id and lower(btrim(t.name)) = lower(v_name)) then
            raise exception 'Ya existe otra tarifa con ese nombre' using errcode = 'unique_violation';
        end if;
        if v_tariff.name <> v_name or v_tariff.active <> coalesce(p_active, v_tariff.active) then
            update public.tariff set name = v_name, active = coalesce(p_active, v_tariff.active)
             where id = v_tariff.id returning * into v_tariff;
        end if;
    end if;

    select * into v_prev from public.tariff_version
     where tariff_id = v_tariff.id order by version desc limit 1;
    select min(valid_from) into v_first_from from public.tariff_version where tariff_id = v_tariff.id;

    insert into public.tariff_version (
        tariff_id, version, mode, unit_price_clp, unit_minutes, fraction_minutes, grace_minutes, grace_mode,
        max_amount_clp, max_window_minutes, rounding_step, rounding, valid_from, valid_to, created_by, tiers)
    values (
        v_tariff.id, coalesce(v_prev.version, 0) + 1, 'PER_BLOCK', p_unit_price_clp, p_unit_minutes,
        p_unit_minutes, p_grace_minutes, p_grace_mode,
        v_prev.max_amount_clp, null, coalesce(v_prev.rounding_step, 1), coalesce(v_prev.rounding, 'UP'),
        coalesce(v_first_from, date_trunc('day', now()) - interval '1 day'), null, v_uid,
        coalesce(p_tiers, '[]'::jsonb))
    returning * into v_new;

    return jsonb_build_object('tariffId', v_tariff.id, 'name', v_tariff.name, 'version', v_new.version,
                              'active', v_tariff.active);
end $$;
revoke all on function public.save_tariff(uuid, text, bigint, integer, integer, text, jsonb, boolean) from public, anon;
grant execute on function public.save_tariff(uuid, text, bigint, integer, integer, text, jsonb, boolean) to authenticated;

create or replace function public.save_payment_method(
    p_id uuid,
    p_name text,
    p_kind text,
    p_active boolean,
    p_sort_order integer
) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_row public.payment_method;
    v_name text := btrim(coalesce(p_name, ''));
begin
    if not app.is_owner() then
        raise exception 'Solo el dueño cambia los medios de pago' using errcode = 'insufficient_privilege';
    end if;
    if length(v_name) not between 1 and 40 then
        raise exception 'El nombre del medio de pago es obligatorio (máximo 40 letras)' using errcode = 'check_violation';
    end if;
    if p_kind is null or p_kind not in ('CASH', 'ELECTRONIC') then
        raise exception 'Elige si es efectivo o electrónico' using errcode = 'invalid_parameter_value';
    end if;
    if exists (select 1 from public.payment_method m
               where lower(btrim(m.name)) = lower(v_name) and (p_id is null or m.id <> p_id)) then
        raise exception 'Ya existe un medio de pago con ese nombre' using errcode = 'unique_violation';
    end if;

    if p_id is null then
        insert into public.payment_method (name, kind, active, sort_order)
        values (v_name, p_kind, coalesce(p_active, true),
                coalesce(p_sort_order, (select coalesce(max(sort_order), 0) + 1 from public.payment_method)))
        returning * into v_row;
    else
        update public.payment_method
           set name = v_name, kind = p_kind, active = coalesce(p_active, active), sort_order = coalesce(p_sort_order, sort_order)
         where id = p_id
        returning * into v_row;
        if not found then
            raise exception 'El medio de pago no existe' using errcode = 'no_data_found';
        end if;
    end if;

    if not exists (select 1 from public.payment_method where active and kind = 'CASH') then
        raise exception 'Debe quedar al menos un medio de pago de efectivo activo' using errcode = 'check_violation';
    end if;

    return jsonb_build_object('id', v_row.id, 'name', v_row.name, 'kind', v_row.kind,
                              'active', v_row.active, 'sortOrder', v_row.sort_order);
end $$;
revoke all on function public.save_payment_method(uuid, text, text, boolean, integer) from public, anon;
grant execute on function public.save_payment_method(uuid, text, text, boolean, integer) to authenticated;

insert into public.tariff (name, active)
select 'General', true
 where not exists (select 1 from public.tariff);

insert into public.tariff_version (
    tariff_id, version, mode, unit_price_clp, unit_minutes, fraction_minutes, grace_minutes, grace_mode,
    max_amount_clp, max_window_minutes, rounding_step, rounding, valid_from, valid_to, created_by, tiers)
select t.id, 1, 'PER_BLOCK', 500, 20, 20, 2, 'ALWAYS_DEDUCTED', null, null, 1, 'UP',
       date_trunc('day', now()) - interval '1 day', null,
       (select id from public.profile where role = 'OWNER' and active order by created_at limit 1),
       '[{"up_to_minutes": 20, "price_clp": 500},
         {"up_to_minutes": 40, "price_clp": 800},
         {"up_to_minutes": 60, "price_clp": 1500}]'::jsonb
  from public.tariff t
 where t.name = 'General'
   and not exists (select 1 from public.tariff_version v where v.tariff_id = t.id);

select t.name as tarifa, v.version, v.unit_price_clp as "precio por bloque", v.unit_minutes as "minutos por bloque",
       v.grace_minutes as "cortesía (min)", v.tiers as tramos,
       (select string_agg(name || case when active then '' else ' (inactivo)' end, ', ' order by sort_order)
          from public.payment_method) as medios_de_pago
  from public.tariff t
  join public.tariff_version v on v.tariff_id = t.id
 where v.version = (select max(version) from public.tariff_version where tariff_id = t.id);

commit;

-- ===== PASO 5 =====
begin;

do $plantilla$
begin
  if to_regprocedure('app.authorization_effective_status(public.authorization_request)') is null then
    raise exception 'Falta el esquema: pegar antes 1a, 1b y 1c.';
  end if;
end $plantilla$;

drop function if exists public.paused_stay_ids();
create function public.paused_stay_ids() returns table (stay_id uuid, requested_at timestamptz)
    language sql stable security definer set search_path = '' as $$
    select r.stay_id, min(r.requested_at)
      from public.authorization_request r
      join public.stay s on s.id = r.stay_id
     where app.is_member()
       and r.request_type = 'STAY_VOID'
       and s.status = 'ACTIVE'
       and app.authorization_effective_status(r) in ('PENDING_AUTHORIZATION', 'AUTHORIZED')
     group by r.stay_id
$$;
revoke all on function public.paused_stay_ids() from public, anon;
grant execute on function public.paused_stay_ids() to authenticated;

commit;
