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
