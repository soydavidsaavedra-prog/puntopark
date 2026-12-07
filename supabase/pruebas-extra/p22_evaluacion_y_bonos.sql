-- Prueba de la propuesta P22 (../20261029000200_evaluacion_y_bonos.sql). Va después de P19, P20
-- y P21 (los aplica si faltan). La corre supabase/local/validar_propuesta_p22.sh. Datos
-- sintéticos PRUEBA que entran por ingest_operations, como desde los teléfonos; termina en ROLLBACK.
--
--   A. Atribución entre personas y cajas: el ingreso es de quien lo registró y la salida de
--      quien la procesó, aunque sea en otra caja; cobros por método; faltante de caja de quien
--      abrió; reenvíos no duplican; días cortados con la hora de Santiago.
--   B. Permisos para ver métricas.
--   C. Planes: solo el dueño; sin valores por defecto; métricas informativas e «solo ingresos»
--      rechazados; versiones inmutables.
--   D. Fórmula: pesos, cumplimiento con tope, «menos es mejor» con tolerancia, umbral, pago por
--      unidad con tope, tope del plan, elegibilidad.
--   E. Evaluaciones: periodo cerrado, sin duplicados, recálculo solo antes de revisar, cambio
--      de versión no altera evaluaciones decididas, revisión y decisión sin autoevaluarse.
--   F. Pago: solo aprobado, una vez, no toca la caja; auditoría y RLS.

\set QUIET on
\set ON_ERROR_STOP on
begin;

-- P19 a P22 ya son migraciones (versiones de DEV). Para probar el antes y el después,
-- dentro de esta transacción se revierten las posteriores a lo que prueba este archivo.
\ir ../revertir_p22.sql

select set_config('t.n', '0', false);

create function pg_temp.ok(cond boolean, msg text) returns void language plpgsql as $$
declare n int := current_setting('t.n')::int + 1;
begin
    if cond is distinct from true then
        raise exception 'FALLA: %', msg;
    end if;
    perform set_config('t.n', n::text, false);
    raise notice 'ok % - %', n, msg;
end $$;

create function pg_temp.throws(stmt text, msg text, state text default null) returns void language plpgsql as $$
begin
    begin
        execute stmt;
    exception when others then
        if state is null or sqlstate = state then
            perform pg_temp.ok(true, msg || ' [' || sqlstate || ']');
            return;
        end if;
        raise exception 'FALLA: % (SQLSTATE % en vez de %: %)', msg, sqlstate, state, sqlerrm;
    end;
    raise exception 'FALLA: % (no falló)', msg;
end $$;

create function pg_temp.login(uid uuid) returns void language plpgsql as $$
begin
    perform set_config('request.jwt.claims', json_build_object('sub', uid, 'role', 'authenticated')::text, false);
end $$;

-- Hora local de Santiago → milisegundos.
create function pg_temp.ms(local text) returns bigint language sql immutable as $$
    select (extract(epoch from (local::timestamp at time zone 'America/Santiago')) * 1000)::bigint
$$;
create function pg_temp.at(local text) returns timestamptz language sql immutable as $$
    select local::timestamp at time zone 'America/Santiago'
$$;

create function pg_temp.oid(n int) returns uuid language sql immutable as $$
    select ('0e220000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid
$$;

create function pg_temp.send(dev uuid, n int, typ text, ent_type text, ent uuid, stay uuid, actor uuid, shift uuid,
                             at_ms bigint, payload jsonb) returns text language sql as $$
    select r ->> 'status' || coalesce('/' || (r ->> 'note'), '') from (
    select public.ingest_operations(dev, jsonb_build_array(jsonb_build_object(
        'operationId', pg_temp.oid(n), 'seq', n, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', null, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', shift, 'authorization', 'NOT_REQUIRED', 'schemaVersion', 1, 'payload', payload,
        'createdAt', at_ms))) -> 0 as r) x
$$;

create function pg_temp.open_shift(dev uuid, actor uuid, n int, shift uuid, local text, fondo bigint) returns text language sql as $$
    select pg_temp.send(dev, n, 'SHIFT_OPENED', 'SHIFT', shift, null, actor, shift, pg_temp.ms(local),
        jsonb_build_object('shiftUuid', shift, 'openedAt', pg_temp.ms(local), 'openingFloatClp', fondo))
$$;

create function pg_temp.close_shift(dev uuid, actor uuid, n int, shift uuid, local text, expected bigint, declared bigint) returns text language sql as $$
    select pg_temp.send(dev, n, 'SHIFT_CLOSED', 'SHIFT', shift, null, actor, shift, pg_temp.ms(local),
        jsonb_build_object('shiftUuid', shift, 'closedAt', pg_temp.ms(local), 'expectedCashClp', expected,
            'declaredCashClp', declared, 'differenceClp', declared - expected, 'note', 'PRUEBA cierre'))
$$;

create function pg_temp.entry(dev uuid, actor uuid, n int, stay uuid, shift uuid, local text) returns text language sql as $$
    select pg_temp.send(dev, n, 'STAY_ENTRY_REGISTERED', 'STAY', stay, stay, actor, shift, pg_temp.ms(local),
        jsonb_build_object('stayUuid', stay, 'publicCode', 'PWD' || substr('23456789', n % 8 + 1, 1) || substr('ABCDEFGH', n % 7 + 1, 1) || 'XYZ',
            'plate', 'PB' || n || 'X', 'plateRaw', 'PB' || n || 'X', 'entryAt', pg_temp.ms(local), 'tariffVersion', 1,
            'tariffSnapshot', 'v=1;id=1;ver=1;name=PRUEBA+Auto;mode=PER_BLOCK;price=900;unit=30;vtName=Autom%C3%B3vil', 'duplicateReason', null))
$$;

create function pg_temp.pay(dev uuid, actor uuid, n int, stay uuid, pay uuid, kind text, amount bigint, shift uuid, local text) returns text language sql as $$
    select pg_temp.send(dev, n, 'PAYMENT_REGISTERED', 'PAYMENT', pay, stay, actor, shift, pg_temp.ms(local),
        jsonb_build_object('paymentUuid', pay, 'stayUuid', stay, 'amountClp', amount,
            'methodName', case kind when 'CASH' then 'PRUEBA Efectivo' else 'PRUEBA Tarjeta' end, 'methodKind', kind,
            'verification', case kind when 'CASH' then 'CASH_RECEIVED' else 'DECLARED_UNVERIFIED' end,
            'reference', null, 'paidAt', pg_temp.ms(local), 'idempotencyKey', 'prueba-p22-' || pay))
$$;

create function pg_temp.exit(dev uuid, actor uuid, n int, stay uuid, total bigint, shift uuid, local text) returns text language sql as $$
    select pg_temp.send(dev, n, 'STAY_CLOSED', 'STAY', stay, stay, actor, shift, pg_temp.ms(local),
        jsonb_build_object('stayUuid', stay, 'exitAt', pg_temp.ms(local), 'totalClp', total, 'paidClp', total,
            'balanceClp', 0, 'chargeBreakdown', 'PRUEBA', 'paymentUuid', null))
$$;

-- Métrica de una persona en un periodo (como la lee el panel, con la sesión activa).
create function pg_temp.m(who uuid, f text, t text, k text) returns numeric language plpgsql as $$
begin
    return (public.employee_performance(who, pg_temp.at(f), pg_temp.at(t)) -> 'metrics' ->> k)::numeric;
end $$;

grant execute on all functions in schema pg_temp to authenticated;

\set owner '''b2200000-0000-4000-8000-000000000001'''
\set super '''b2200000-0000-4000-8000-000000000002'''
\set empA  '''b2200000-0000-4000-8000-000000000003'''
\set empB  '''b2200000-0000-4000-8000-000000000004'''
\set empC  '''b2200000-0000-4000-8000-000000000005'''
\set devA  '''d2200000-0000-4000-8000-00000000000a'''
\set devB  '''d2200000-0000-4000-8000-00000000000b'''
\set shA   '''5a220000-0000-4000-8000-00000000000a'''
\set shB   '''5a220000-0000-4000-8000-00000000000b'''
\set st1 '''52200000-0000-4000-8000-000000000001'''
\set st2 '''52200000-0000-4000-8000-000000000002'''
\set st3 '''52200000-0000-4000-8000-000000000003'''
\set st4 '''52200000-0000-4000-8000-000000000004'''
\set st5 '''52200000-0000-4000-8000-000000000005'''
\set pay1 '''72200000-0000-4000-8000-000000000001'''
\set pay2 '''72200000-0000-4000-8000-000000000002'''
\set pay3 '''72200000-0000-4000-8000-000000000003'''
\set plan '''9b220000-0000-4000-8000-000000000001'''
\set plan2 '''9b220000-0000-4000-8000-000000000002'''
\set v1 '''9c220000-0000-4000-8000-000000000001'''
\set v2 '''9c220000-0000-4000-8000-000000000002'''
\set evA '''9e220000-0000-4000-8000-00000000000a'''
\set evB '''9e220000-0000-4000-8000-00000000000b'''
\set evC '''9e220000-0000-4000-8000-00000000000c'''
\set bp1 '''9f220000-0000-4000-8000-000000000001'''

select to_regclass('public.payment_retry_authorization') is null as falta_p19 \gset
\if :falta_p19
\ir ../../migrations/20261028040000_ejecucion_y_bloqueos.sql
\ir ../../migrations/20261028050000_bloqueo_cobro_recibido.sql
\endif
select to_regclass('public.authorization_application') is null as falta_p21 \gset
\if :falta_p21
\ir ../../migrations/20261029000100_autorizaciones_y_reporte_cierre.sql
\ir ../../migrations/20261029000300_vigencia_autorizaciones.sql
\endif

insert into auth.users (id, email) values
    (:owner, 'dueno.p22@estacionamiento.invalid'), (:super, 'supervisora.p22@estacionamiento.invalid'),
    (:empA, 'a.p22@estacionamiento.invalid'), (:empB, 'b.p22@estacionamiento.invalid'), (:empC, 'c.p22@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño P22', 'OWNER', true), (:super, 'PRUEBA Supervisora P22', 'SUPERVISOR', true),
    (:empA, 'PRUEBA Ana P22', 'EMPLOYEE', true), (:empB, 'PRUEBA Beto P22', 'EMPLOYEE', true),
    (:empC, 'PRUEBA Carla P22', 'EMPLOYEE', true);

-- Operación del 5 y 6 de octubre de 2026 (hora de Santiago, UTC−3).
--   Caja A (Ana, teléfono A, fondo 10.000): 08:00–16:00. Ana registra 1, 2 y 3; despacha 1
--   (efectivo 2.000) y 2 (tarjeta 3.000). La supervisora cierra con 11.500 contados (faltan 500).
--   Caja B (Beto, teléfono B, fondo 5.000): 16:00 → 01:00 del 6. Beto despacha 3, que entró
--   en la caja A (efectivo 1.500); registra 4 a las 23:30 del 5 y 5 a las 00:10 del 6.
--   La supervisora cierra con 6.500 (sin diferencia).
set role authenticated;
select pg_temp.login(:empA);
select public.register_device(:devA, 'PRUEBA Teléfono A P22');
select pg_temp.ok(pg_temp.open_shift(:devA, :empA, 1, :shA, '2026-10-05 08:00', 10000) = 'ACCEPTED'
                  and pg_temp.entry(:devA, :empA, 2, :st1, :shA, '2026-10-05 08:10') = 'ACCEPTED'
                  and pg_temp.entry(:devA, :empA, 3, :st2, :shA, '2026-10-05 08:20') = 'ACCEPTED'
                  and pg_temp.entry(:devA, :empA, 4, :st3, :shA, '2026-10-05 08:30') = 'ACCEPTED'
                  and pg_temp.pay(:devA, :empA, 5, :st1, :pay1, 'CASH', 2000, :shA, '2026-10-05 09:00') = 'ACCEPTED'
                  and pg_temp.exit(:devA, :empA, 6, :st1, 2000, :shA, '2026-10-05 09:00') = 'ACCEPTED'
                  and pg_temp.pay(:devA, :empA, 7, :st2, :pay2, 'ELECTRONIC', 3000, :shA, '2026-10-05 10:00') = 'ACCEPTED'
                  and pg_temp.exit(:devA, :empA, 8, :st2, 3000, :shA, '2026-10-05 10:00') = 'ACCEPTED',
    'Ana abre la caja A, registra tres ingresos y despacha dos');
select pg_temp.ok(pg_temp.entry(:devA, :empA, 2, :st1, :shA, '2026-10-05 08:10') = 'DUPLICATE', 'un reenvío del teléfono responde DUPLICATE');
select pg_temp.login(:empB);
select public.register_device(:devB, 'PRUEBA Teléfono B P22');
select pg_temp.ok(pg_temp.open_shift(:devB, :empB, 31, :shB, '2026-10-05 16:00', 5000) = 'ACCEPTED'
                  and pg_temp.pay(:devB, :empB, 32, :st3, :pay3, 'CASH', 1500, :shB, '2026-10-05 17:00') = 'ACCEPTED'
                  and pg_temp.exit(:devB, :empB, 33, :st3, 1500, :shB, '2026-10-05 17:00') = 'ACCEPTED'
                  and pg_temp.entry(:devB, :empB, 34, :st4, :shB, '2026-10-05 23:30') = 'ACCEPTED'
                  and pg_temp.entry(:devB, :empB, 35, :st5, :shB, '2026-10-06 00:10') = 'ACCEPTED',
    'Beto abre la caja B, despacha el 3 (de la caja A) y registra 4 y 5');
select pg_temp.login(:super);
select public.register_device(:devA, 'PRUEBA Teléfono A P22');
select public.register_device(:devB, 'PRUEBA Teléfono B P22');
select pg_temp.ok(pg_temp.close_shift(:devA, :super, 20, :shA, '2026-10-05 16:00', 12000, 11500) = 'ACCEPTED'
                  and pg_temp.close_shift(:devB, :super, 21, :shB, '2026-10-06 01:00', 6500, 6500) = 'ACCEPTED',
    'la supervisora cierra las dos cajas');
reset role;

select count(*) as ops_antes, (select count(*) from public.cash_movement) as mov_antes,
       (select count(*) from public.shift) as cajas_antes from public.operation \gset
\ir ../../migrations/20261029000200_evaluacion_y_bonos.sql
select pg_temp.ok((select count(*) from public.operation) = :ops_antes and (select count(*) from public.bonus_evaluation) = 0,
    'aplicar P22 no cambia operaciones y empieza sin evaluaciones');

-- ───────────────────────── A. Atribución ─────────────────────────

set role authenticated;
select pg_temp.login(:owner);
select pg_temp.ok(pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'entries') = 3
                  and pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'exits') = 2
                  and pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'operations') = 5,
    'Ana: tres ingresos y dos salidas; el reenvío no se cuenta dos veces');
select pg_temp.ok(pg_temp.m(:empB, '2026-10-05', '2026-10-07', 'exits') = 1 and pg_temp.m(:empA, '2026-10-05', '2026-10-07', 'exits') = 2,
    'la salida del 3 es de Beto aunque el ingreso fue de Ana en otra caja');
select pg_temp.ok(pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'revenueCashClp') = 2000
                  and pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'revenueElectronicClp') = 3000
                  and pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'revenueTotalClp') = 5000
                  and pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'electronicUnreconciledClp') = 3000
                  and pg_temp.m(:empB, '2026-10-05', '2026-10-07', 'revenueCashClp') = 1500,
    'cobros por método y por quien cobró; el electrónico queda sin conciliar aparte');
select pg_temp.ok(pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'shifts') = 1
                  and pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'hoursWorked') = 8
                  and pg_temp.m(:empB, '2026-10-05', '2026-10-07', 'hoursWorked') = 9
                  and pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'operationsPerShift') = 5,
    'turnos, horas (8 y 9) y operaciones por turno');
select pg_temp.ok(pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'cashShortageClp') = 500
                  and pg_temp.m(:empB, '2026-10-05', '2026-10-07', 'cashShortageClp') = 0
                  and pg_temp.m(:super, '2026-10-05', '2026-10-07', 'cashShortageClp') = 0,
    'el faltante de 500 es de quien abrió la caja A, no de la supervisora que la cerró');
select pg_temp.ok(pg_temp.m(:empB, '2026-10-05', '2026-10-06', 'entries') = 1 and pg_temp.m(:empB, '2026-10-06', '2026-10-07', 'entries') = 1,
    'el ingreso de las 23:30 cuenta el 5 y el de las 00:10 el 6 (hora de Santiago, no UTC)');
select pg_temp.ok((select jsonb_array_length(public.employee_performance(:empB, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-07'), 'day') -> 'series')) = 2
                  and (select (public.employee_performance(:empB, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-07'), 'day')
                               -> 'series' -> 0 -> 'metrics' ->> 'entries')::int) = 1
                  and (select (public.employee_performance(:empB, pg_temp.at('2026-10-01'), pg_temp.at('2026-11-01'), 'week')
                               -> 'series' -> 0 ->> 'start')::timestamptz) = pg_temp.at('2026-10-01'),
    'evolución por día y semana; el primer tramo empieza donde empieza el periodo');
select pg_temp.ok(pg_temp.m(:empA, '2026-10-06', '2026-10-07', 'entries') = 0 and pg_temp.m(:empC, '2026-10-01', '2026-11-01', 'operations') = 0,
    'sin eventos en el periodo: ceros, no errores');
select pg_temp.throws(format('select public.employee_performance(%L, %L, %L)', :empA, pg_temp.at('2026-10-06'), pg_temp.at('2026-10-05')),
    'periodo al revés rechazado', '22023');
select pg_temp.throws(format('select public.employee_performance(%L, %L, %L, %L)', :empA, pg_temp.at('2026-10-01'), pg_temp.at('2026-10-02'), 'hour'),
    'tramo desconocido rechazado', '22023');

-- ───────────────────────── B. Quién ve qué ─────────────────────────

select pg_temp.ok((select count(*) from public.team_performance(pg_temp.at('2026-10-05'), pg_temp.at('2026-10-07'))) = 5,
    'el dueño ve a todo el equipo');
select pg_temp.login(:super);
select pg_temp.ok((select count(*) from public.team_performance(pg_temp.at('2026-10-05'), pg_temp.at('2026-10-07'))) = 4
                  and not exists (select 1 from public.team_performance(pg_temp.at('2026-10-05'), pg_temp.at('2026-10-07')) where role = 'OWNER'),
    'la supervisora ve a los empleados y a sí misma, no al dueño');
select pg_temp.throws(format('select public.employee_performance(%L, %L, %L)', :owner, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')),
    'la supervisora no ve las métricas del dueño', '42501');
select pg_temp.login(:empA);
select pg_temp.ok(pg_temp.m(:empA, '2026-10-05', '2026-10-06', 'entries') = 3, 'Ana ve las suyas');
select pg_temp.throws(format('select public.employee_performance(%L, %L, %L)', :empB, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')),
    'Ana no ve las de Beto', '42501');
select pg_temp.throws(format('select * from public.team_performance(%L, %L)', pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')),
    'un empleado no ve el equipo', '42501');

-- ───────────────────────── C. Planes ─────────────────────────

\set comps '''[{"kind":"GOAL","metric":"exits","weight":2,"goal":4,"cap":1},{"kind":"GOAL","metric":"entries","weight":1,"goal":6,"cap":1},{"kind":"PER_UNIT","metric":"operations","amountPerUnitClp":100,"maxClp":1000}]'''

select pg_temp.throws(format('select public.save_bonus_plan(%L, %L, %L, true)', :plan, 'PRUEBA plan', '{EMPLOYEE}'), 'un empleado no crea planes', '42501');
select pg_temp.login(:super);
select pg_temp.throws(format('select public.save_bonus_plan(%L, %L, %L, true)', :plan, 'PRUEBA plan', '{EMPLOYEE}'), 'la supervisora no crea planes', '42501');
select pg_temp.login(:owner);
select pg_temp.throws(format('select public.save_bonus_plan(%L, %L, %L, true)', :plan, 'PRUEBA plan', '{OWNER}'), 'el dueño no participa en bonos', '23514');
select pg_temp.ok(public.save_bonus_plan(:plan, 'PRUEBA Diario', '{EMPLOYEE}', true) ->> 'name' = 'PRUEBA Diario', 'el dueño crea el plan');
select pg_temp.ok(public.save_bonus_plan(:plan2, 'PRUEBA Solo cobros', '{EMPLOYEE}', true) ->> 'active' = 'true', 'y otro para probar validaciones');
select pg_temp.throws(format('select public.publish_bonus_plan_version(%L, %L, 20000, 0.5, 30000, 1, %L, %L)', :v2, :plan2,
    '[{"kind":"GOAL","metric":"revenueTotalClp","weight":1,"goal":100000,"cap":1}]', 'PRUEBA'),
    'un plan que mide solo ingresos se rechaza', '22023');
select pg_temp.throws(format('select public.publish_bonus_plan_version(%L, %L, 20000, 0.5, 30000, 1, %L, %L)', :v2, :plan2,
    '[{"kind":"GOAL","metric":"syncProblems","weight":1,"goal":0,"tolerance":1},{"kind":"GOAL","metric":"exits","weight":1,"goal":4,"cap":1}]', 'PRUEBA'),
    'un envío con conflicto (posible falla técnica) no se puede penalizar', '22023');
select pg_temp.throws(format('select public.publish_bonus_plan_version(%L, %L, 20000, 0.5, 30000, 1, %L, %L)', :v2, :plan2,
    '[{"kind":"GOAL","metric":"cashShortageClp","weight":1,"goal":0,"tolerance":1000},{"kind":"GOAL","metric":"exits","weight":1,"goal":4,"cap":1}]', 'PRUEBA'),
    'el faltante de caja no castiga a nadie sin atribución verificable: no se usa en un bono', '22023');
select pg_temp.throws(format('select public.publish_bonus_plan_version(%L, %L, 20000, 0.5, 30000, 1, %L, %L)', :v2, :plan2,
    '[{"kind":"GOAL","metric":"stayVoids","weight":1,"goal":0,"tolerance":1},{"kind":"GOAL","metric":"exits","weight":1,"goal":4,"cap":1}]', 'PRUEBA'),
    'las anulaciones pedidas por la persona no se pueden penalizar', '22023');
select pg_temp.throws(format('select public.publish_bonus_plan_version(%L, %L, 20000, 0.5, 30000, 1, %L, %L)', :v2, :plan2,
    '[{"kind":"GOAL","metric":"exits","weight":1,"goal":4}]', 'PRUEBA'),
    'sin tope de cumplimiento no hay valor por defecto', '22023');
select pg_temp.throws(format('select public.publish_bonus_plan_version(%L, %L, 20000, 0.5, 30000, 1, %L, %L)', :v2, :plan2,
    '[{"kind":"GOAL","metric":"exits","weight":0,"goal":4,"cap":1}]', 'PRUEBA'),
    'peso 0 rechazado', '22023');
select pg_temp.throws(format('select public.publish_bonus_plan_version(%L, %L, 20000, null, 30000, 1, %L, %L)', :v2, :plan2, :comps, 'PRUEBA'),
    'sin umbral no hay valor por defecto', '22023');
select pg_temp.throws(format('select public.publish_bonus_plan_version(%L, %L, 20000, 0.5, 30000, 1, %L, %L)', :v2, :plan2,
    '[{"kind":"PER_UNIT","metric":"revenueCashClp","amountPerUnitClp":1,"maxClp":1000},{"kind":"GOAL","metric":"exits","weight":1,"goal":4,"cap":1}]', 'PRUEBA'),
    'el pago por unidad no se aplica a pesos', '22023');
select pg_temp.throws(format('select public.publish_bonus_plan_version(%L, %L, 20000, 0.5, 30000, 1, %L, %L)', :v2, :plan2,
    '[{"kind":"PER_UNIT","metric":"operationsPerShift","amountPerUnitClp":1,"maxClp":1000},{"kind":"GOAL","metric":"exits","weight":1,"goal":4,"cap":1}]', 'PRUEBA'),
    'ni a un promedio', '22023');
select pg_temp.ok(public.publish_bonus_plan_version(:v1, :plan, 20000, 0.5, 30000, 1, :comps, 'PRUEBA versión inicial') ->> 'version' = '1',
    'el dueño publica la versión 1');
select pg_temp.ok(public.publish_bonus_plan_version(:v1, :plan, 20000, 0.5, 30000, 1, :comps, 'PRUEBA versión inicial') ->> 'version' = '1',
    'publicar de nuevo lo mismo con el mismo id no crea otra versión');
reset role;
select pg_temp.throws(format('update public.bonus_plan_version set base_amount_clp = 1 where id = %L', :v1), 'una versión publicada no se modifica');
select pg_temp.throws(format('delete from public.bonus_plan_version where id = %L', :v1), 'ni se borra');

-- ───────────────────────── D. Fórmula ─────────────────────────
-- Ana el 5: salidas 2/4 = 0,5 (peso 2); ingresos 3/6 = 0,5 (peso 1).
-- Puntaje (2×0,5 + 1×0,5)/3 = 0,5 ≥ umbral 0,5 → metas 20.000 × 0,5 = 10.000.
-- Operaciones 5 × 100 = 500 (tope 1.000). Bono 10.500 (tope del plan 30.000).
-- Beto el 5 y 6: salidas 1/4 = 0,25; ingresos 2/6 = 0,3333. Puntaje (0,5+0,3333)/3 = 0,2778 < 0,5
-- → metas 0; 3 operaciones × 100 = 300 → 300. Su faltante de caja (0) ya no influye en nada.

set role authenticated;
select pg_temp.login(:owner);
select (public.preview_bonus(:v1, :empA, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')) -> 'result') as ra \gset
select pg_temp.ok((:'ra'::jsonb ->> 'score')::numeric = 0.5 and (:'ra'::jsonb ->> 'goalAmountClp')::int = 10000
                  and (:'ra'::jsonb ->> 'perUnitAmountClp')::int = 500 and (:'ra'::jsonb ->> 'totalClp')::int = 10500,
    'Ana: puntaje 0,5, metas 10.000, por unidad 500, total 10.500');
select pg_temp.ok((:'ra'::jsonb -> 'components' -> 1 ->> 'attainment')::numeric = 0.5
                  and not (:'ra'::jsonb::text like '%cashShortage%'),
    '3 ingresos sobre meta 6 cumplen la mitad; el faltante de 500 de Ana no entra en el cálculo');
select (public.preview_bonus(:v1, :empB, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-07')) -> 'result') as rb \gset
select pg_temp.ok((:'rb'::jsonb ->> 'score')::numeric = 0.2778 and (:'rb'::jsonb ->> 'goalAmountClp')::int = 0
                  and (:'rb'::jsonb ->> 'totalClp')::int = 300,
    'Beto: puntaje 0,2778 bajo el umbral, sin metas; solo 300 por unidad');
select pg_temp.ok((public.preview_bonus(:v1, :empA, pg_temp.at('2026-10-06'), pg_temp.at('2026-10-07')) -> 'result') @> '{"eligible": false, "totalClp": 0}',
    'sin turnos en el periodo no es elegible (mínimo 1 turno)');
select pg_temp.ok((public.preview_bonus(:v1, :super, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-07')) -> 'result' ->> 'notEligibleReason') like '%rol%',
    'la supervisora no participa en un plan de empleados');
select pg_temp.ok((public.preview_bonus(:v1, :empA, pg_temp.at('2026-10-29'), now() + interval '1 day') ->> 'periodOpen')::boolean,
    'la vista previa de un periodo en curso se marca como estimado');

-- Versión 2: más exigente y con tope bajo, para probar umbral y tope.
select pg_temp.ok(public.publish_bonus_plan_version(:v2, :plan, 20000, 0.6, 5000, 1,
    '[{"kind":"GOAL","metric":"exits","weight":1,"goal":1,"cap":2},{"kind":"PER_UNIT","metric":"entries","amountPerUnitClp":2000,"maxClp":4000}]',
    'PRUEBA versión 2') ->> 'version' = '2', 'el dueño publica la versión 2');
select (public.preview_bonus(:v2, :empA, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')) -> 'result') as ra2 \gset
select pg_temp.ok((:'ra2'::jsonb -> 'components' -> 0 ->> 'attainment')::numeric = 2 and (:'ra2'::jsonb ->> 'score')::numeric = 1,
    'sobrecumplimiento: 2 salidas sobre meta 1 marca 2 (tope 2), pero el puntaje no pasa de 1');
select pg_temp.ok((:'ra2'::jsonb -> 'components' -> 1 ->> 'amountClp')::int = 4000 and (:'ra2'::jsonb ->> 'totalClp')::int = 5000
                  and (:'ra2'::jsonb ->> 'capped')::boolean,
    'por unidad 3 × 2.000 topado en 4.000; 20.000 + 4.000 topado por el plan en 5.000');
select pg_temp.ok((public.preview_bonus(:v2, :empB, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')) -> 'result') @> '{"goalAmountClp": 20000}'
                  and (public.preview_bonus(:v2, :empC, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')) -> 'result') @> '{"eligible": false}',
    'umbral y elegibilidad por persona');

-- ───────────────────────── E. Evaluaciones ─────────────────────────

select pg_temp.throws(format('select public.calculate_bonus_evaluation(%L, %L, %L, %L, %L)', :evA, :v1, :empA,
    pg_temp.at('2026-10-29'), now() + interval '1 day'), 'un periodo que no terminó no se evalúa', '22023');
select pg_temp.ok(public.calculate_bonus_evaluation(:evA, :v1, :empA, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')) ->> 'estimated_clp' = '10500',
    'evaluación de Ana con la versión 1: 10.500');
select pg_temp.ok(public.calculate_bonus_evaluation(:evB, :v1, :empB, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-07')) ->> 'status' = 'CALCULATED',
    'evaluación de Beto');
select pg_temp.throws(format('select public.calculate_bonus_evaluation(%L, %L, %L, %L, %L)', :evC, :v1, :empA,
    pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')), 'otra evaluación del mismo plan, persona y periodo se rechaza', '23505');
select pg_temp.ok(public.calculate_bonus_evaluation(:evB, :v2, :empB, pg_temp.at('2026-10-05'), pg_temp.at('2026-10-07')) ->> 'plan_version_id' = :v2::text,
    'antes de revisarla, la de Beto se recalcula con la versión 2');
select pg_temp.login(:empA);
select pg_temp.throws(format('select public.review_bonus_evaluation(%L, %L)', :evA, 'PRUEBA ok'), 'Ana no revisa la suya', '42501');
select pg_temp.throws(format('select public.calculate_bonus_evaluation(%L, %L, %L, %L, %L)', :evA, :v2, :empA,
    pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')), 'Ana no recalcula la suya', '42501');
select pg_temp.login(:super);
select pg_temp.ok(public.review_bonus_evaluation(:evA, 'PRUEBA revisada con las planillas') ->> 'status' = 'REVIEWED',
    'la supervisora revisa la evaluación de Ana');
select pg_temp.throws(format('select public.decide_bonus_evaluation(%L, %L, 10500, null)', :evA, 'APPROVED'),
    'la supervisora no aprueba bonos', '42501');
select pg_temp.login(:owner);
select pg_temp.throws(format('select public.calculate_bonus_evaluation(%L, %L, %L, %L, %L)', :evA, :v2, :empA,
    pg_temp.at('2026-10-05'), pg_temp.at('2026-10-06')), 'una evaluación revisada no se recalcula con otra versión', '23514');
select pg_temp.throws(format('select public.decide_bonus_evaluation(%L, %L, 10500, null)', :evB, 'APPROVED'),
    'no se aprueba sin revisión', '23514');
select pg_temp.throws(format('select public.decide_bonus_evaluation(%L, %L, 9000, null)', :evA, 'APPROVED'),
    'un monto distinto del calculado necesita nota', '22023');
select pg_temp.ok(public.decide_bonus_evaluation(:evA, 'APPROVED', 10500, null) ->> 'final_amount_clp' = '10500',
    'el dueño aprueba 10.500');
select pg_temp.throws(format('select public.decide_bonus_evaluation(%L, %L, 10500, null)', :evA, 'APPROVED'), 'no se aprueba dos veces', '23514');
select pg_temp.ok(public.decide_bonus_evaluation(:evB, 'REJECTED', null, 'PRUEBA datos en revisión') ->> 'status' = 'REJECTED',
    'y rechaza la de Beto con motivo');
select pg_temp.ok(public.publish_bonus_plan_version('9c220000-0000-4000-8000-000000000003', :plan, 99000, 0.1, 99000, 0, :comps,
                  'PRUEBA versión 3') ->> 'version' = '3'
                  and (select plan_version_id = :v1 and estimated_clp = 10500 and final_amount_clp = 10500
                       from public.bonus_evaluation where id = :evA),
    'una versión nueva no cambia la evaluación aprobada: conserva su versión y montos');
reset role;
select pg_temp.throws(format('update public.bonus_evaluation set final_amount_clp = 1 where id = %L', :evA), 'una evaluación decidida no se edita', '23514');
select pg_temp.throws(format('delete from public.bonus_evaluation where id = %L', :evA), 'ni se borra');

-- ───────────────────────── F. Pago, caja, auditoría, RLS ─────────────────────────

set role authenticated;
select pg_temp.login(:owner);
select pg_temp.throws(format('select public.register_bonus_payment(%L, %L, now(), null, null)', :bp1, :evB),
    'un bono rechazado no se paga', '23514');
select pg_temp.ok((select count(*) from public.bonus_payment) = 0, 'aprobar no registró ningún pago');
select pg_temp.ok(public.register_bonus_payment(:bp1, :evA, now(), 'PRUEBA transferencia 123', null) ->> 'amount_clp' = '10500',
    'el dueño registra el pago del monto aprobado');
select pg_temp.ok(public.register_bonus_payment(:bp1, :evA, now(), 'PRUEBA transferencia 123', null) ->> 'id' = :bp1::text,
    'registrar el mismo pago otra vez no lo duplica');
select pg_temp.throws(format('select public.register_bonus_payment(%L, %L, now(), null, null)', '9f220000-0000-4000-8000-000000000002', :evA),
    'un bono no se paga dos veces', '23505');
reset role;
select pg_temp.ok((select count(*) from public.cash_movement) = :mov_antes and (select count(*) from public.shift) = :cajas_antes,
    'nada de esto tocó la caja operativa');
select pg_temp.ok((select count(*) from public.audit_log where table_name = 'bonus_plan_version' and actor_id = :owner) = 3
                  and (select count(*) from public.audit_log where table_name = 'bonus_evaluation' and row_id = :evA::text
                       and new_row ->> 'status' = 'REVIEWED' and actor_id = :super) = 1
                  and (select count(*) from public.audit_log where table_name = 'bonus_evaluation' and row_id = :evA::text
                       and new_row ->> 'status' = 'APPROVED' and actor_id = :owner) = 1
                  and (select count(*) from public.audit_log where table_name = 'bonus_payment' and actor_id = :owner) = 1,
    'audit_log guarda quién publicó cada versión, quién revisó, quién aprobó y quién registró el pago');
set role authenticated;
select pg_temp.login(:empA);
select pg_temp.ok((select count(*) from public.bonus_evaluation) = 1 and (select count(*) from public.bonus_payment) = 1
                  and (select count(*) from public.bonus_plan_version) = 1,
    'Ana ve su evaluación, su pago y la versión con la que se calculó');
select pg_temp.throws($$update public.bonus_evaluation set estimated_clp = 99999$$, 'Ana no puede modificar sus resultados', '42501');
select pg_temp.throws($$insert into public.bonus_plan (id, name, eligible_roles, active, created_by, updated_by)
                       values (gen_random_uuid(), 'PRUEBA mío', '{EMPLOYEE}', true, auth.uid(), auth.uid())$$,
    'ni crear reglas directo en la tabla', '42501');
select pg_temp.login(:empB);
select pg_temp.ok((select count(*) from public.bonus_evaluation) = 1 and (select status from public.bonus_evaluation) = 'REJECTED',
    'Beto ve solo la suya');
select pg_temp.login(:super);
select pg_temp.ok((select count(*) from public.bonus_evaluation) = 2, 'la supervisora ve las de los empleados');
reset role;
set role anon;
select pg_temp.throws($$select count(*) from public.bonus_evaluation$$, 'anon no lee evaluaciones', '42501');
reset role;

select current_setting('t.n') as total \gset
\echo == P22: :total comprobaciones en verde
rollback;
