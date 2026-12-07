-- Prueba de la propuesta P14 (../20261027000100_panel_supervisora_lectura.sql).
-- No está en supabase/tests porque la propuesta no es migración: la corre
-- supabase/local/validar_propuesta_p14.sh en un PostgreSQL local vacío.
--
-- Comprueba el antes (vista limitada de hoy) y el después (lectura global) en la
-- misma transacción, y que la supervisora sigue sin auditoría, sin envíos y sin
-- ninguna escritura directa. Datos sintéticos PRUEBA; termina en ROLLBACK.

\set QUIET on
\set ON_ERROR_STOP on
begin;

-- P19 a P22 ya son migraciones (versiones de DEV). Para probar el antes y el después,
-- dentro de esta transacción se revierten las posteriores a lo que prueba este archivo.
\ir ../revertir_p22.sql
\ir ../revertir_p21.sql
\ir ../revertir_p20.sql
\ir ../revertir_p19.sql

-- P14 ya es migración (20261028000300, aplicada en DEV el 27-10). Para seguir
-- probando el antes y el después, dentro de esta transacción se vuelve al estado
-- anterior con la reversión y luego se aplica la propuesta.
\ir ../revertir_p14.sql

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

create function pg_temp.op(op_id uuid, seq int, typ text, ent_type text, ent uuid, stay uuid, cause uuid, dev uuid,
                           actor uuid, auth text, shift_ref uuid, payload jsonb) returns jsonb language sql as $$
    select jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', cause, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', shift_ref, 'authorization', auth, 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792500000000::bigint)
$$;

-- Lo que ve quien tiene la sesión en las cinco tablas de la propuesta y en las dos que no cambian.
create function pg_temp.seen() returns text language sql as $$
    select format('stay=%s payment=%s shift=%s cash_movement=%s payment_void=%s operation=%s audit_log=%s',
        (select count(*) from public.stay), (select count(*) from public.payment), (select count(*) from public.shift),
        (select count(*) from public.cash_movement), (select count(*) from public.payment_void),
        (select count(*) from public.operation), (select count(*) from public.audit_log))
$$;
grant execute on function pg_temp.seen() to authenticated;

\set owner  '''b1400000-0000-4000-8000-000000000001'''
\set super  '''b1400000-0000-4000-8000-000000000002'''
\set emp    '''b1400000-0000-4000-8000-000000000003'''
\set emp2   '''b1400000-0000-4000-8000-000000000004'''
\set superx '''b1400000-0000-4000-8000-000000000005'''
\set dev    '''d1400000-0000-4000-8000-000000000001'''
\set shift  '''5f140000-0000-4000-8000-000000000001'''
\set mov    '''3c140000-0000-4000-8000-000000000001'''
\set active '''51400000-0000-4000-8000-00000000000a'''
\set closed '''51400000-0000-4000-8000-00000000000b'''
\set voided '''51400000-0000-4000-8000-00000000000c'''
\set pay    '''71400000-0000-4000-8000-00000000000b'''
\set pay2   '''71400000-0000-4000-8000-00000000000c'''

insert into auth.users (id, email) values
    (:owner, 'dueno.p14@estacionamiento.invalid'),
    (:super, 'supervisora.p14@estacionamiento.invalid'),
    (:emp, 'empleado.p14@estacionamiento.invalid'),
    (:emp2, 'empleado2.p14@estacionamiento.invalid'),
    (:superx, 'supervisora.inactiva.p14@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:super, 'PRUEBA Supervisora', 'SUPERVISOR', true),
    (:emp, 'PRUEBA Empleado', 'EMPLOYEE', true),
    (:emp2, 'PRUEBA Empleado 2', 'EMPLOYEE', true),
    (:superx, 'PRUEBA Supervisora inactiva', 'SUPERVISOR', false);

-- ───────────────────────── Datos: todo lo envía el empleado ─────────────────────────
-- Una caja abierta con un ingreso, una estadía dentro, una cerrada con cobro y otra
-- cerrada con su cobro anulado.

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(public.register_device(:dev, 'PRUEBA Teléfono P14') ->> 'status' = 'REGISTERED', 'el empleado registra su teléfono');
create temp table t_res as
select r from jsonb_array_elements(public.ingest_operations(:dev, jsonb_build_array(
    pg_temp.op('0e140000-0000-4000-8000-000000000001', 1, 'SHIFT_OPENED', 'SHIFT', :shift, null, null, :dev, null,
        'NOT_REQUIRED', :shift, jsonb_build_object('shiftUuid', :shift, 'openedAt', 1792500000000::bigint, 'openingFloatClp', 10000)),
    pg_temp.op('0e140000-0000-4000-8000-000000000002', 2, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT', :mov, null, null, :dev, null,
        'NOT_REQUIRED', :shift, jsonb_build_object('movementUuid', :mov, 'shiftUuid', :shift, 'type', 'DEPOSIT', 'amountClp', 5000,
            'reason', 'PRUEBA sencillo', 'at', 1792501000000::bigint)),
    pg_temp.op('0e140000-0000-4000-8000-000000000003', 3, 'STAY_ENTRY_REGISTERED', 'STAY', :active, :active, null, :dev, :emp,
        'NOT_REQUIRED', null, jsonb_build_object('stayUuid', :active, 'publicCode', 'PCAT2345', 'plate', 'PCAT11', 'plateRaw', 'PCAT11',
            'entryAt', 1792500000000::bigint, 'tariffVersion', 1,
            'tariffSnapshot', 'v=1;name=PRUEBA;mode=PER_BLOCK;price=900;unit=30', 'duplicateReason', null)),
    pg_temp.op('0e140000-0000-4000-8000-000000000004', 4, 'STAY_ENTRY_REGISTERED', 'STAY', :closed, :closed, null, :dev, :emp,
        'NOT_REQUIRED', null, jsonb_build_object('stayUuid', :closed, 'publicCode', 'PCAT3456', 'plate', 'PCAT22', 'plateRaw', 'PCAT22',
            'entryAt', 1792500000000::bigint, 'tariffVersion', 1,
            'tariffSnapshot', 'v=1;name=PRUEBA;mode=PER_BLOCK;price=900;unit=30', 'duplicateReason', null)),
    pg_temp.op('0e140000-0000-4000-8000-000000000005', 5, 'PAYMENT_REGISTERED', 'PAYMENT', :pay, :closed,
        '0e140000-0000-4000-8000-000000000004', :dev, :emp, 'NOT_REQUIRED', null,
        jsonb_build_object('paymentUuid', :pay, 'stayUuid', :closed, 'amountClp', 900, 'methodName', 'Efectivo',
            'methodKind', 'CASH', 'verification', 'CASH_RECEIVED', 'reference', null, 'paidAt', 1792501800000::bigint,
            'idempotencyKey', 'prueba-p14-k1')),
    pg_temp.op('0e140000-0000-4000-8000-000000000006', 6, 'STAY_CLOSED', 'STAY', :closed, :closed,
        '0e140000-0000-4000-8000-000000000004', :dev, :emp, 'NOT_REQUIRED', null,
        jsonb_build_object('stayUuid', :closed, 'exitAt', 1792501800000::bigint, 'totalClp', 900, 'paidClp', 900,
            'balanceClp', 0, 'chargeBreakdown', '1 bloque', 'paymentUuid', :pay)),
    pg_temp.op('0e140000-0000-4000-8000-000000000007', 7, 'STAY_ENTRY_REGISTERED', 'STAY', :voided, :voided, null, :dev, :emp,
        'NOT_REQUIRED', null, jsonb_build_object('stayUuid', :voided, 'publicCode', 'PCAT4567', 'plate', 'PCAT33', 'plateRaw', 'PCAT33',
            'entryAt', 1792500000000::bigint, 'tariffVersion', 1,
            'tariffSnapshot', 'v=1;name=PRUEBA;mode=PER_BLOCK;price=900;unit=30', 'duplicateReason', null)),
    pg_temp.op('0e140000-0000-4000-8000-000000000008', 8, 'PAYMENT_REGISTERED', 'PAYMENT', :pay2, :voided,
        '0e140000-0000-4000-8000-000000000007', :dev, :emp, 'NOT_REQUIRED', null,
        jsonb_build_object('paymentUuid', :pay2, 'stayUuid', :voided, 'amountClp', 900, 'methodName', 'Efectivo',
            'methodKind', 'CASH', 'verification', 'CASH_RECEIVED', 'reference', null, 'paidAt', 1792501800000::bigint,
            'idempotencyKey', 'prueba-p14-k2')),
    pg_temp.op('0e140000-0000-4000-8000-000000000009', 9, 'STAY_CLOSED', 'STAY', :voided, :voided,
        '0e140000-0000-4000-8000-000000000007', :dev, :emp, 'NOT_REQUIRED', null,
        jsonb_build_object('stayUuid', :voided, 'exitAt', 1792501800000::bigint, 'totalClp', 900, 'paidClp', 900,
            'balanceClp', 0, 'chargeBreakdown', '1 bloque', 'paymentUuid', :pay2)),
    pg_temp.op('0e140000-0000-4000-8000-00000000000a', 10, 'PAYMENT_VOIDED', 'PAYMENT', :pay2, :voided,
        '0e140000-0000-4000-8000-000000000007', :dev, :emp, 'REQUIRED_NOT_REQUESTED', :shift,
        jsonb_build_object('paymentUuid', :pay2, 'stayUuid', :voided, 'amountClp', 900, 'voidedAt', 1792502000000::bigint,
            'reason', 'PRUEBA cobro duplicado'))))) r;
reset role;
select pg_temp.ok((select count(*) = 10 from public.operation)
              and (select count(*) = 1 from public.shift) and (select count(*) = 1 from public.cash_movement)
              and (select count(*) = 3 from public.stay) and (select count(*) = 2 from public.payment)
              and (select count(*) = 1 from public.payment_void),
    'datos cargados: 1 caja, 1 movimiento, 3 estadías, 2 cobros, 1 anulación, 10 envíos');

-- ───────────────────────── Antes: lo que hay hoy ─────────────────────────

set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.seen() = 'stay=1 payment=0 shift=0 cash_movement=0 payment_void=0 operation=0 audit_log=0',
    'hoy la supervisora solo ve el vehículo dentro: ' || pg_temp.seen());
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.seen() = 'stay=1 payment=0 shift=0 cash_movement=0 payment_void=0 operation=0 audit_log=0',
    'hoy otro empleado solo ve el vehículo dentro: ' || pg_temp.seen());
reset role;

-- ───────────────────────── Se aplica la propuesta (solo en esta transacción) ─────────────────────────

\ir ../20261027000100_panel_supervisora_lectura.sql

select pg_temp.ok((select count(*) = 5 and bool_and(cmd = 'SELECT') from pg_policies
                   where schemaname = 'public' and policyname in ('stay_select', 'payment_select', 'shift_select',
                         'cash_movement_select', 'payment_void_select')),
    'la propuesta solo reescribe 5 políticas, todas FOR SELECT');
select pg_temp.ok((select count(*) = 0 from pg_policies where schemaname = 'public'
                   and tablename in ('stay', 'payment', 'shift', 'cash_movement', 'payment_void') and cmd <> 'SELECT'),
    'esas tablas no tienen políticas de escritura');
select pg_temp.ok((select coalesce(string_agg(distinct privilege_type, ','), '') = 'SELECT' from information_schema.role_table_grants
                   where grantee = 'authenticated' and table_schema = 'public'
                   and table_name in ('stay', 'payment', 'shift', 'cash_movement', 'payment_void', 'operation', 'audit_log')),
    'authenticated solo tiene SELECT en esas tablas, en auditoría y en envíos');
select pg_temp.ok((select count(*) = 0 from information_schema.column_privileges
                   where grantee = 'authenticated' and table_schema = 'public' and privilege_type <> 'SELECT'
                   and table_name in ('stay', 'payment', 'shift', 'cash_movement', 'payment_void', 'operation', 'audit_log')),
    'tampoco hay permisos de escritura por columna');
select pg_temp.ok((select qual like '%is_owner()%' and qual not like '%is_staff%' and qual not like '%is_member%' from pg_policies where schemaname = 'public' and policyname = 'audit_log_select'),
    'audit_log sigue siendo solo del dueño');
select pg_temp.ok((select qual not like '%is_staff%' from pg_policies where schemaname = 'public' and policyname = 'operation_select'),
    'operation (envíos) no se abre a la supervisora');

-- ───────────────────────── Después: lectura global de la supervisora ─────────────────────────

set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.seen() = 'stay=3 payment=2 shift=1 cash_movement=1 payment_void=1 operation=0 audit_log=0',
    'la supervisora lee todo lo de las 5 tablas, sin envíos ni auditoría: ' || pg_temp.seen());
select pg_temp.ok((select sum(amount_clp) = 900 from public.payment where status = 'CONFIRMED'),
    'la supervisora puede sumar los cobros vigentes del negocio (el anulado no suma)');
select pg_temp.ok((select status = 'OPEN' and opening_float_clp = 10000 from public.shift),
    'la supervisora ve la caja abierta por el empleado');

-- Escrituras directas: todas rechazadas por permisos (no por RLS).
select pg_temp.throws(format('insert into public.%I default values', t),
    'la supervisora no inserta en ' || t, '42501')
  from unnest(array['stay', 'payment', 'shift', 'cash_movement', 'payment_void', 'operation', 'audit_log']) t;
select pg_temp.throws(format('update public.%I set %I = %I', t, c, c),
    'la supervisora no edita ' || t, '42501')
  from (values ('stay', 'id'), ('payment', 'id'), ('shift', 'id'), ('cash_movement', 'id'), ('payment_void', 'id'),
               ('operation', 'id'), ('audit_log', 'row_id')) v(t, c);
select pg_temp.throws(format('delete from public.%I', t),
    'la supervisora no borra en ' || t, '42501')
  from unnest(array['stay', 'payment', 'shift', 'cash_movement', 'payment_void', 'operation', 'audit_log']) t;

-- Lo que ya tenía prohibido sigue prohibido.
update public.profile set role = 'OWNER' where id = :super;
select pg_temp.ok((select role = 'SUPERVISOR' from public.profile where id = :super),
    'la supervisora no se sube a dueño (RLS no deja editar perfiles)');
select pg_temp.throws($$insert into public.authorization_rule (request_type, supervisor_may_decide, updated_by)
                        values ('STAY_VOID', true, auth.uid())$$,
    'la supervisora no se da permisos de decisión', '42501');
select pg_temp.throws($$insert into public.payment_method (name, kind, active, sort_order) values ('PRUEBA X', 'CASH', true, 9)$$,
    'la supervisora no crea métodos de pago', '42501');

-- ───────────────────────── Después: los demás no cambian ─────────────────────────

select pg_temp.login(:superx);
select pg_temp.ok(pg_temp.seen() = 'stay=0 payment=0 shift=0 cash_movement=0 payment_void=0 operation=0 audit_log=0',
    'una supervisora desactivada no ve nada: ' || pg_temp.seen());
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.seen() = 'stay=1 payment=0 shift=0 cash_movement=0 payment_void=0 operation=0 audit_log=0',
    'otro empleado sigue viendo solo el vehículo dentro: ' || pg_temp.seen());
select pg_temp.login(:emp);
select pg_temp.ok(pg_temp.seen() = 'stay=3 payment=2 shift=1 cash_movement=1 payment_void=1 operation=10 audit_log=0',
    'el empleado sigue viendo solo lo suyo (aquí es todo lo enviado), sin auditoría: ' || pg_temp.seen());
select pg_temp.login(:owner);
select pg_temp.ok((select count(*) > 0 from public.audit_log) and (select count(*) = 10 from public.operation)
              and (select count(*) = 3 from public.stay),
    'el dueño sigue viendo todo, auditoría y envíos incluidos');
reset role;

set role anon;
select set_config('request.jwt.claims', '{"role":"anon"}', false);
select pg_temp.throws('select 1 from public.' || t, 'anon sigue sin leer ' || t, '42501')
  from unnest(array['stay', 'payment', 'shift', 'cash_movement', 'payment_void']) t;
reset role;

select format('== %s comprobaciones de la propuesta P14 en verde', current_setting('t.n'));
rollback;
