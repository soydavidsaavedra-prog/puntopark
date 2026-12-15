-- PASO 4 (se pega después de 1a, 1b, 1c y 2): las TARIFAS y los MEDIOS DE PAGO se cambian
-- desde el panel web, solo el dueño, y los teléfonos los descargan solos.
--
-- Qué cambia:
--   1. tariff_version guarda también los TRAMOS (columna tiers, lista de
--      {"up_to_minutes": 20, "price_clp": 500}, de menor a mayor). Vacía = sin tramos.
--   2. public.save_tariff(...): el dueño guarda una versión nueva de una tarifa (o la crea).
--      Los datos que el panel no muestra (modo, redondeo, máximos) se copian de la versión
--      anterior. Las estadías ya abiertas siguen con la tarifa con la que entraron.
--   3. public.save_payment_method(...): el dueño crea, renombra, ordena, activa o
--      desactiva un medio de pago. Siempre queda al menos uno de efectivo activo.
--   4. Si el servidor no tiene ninguna tarifa, crea «General» con la tarifa de PUNTO PARK:
--      0-20 min $500, 21-40 $800, 41-60 $1.500 y luego $500 cada 20 min; cortesía 2 min.
--
-- Todo queda en la auditoría (quién y cuándo). No borra ni modifica datos existentes.
-- Se puede pegar de nuevo sin riesgo. Requiere que el dueño ya exista (paso 2).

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

-- 1. Tramos ───────────────────────────────────────────────────────────────────────────

-- null si los tramos son válidos; si no, el motivo. Mismas reglas que la app.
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

-- 2. Guardar una tarifa ──────────────────────────────────────────────────────────────────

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
    -- La vigencia se conserva desde la primera versión: un teléfono con la hora un poco
    -- atrasada nunca queda sin tarifa vigente.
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

-- 3. Medios de pago ──────────────────────────────────────────────────────────────────────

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

-- 4. Tarifa inicial (solo si el servidor no tiene ninguna) ──────────────────────────────────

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
