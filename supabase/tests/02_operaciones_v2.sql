-- Pruebas de la migración 20261022000100_operaciones_v2: los seis tipos de
-- operación de la fase 7 (anulación de cobro, turnos, caja y tickets
-- especiales), su idempotencia, la validación de payloads, los conflictos, RLS
-- e inmutabilidad de las tablas nuevas, y que lo v1 sigue igual.
--
-- Igual que 01: se ejecuta con psql como `postgres`, todo dentro de una
-- transacción que termina en ROLLBACK, con datos sintéticos marcados PRUEBA.
--
--   psql "$DB_URL" -v ON_ERROR_STOP=1 -f supabase/tests/02_operaciones_v2.sql
--
-- La primera aserción que falla detiene el script con «FALLA: …».

\set QUIET on
\set ON_ERROR_STOP on
begin;

-- ───────────────────────── Utilidades de prueba ─────────────────────────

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
    perform set_config('request.jwt.claims',
                       json_build_object('sub', uid, 'role', 'authenticated')::text, false);
end $$;

-- Las operaciones se guardan con nombre para poder reenviarlas idénticas
-- (el servidor compara el hash de todo lo recibido).
create temp table t_ops (k text primary key, op jsonb not null);
grant all on t_ops to authenticated, service_role;

-- Operación con la forma de SyncWire.encodeBatch (stayUuid y shiftRef pueden ser null).
create function pg_temp.mk(k text, op_id uuid, seq int, typ text, ent_type text, ent uuid, stay uuid, cause uuid,
                           dev uuid, actor text, auth text, shift_ref text, payload jsonb) returns void language sql as $$
    insert into t_ops (k, op) values (k, jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', cause, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', shift_ref, 'authorization', auth, 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792500000000::bigint))
$$;

-- Envía UNA operación guardada y devuelve su línea de respuesta.
create function pg_temp.send(dev uuid, key text) returns jsonb language sql as $$
    select public.ingest_operations(dev, jsonb_build_array((select op from t_ops where k = key))) -> 0
$$;
create function pg_temp.st(dev uuid, key text) returns text language sql as $$
    select pg_temp.send(dev, key) ->> 'status'
$$;
-- 'STATUS/nota' para comprobar a la vez resultado y motivo.
create function pg_temp.sn(dev uuid, key text) returns text language sql as $$
    select r ->> 'status' || '/' || coalesce(r ->> 'note', '') from pg_temp.send(dev, key) r
$$;

-- ───────────────────────── Datos de prueba ─────────────────────────

\set owner   '''a0000000-0000-4000-8000-000000000001'''
\set super   '''a0000000-0000-4000-8000-000000000002'''
\set emp1    '''a0000000-0000-4000-8000-000000000003'''
\set emp2    '''a0000000-0000-4000-8000-000000000004'''
\set emp3    '''a0000000-0000-4000-8000-000000000007'''
\set dev1    '''d0000000-0000-4000-8000-000000000001'''
\set dev2    '''d0000000-0000-4000-8000-000000000002'''
\set stayA   '''50000000-0000-4000-8000-00000000000a'''
\set stayB   '''50000000-0000-4000-8000-00000000000b'''
\set payA    '''70000000-0000-4000-8000-00000000000a'''
\set payB    '''70000000-0000-4000-8000-00000000000b'''
\set shift1  '''5f000000-0000-4000-8000-000000000001'''
\set shift2  '''5f000000-0000-4000-8000-000000000002'''
\set shift3  '''5f000000-0000-4000-8000-000000000003'''
\set mov1    '''3c000000-0000-4000-8000-000000000001'''
\set mov2    '''3c000000-0000-4000-8000-000000000002'''
\set tick1   '''7e000000-0000-4000-8000-000000000001'''
\set tick2   '''7e000000-0000-4000-8000-000000000002'''

insert into auth.users (id, email) values
    (:owner, 'dueno.prueba@estacionamiento.invalid'),
    (:super, 'supervisora.prueba@estacionamiento.invalid'),
    (:emp1, 'empleado1.prueba@estacionamiento.invalid'),
    (:emp2, 'empleado2.prueba@estacionamiento.invalid'),
    (:emp3, 'empleado3.prueba@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:super, 'PRUEBA Supervisora', 'SUPERVISOR', true),
    (:emp1, 'PRUEBA Empleado 1', 'EMPLOYEE', true),
    (:emp2, 'PRUEBA Empleado 2', 'EMPLOYEE', true),
    (:emp3, 'PRUEBA Empleado 3', 'EMPLOYEE', true);

-- ───────────────────────── 1. Tablas nuevas cerradas a la API ─────────────────────────

set role anon;
select set_config('request.jwt.claims', '{"role":"anon"}', false);
select pg_temp.throws('select 1 from public.' || t, 'anon no puede leer ' || t, '42501')
  from unnest(array['shift', 'cash_movement', 'payment_void', 'special_ticket_issue']) t;
select pg_temp.throws($$insert into public.shift (id, device_id, opened_at, opening_float_clp, open_submitted_by,
    open_operation_id) values (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000001', now(), 0,
    'a0000000-0000-4000-8000-000000000001', gen_random_uuid())$$, 'anon no inserta turnos', '42501');
select pg_temp.throws($$insert into public.cash_movement (id) values (gen_random_uuid())$$,
    'anon no inserta movimientos de caja', '42501');
select pg_temp.throws($$insert into public.payment_void (id) values (gen_random_uuid())$$,
    'anon no inserta anulaciones de cobro', '42501');
select pg_temp.throws($$insert into public.special_ticket_issue (id) values (gen_random_uuid())$$,
    'anon no inserta tickets especiales', '42501');
reset role;

set role authenticated;
select pg_temp.login(:owner);
select pg_temp.throws($$insert into public.shift (id, device_id, opened_at, opening_float_clp, open_submitted_by,
    open_operation_id) values (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000001', now(), 0,
    'a0000000-0000-4000-8000-000000000001', gen_random_uuid())$$, 'ni el dueño inserta turnos directamente', '42501');
select pg_temp.throws($$insert into public.special_ticket_issue (id) values (gen_random_uuid())$$,
    'ni el dueño emite tickets directamente', '42501');
select pg_temp.throws($$update public.shift set opening_float_clp = 0$$, 'nadie edita turnos por la API', '42501');
select pg_temp.throws($$delete from public.cash_movement$$, 'nadie borra movimientos por la API', '42501');
reset role;

-- ───────────────────────── 2. Preparación: teléfonos, estancias y cobros (v1) ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(public.register_device(:dev1, 'PRUEBA Teléfono 1') ->> 'status' = 'REGISTERED', 'empleado 1 registra su teléfono');
select pg_temp.login(:emp2);
select pg_temp.ok(public.register_device(:dev2, 'PRUEBA Teléfono 2') ->> 'status' = 'REGISTERED', 'empleado 2 registra su teléfono');

select pg_temp.login(:emp1);
select pg_temp.mk('entA', '0e000000-0000-4000-8000-000000000001', 1, 'STAY_ENTRY_REGISTERED', 'STAY', :stayA, :stayA, null,
    :dev1, :emp1, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('stayUuid', :stayA, 'publicCode', 'ABCD2345', 'plate', 'PRBA11', 'plateRaw', 'PRBA11',
        'entryAt', 1792500000000::bigint, 'tariffVersion', 1, 'tariffSnapshot', 'v=1;name=PRUEBA', 'duplicateReason', null));
select pg_temp.mk('payA', '0e000000-0000-4000-8000-000000000002', 2, 'PAYMENT_REGISTERED', 'PAYMENT', :payA, :stayA,
    '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('paymentUuid', :payA, 'stayUuid', :stayA, 'amountClp', 1800, 'methodName', 'Efectivo',
        'methodKind', 'CASH', 'verification', 'CASH_RECEIVED', 'reference', null, 'paidAt', 1792503600000::bigint,
        'idempotencyKey', 'prueba-k-a'));
-- Cierre con los campos opcionales nuevos (origen del precio, tipo de vehículo, convenio/ticket):
-- el servidor v2 los tolera y los guarda en operation.payload sin cambiar el comportamiento v1.
select pg_temp.mk('closeA', '0e000000-0000-4000-8000-000000000003', 3, 'STAY_CLOSED', 'STAY', :stayA, :stayA,
    '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('stayUuid', :stayA, 'exitAt', 1792503600000::bigint, 'totalClp', 1800, 'paidClp', 1800,
        'balanceClp', 0, 'chargeBreakdown', '60 min x $30', 'paymentUuid', :payA,
        'pricingSource', 'SPECIAL_TICKET', 'vehicleTypeName', 'PRUEBA Auto', 'type', 'SPECIAL_TICKET',
        'agreementSnapshot', null, 'specialTicketCode', 'BCDE3456'));
select pg_temp.mk('entB', '0e000000-0000-4000-8000-000000000004', 4, 'STAY_ENTRY_REGISTERED', 'STAY', :stayB, :stayB, null,
    :dev1, :emp1, 'NOT_REQUIRED', null,
    jsonb_build_object('stayUuid', :stayB, 'publicCode', 'CDEF4567', 'plate', 'PRBA22', 'plateRaw', 'PRBA22',
        'entryAt', 1792500000000::bigint, 'tariffVersion', 1, 'tariffSnapshot', 'v=1;name=PRUEBA', 'duplicateReason', null));
select pg_temp.mk('payB', '0e000000-0000-4000-8000-000000000005', 5, 'PAYMENT_REGISTERED', 'PAYMENT', :payB, :stayB,
    '0e000000-0000-4000-8000-000000000004', :dev1, :emp1, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('paymentUuid', :payB, 'stayUuid', :stayB, 'amountClp', 900, 'methodName', 'Transferencia',
        'methodKind', 'ELECTRONIC', 'verification', 'DECLARED_UNVERIFIED', 'reference', 'PRUEBA-REF', 'paidAt', 1792503600000::bigint,
        'idempotencyKey', 'prueba-k-b'));

select pg_temp.ok(pg_temp.st(:dev1, 'entA') = 'ACCEPTED' and pg_temp.st(:dev1, 'payA') = 'ACCEPTED'
              and pg_temp.st(:dev1, 'closeA') = 'ACCEPTED', 'v1 sigue igual: entrada, cobro y cierre aceptados');
select pg_temp.ok(pg_temp.st(:dev1, 'entB') = 'ACCEPTED' and pg_temp.st(:dev1, 'payB') = 'ACCEPTED',
    'segunda estancia con cobro electrónico aceptada');
select pg_temp.ok(pg_temp.st(:dev1, 'closeA') = 'DUPLICATE', 'v1: el reenvío del cierre responde DUPLICATE');
reset role;
select pg_temp.ok((select status = 'CLOSED' and total_clp = 1800 from public.stay where id = :stayA),
    'el cierre con campos nuevos se aplica igual que en v1');
select pg_temp.ok((select payload ->> 'pricingSource' = 'SPECIAL_TICKET' and payload ->> 'specialTicketCode' = 'BCDE3456'
                   from public.operation where id = '0e000000-0000-4000-8000-000000000003'),
    'los campos opcionales nuevos quedan guardados en operation.payload');

-- ───────────────────────── 3. SHIFT_OPENED ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.mk('open1', '0e000000-0000-4000-8000-000000000101', 101, 'SHIFT_OPENED', 'SHIFT', :shift1, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('shiftUuid', :shift1, 'openedAt', 1792500000000::bigint, 'openingFloatClp', 10000));
select pg_temp.ok(pg_temp.sn(:dev1, 'open1') = 'ACCEPTED/', 'SHIFT_OPENED aceptado');
select pg_temp.ok(pg_temp.st(:dev1, 'open1') = 'DUPLICATE', 'SHIFT_OPENED reenviado responde DUPLICATE');

-- Mal formadas: quedan REJECTED con el campo culpable en la nota.
select pg_temp.mk('openBad1', '0e000000-0000-4000-8000-000000000102', 102, 'SHIFT_OPENED', 'SHIFT', :shift2, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift2, jsonb_build_object('shiftUuid', :shift2, 'openedAt', 1792500000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'openBad1') = 'REJECTED/openingFloatClp_invalido', 'SHIFT_OPENED sin fondo inicial se rechaza');
select pg_temp.mk('openBad2', '0e000000-0000-4000-8000-000000000103', 103, 'SHIFT_OPENED', 'SHIFT', :shift3, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('shiftUuid', :shift2, 'openedAt', 1792500000000::bigint, 'openingFloatClp', 0));
select pg_temp.ok(pg_temp.sn(:dev1, 'openBad2') = 'REJECTED/shiftUuid_invalido', 'shiftUuid distinto de entityUuid se rechaza');
select pg_temp.mk('openBad3', '0e000000-0000-4000-8000-000000000104', 104, 'SHIFT_OPENED', 'STAY', :shift2, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('shiftUuid', :shift2, 'openedAt', 1792500000000::bigint, 'openingFloatClp', 0));
select pg_temp.ok(pg_temp.sn(:dev1, 'openBad3') = 'REJECTED/entityType_invalido', 'entityType incorrecto se rechaza');
select pg_temp.mk('openBad4', '0e000000-0000-4000-8000-000000000105', 105, 'SHIFT_OPENED', 'SHIFT', :shift2, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('shiftUuid', :shift2, 'openedAt', 1792500000000::bigint, 'openingFloatClp', -1));
select pg_temp.ok(pg_temp.sn(:dev1, 'openBad4') = 'REJECTED/openingFloatClp_invalido', 'fondo inicial negativo se rechaza');
select pg_temp.mk('openBad5', '0e000000-0000-4000-8000-000000000106', 106, 'SHIFT_OPENED', 'SHIFT', :shift2, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('shiftUuid', :shift2, 'openedAt', '1792500000000', 'openingFloatClp', 0));
select pg_temp.ok(pg_temp.sn(:dev1, 'openBad5') = 'REJECTED/openedAt_invalido', 'una fecha como texto se rechaza');
select pg_temp.ok(pg_temp.sn(:dev1, 'openBad1') = 'REJECTED/openingFloatClp_invalido',
    'el reenvío de una rechazada repite REJECTED con la misma nota');
reset role;
select pg_temp.ok((select count(*) from public.shift) = 1
              and (select count(*) from public.operation where type = 'SHIFT_OPENED') = 6,
    'un turno; cada operación guardada una sola vez (aceptada o rechazada)');
select pg_temp.ok((select device_id = :dev1 and opening_float_clp = 10000 and status = 'OPEN' and open_submitted_by = :emp1
                     and opened_by is null from public.shift where id = :shift1),
    'el turno queda abierto, del teléfono 1, enviado por empleado 1 (autor desconocido)');

-- ───────────────────────── 4. CASH_MOVEMENT_REGISTERED ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.mk('mov1', '0e000000-0000-4000-8000-000000000111', 111, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT', :mov1, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('movementUuid', :mov1, 'shiftUuid', :shift1, 'type', 'DEPOSIT', 'amountClp', 5000,
        'reason', 'PRUEBA sencillo', 'at', 1792501000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'mov1') = 'ACCEPTED/', 'ingreso de caja aceptado');
select pg_temp.ok(pg_temp.st(:dev1, 'mov1') = 'DUPLICATE', 'el reenvío del movimiento responde DUPLICATE');
-- El payload también puede llegar como el texto JSON de Room.
select pg_temp.mk('mov2', '0e000000-0000-4000-8000-000000000112', 112, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT', :mov2, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift1,
    to_jsonb(jsonb_build_object('movementUuid', :mov2, 'shiftUuid', :shift1, 'type', 'ADJUSTMENT', 'amountClp', -500,
        'reason', 'PRUEBA ajuste', 'at', 1792502000000::bigint)::text));
select pg_temp.ok(pg_temp.sn(:dev1, 'mov2') = 'ACCEPTED/', 'un ajuste negativo se acepta (payload como texto JSON)');

select pg_temp.mk('movBad1', '0e000000-0000-4000-8000-000000000113', 113, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT',
    '3c000000-0000-4000-8000-000000000003', null, null, :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('movementUuid', '3c000000-0000-4000-8000-000000000003', 'shiftUuid', :shift1, 'type', 'WITHDRAWAL',
        'amountClp', -100, 'reason', 'PRUEBA', 'at', 1792502000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'movBad1') = 'REJECTED/amountClp_invalido', 'un retiro negativo se rechaza');
select pg_temp.mk('movBad2', '0e000000-0000-4000-8000-000000000114', 114, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT',
    '3c000000-0000-4000-8000-000000000004', null, null, :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('movementUuid', '3c000000-0000-4000-8000-000000000004', 'shiftUuid', :shift1, 'type', 'PROPINA',
        'amountClp', 100, 'reason', 'PRUEBA', 'at', 1792502000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'movBad2') = 'REJECTED/type_invalido', 'un tipo de movimiento desconocido se rechaza');
select pg_temp.mk('movBad3', '0e000000-0000-4000-8000-000000000115', 115, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT',
    '3c000000-0000-4000-8000-000000000005', null, null, :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('movementUuid', '3c000000-0000-4000-8000-000000000005', 'shiftUuid', :shift1, 'type', 'DEPOSIT',
        'amountClp', 100, 'reason', '   ', 'at', 1792502000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'movBad3') = 'REJECTED/reason_invalido', 'un movimiento sin motivo se rechaza');
select pg_temp.mk('movUnknown', '0e000000-0000-4000-8000-000000000116', 116, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT',
    '3c000000-0000-4000-8000-000000000006', null, null, :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('movementUuid', '3c000000-0000-4000-8000-000000000006', 'shiftUuid', '5f000000-0000-4000-8000-0000000000ff',
        'type', 'DEPOSIT', 'amountClp', 100, 'reason', 'PRUEBA', 'at', 1792502000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'movUnknown') = 'REJECTED/turno_desconocido', 'un movimiento en un turno desconocido se rechaza');

select pg_temp.login(:emp2);
select pg_temp.mk('movOther', '0e000000-0000-4000-8000-000000000201', 1, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT',
    '3c000000-0000-4000-8000-000000000007', null, null, :dev2, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('movementUuid', '3c000000-0000-4000-8000-000000000007', 'shiftUuid', :shift1,
        'type', 'DEPOSIT', 'amountClp', 100, 'reason', 'PRUEBA', 'at', 1792502000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev2, 'movOther') = 'REJECTED/turno_de_otro_telefono', 'un movimiento en el turno de otro teléfono se rechaza');
reset role;
select pg_temp.ok((select count(*) from public.cash_movement) = 2, 'solo los dos movimientos válidos quedan guardados');

-- ───────────────────────── 5. SHIFT_CLOSED ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
-- esperado = 10000 + 5000 − 500 = 14500; contado 14000; diferencia −500.
select pg_temp.mk('closeBad1', '0e000000-0000-4000-8000-000000000121', 121, 'SHIFT_CLOSED', 'SHIFT', :shift1, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('shiftUuid', :shift1, 'closedAt', 1792510000000::bigint, 'expectedCashClp', 14500,
        'declaredCashClp', 14000, 'differenceClp', 0, 'note', 'PRUEBA'));
select pg_temp.ok(pg_temp.sn(:dev1, 'closeBad1') = 'REJECTED/differenceClp_invalido', 'una diferencia mal calculada se rechaza');
select pg_temp.mk('closeBad2', '0e000000-0000-4000-8000-000000000122', 122, 'SHIFT_CLOSED', 'SHIFT', :shift1, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('shiftUuid', :shift1, 'closedAt', 1792510000000::bigint, 'expectedCashClp', 14500,
        'declaredCashClp', 14000, 'differenceClp', -500, 'note', null));
select pg_temp.ok(pg_temp.sn(:dev1, 'closeBad2') = 'REJECTED/note_invalido', 'con diferencia de caja, sin nota se rechaza');
select pg_temp.mk('closeEarly', '0e000000-0000-4000-8000-000000000123', 123, 'SHIFT_CLOSED', 'SHIFT', :shift1, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('shiftUuid', :shift1, 'closedAt', 1792400000000::bigint, 'expectedCashClp', 14500,
        'declaredCashClp', 14500, 'differenceClp', 0, 'note', null));
select pg_temp.ok(pg_temp.sn(:dev1, 'closeEarly') = 'REJECTED/closedAt_invalido', 'un cierre anterior a la apertura se rechaza');
select pg_temp.mk('closeUnknown', '0e000000-0000-4000-8000-000000000124', 124, 'SHIFT_CLOSED', 'SHIFT',
    '5f000000-0000-4000-8000-0000000000ff', null, null, :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('shiftUuid', '5f000000-0000-4000-8000-0000000000ff', 'closedAt', 1792510000000::bigint,
        'expectedCashClp', 0, 'declaredCashClp', 0, 'differenceClp', 0, 'note', null));
select pg_temp.ok(pg_temp.sn(:dev1, 'closeUnknown') = 'REJECTED/turno_desconocido', 'cerrar un turno desconocido se rechaza');

select pg_temp.login(:emp2);
select pg_temp.mk('closeOther', '0e000000-0000-4000-8000-000000000202', 2, 'SHIFT_CLOSED', 'SHIFT', :shift1, null, null,
    :dev2, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('shiftUuid', :shift1, 'closedAt', 1792510000000::bigint, 'expectedCashClp', 14500,
        'declaredCashClp', 14500, 'differenceClp', 0, 'note', null));
select pg_temp.ok(pg_temp.sn(:dev2, 'closeOther') = 'REJECTED/turno_de_otro_telefono',
    'un turno solo lo cierra el teléfono que lo abrió');

select pg_temp.login(:emp1);
select pg_temp.mk('close1', '0e000000-0000-4000-8000-000000000125', 125, 'SHIFT_CLOSED', 'SHIFT', :shift1, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('shiftUuid', :shift1, 'closedAt', 1792510000000::bigint, 'expectedCashClp', 14500,
        'declaredCashClp', 14000, 'differenceClp', -500, 'note', 'PRUEBA faltan 500',
        -- Arqueo de tarjeta de la app (07-11-2026): claves nuevas que el servidor guarda sin validar.
        'cardExpectedClp', 3000, 'cardDeclaredClp', 3500, 'cardDifferenceClp', 500));
select pg_temp.ok(pg_temp.sn(:dev1, 'close1') = 'CONFLICT/cierre_de_caja_sin_permiso', 'SHIFT_CLOSED del empleado: CONFLICT (P15)');
reset role;
select pg_temp.ok((select payload ->> 'cardDeclaredClp' = '3500' and payload ->> 'cardExpectedClp' = '3000'
                     and payload ->> 'cardDifferenceClp' = '500'
                   from public.operation where id = '0e000000-0000-4000-8000-000000000125'),
    'el arqueo de tarjeta del cierre queda guardado tal cual en operation.payload');
set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(pg_temp.st(:dev1, 'close1') = 'CONFLICT', 'SHIFT_CLOSED reenviado responde el mismo CONFLICT');
select pg_temp.mk('close1b', '0e000000-0000-4000-8000-000000000126', 126, 'SHIFT_CLOSED', 'SHIFT', :shift1, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('shiftUuid', :shift1, 'closedAt', 1792520000000::bigint, 'expectedCashClp', 14500,
        'declaredCashClp', 99999, 'differenceClp', 85499, 'note', 'PRUEBA otro arqueo'));
select pg_temp.ok(pg_temp.sn(:dev1, 'close1b') = 'CONFLICT/turno_ya_cerrado', 'un segundo cierre del turno queda en conflicto');
select pg_temp.mk('movClosed', '0e000000-0000-4000-8000-000000000127', 127, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT',
    '3c000000-0000-4000-8000-000000000008', null, null, :dev1, null, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('movementUuid', '3c000000-0000-4000-8000-000000000008', 'shiftUuid', :shift1,
        'type', 'DEPOSIT', 'amountClp', 100, 'reason', 'PRUEBA tarde', 'at', 1792530000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'movClosed') = 'REJECTED/turno_cerrado', 'un movimiento en un turno cerrado se rechaza');
reset role;
select pg_temp.ok((select status = 'CLOSED' and declared_cash_clp = 14000 and difference_clp = -500
                     and close_note = 'PRUEBA faltan 500' and close_submitted_by = :emp1
                   from public.shift where id = :shift1), 'el turno queda cerrado con el primer arqueo');
select pg_temp.ok((select count(*) from public.cash_movement) = 2, 'el movimiento tardío no se guardó');

-- Abrir un turno con otro abierto en el mismo teléfono: se guarda, en conflicto y con incidencia.
set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.mk('open2', '0e000000-0000-4000-8000-000000000131', 131, 'SHIFT_OPENED', 'SHIFT', :shift2, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('shiftUuid', :shift2, 'openedAt', 1792540000000::bigint, 'openingFloatClp', 0));
select pg_temp.mk('open3', '0e000000-0000-4000-8000-000000000132', 132, 'SHIFT_OPENED', 'SHIFT', :shift3, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift3,
    jsonb_build_object('shiftUuid', :shift3, 'openedAt', 1792550000000::bigint, 'openingFloatClp', 0));
select pg_temp.ok(pg_temp.st(:dev1, 'open2') = 'ACCEPTED', 'tras cerrar, se abre otro turno');
select pg_temp.ok(pg_temp.sn(:dev1, 'open3') = 'CONFLICT/turno_anterior_abierto', 'un turno sobre otro abierto queda en conflicto');
select pg_temp.mk('open3again', '0e000000-0000-4000-8000-000000000133', 133, 'SHIFT_OPENED', 'SHIFT', :shift3, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift3,
    jsonb_build_object('shiftUuid', :shift3, 'openedAt', 1792550000000::bigint, 'openingFloatClp', 0));
select pg_temp.ok(pg_temp.sn(:dev1, 'open3again') = 'REJECTED/turno_ya_existe', 'el mismo turno con otro operationId se rechaza');
reset role;
select pg_temp.ok(exists (select 1 from public.incident where type = 'SHIFT_OVERLAP'
                          and operation_id = '0e000000-0000-4000-8000-000000000132'), 'y abre una incidencia SHIFT_OVERLAP');

-- ───────────────────────── 6. PAYMENT_VOIDED ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.mk('voidShort', '0e000000-0000-4000-8000-000000000141', 141, 'PAYMENT_VOIDED', 'PAYMENT', :payA, :stayA,
    '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'REQUIRED_NOT_REQUESTED', :shift1,
    jsonb_build_object('paymentUuid', :payA, 'stayUuid', :stayA, 'amountClp', 1800, 'voidedAt', 1792505000000::bigint,
        'reason', ' abc  '));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidShort') = 'REJECTED/reason_invalido', 'una anulación con motivo de menos de 5 caracteres se rechaza');
select pg_temp.mk('voidAmount', '0e000000-0000-4000-8000-000000000142', 142, 'PAYMENT_VOIDED', 'PAYMENT', :payA, :stayA,
    '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'REQUIRED_NOT_REQUESTED', :shift1,
    jsonb_build_object('paymentUuid', :payA, 'stayUuid', :stayA, 'amountClp', 1, 'voidedAt', 1792505000000::bigint,
        'reason', 'PRUEBA error de cobro'));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidAmount') = 'REJECTED/amountClp_invalido', 'una anulación con otro importe se rechaza');
select pg_temp.mk('voidStay', '0e000000-0000-4000-8000-000000000143', 143, 'PAYMENT_VOIDED', 'PAYMENT', :payA, :stayB,
    '0e000000-0000-4000-8000-000000000004', :dev1, :emp1, 'REQUIRED_NOT_REQUESTED', :shift1,
    jsonb_build_object('paymentUuid', :payA, 'stayUuid', :stayB, 'amountClp', 1800, 'voidedAt', 1792505000000::bigint,
        'reason', 'PRUEBA error de cobro'));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidStay') = 'REJECTED/stayUuid_invalido', 'una anulación con otra estancia se rechaza');
select pg_temp.mk('voidBadUuid', '0e000000-0000-4000-8000-000000000144', 144, 'PAYMENT_VOIDED', 'PAYMENT', :payA, null,
    null, :dev1, :emp1, 'REQUIRED_NOT_REQUESTED', :shift1,
    jsonb_build_object('paymentUuid', :payA, 'stayUuid', 'no-es-uuid', 'amountClp', 1800, 'voidedAt', 1792505000000::bigint,
        'reason', 'PRUEBA error de cobro'));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidBadUuid') = 'REJECTED/stayUuid_invalido', 'un stayUuid mal formado se rechaza y se guarda');
select pg_temp.mk('voidNoAuth', '0e000000-0000-4000-8000-000000000145', 145, 'PAYMENT_VOIDED', 'PAYMENT', :payA, :stayA,
    '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'NOT_REQUIRED', :shift1,
    jsonb_build_object('paymentUuid', :payA, 'stayUuid', :stayA, 'amountClp', 1800, 'voidedAt', 1792505000000::bigint,
        'reason', 'PRUEBA error de cobro'));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidNoAuth') = 'REJECTED/accion_sensible_no_autorizada',
    'una anulación de cobro que dice no requerir autorización se rechaza');
select pg_temp.mk('voidFakeAuth', '0e000000-0000-4000-8000-000000000146', 146, 'PAYMENT_VOIDED', 'PAYMENT', :payA, :stayA,
    '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'AUTHORIZED', :shift1,
    jsonb_build_object('paymentUuid', :payA, 'stayUuid', :stayA, 'amountClp', 1800, 'voidedAt', 1792505000000::bigint,
        'reason', 'PRUEBA error de cobro'));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidFakeAuth') = 'REJECTED/falta_authorizationRequestId',
    'una anulación «autorizada» sin solicitud en el servidor se rechaza');
select pg_temp.mk('voidMissing', '0e000000-0000-4000-8000-000000000147', 147, 'PAYMENT_VOIDED', 'PAYMENT',
    '70000000-0000-4000-8000-0000000000ff', :stayA, '0e000000-0000-4000-8000-000000000001', :dev1, :emp1,
    'REQUIRED_NOT_REQUESTED', :shift1,
    jsonb_build_object('paymentUuid', '70000000-0000-4000-8000-0000000000ff', 'stayUuid', :stayA, 'amountClp', 1800,
        'voidedAt', 1792505000000::bigint, 'reason', 'PRUEBA error de cobro'));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidMissing') = 'DEFERRED/cobro_aun_no_recibido',
    'anular un cobro que el servidor aún no tiene queda para reintentar');
reset role;
select pg_temp.ok(not exists (select 1 from public.operation where id = '0e000000-0000-4000-8000-000000000147'),
    'y no se guarda nada');
select pg_temp.ok((select status from public.payment where id = :payA) = 'CONFIRMED' and not exists (select 1 from public.payment_void),
    'ninguna anulación rechazada tocó el cobro');

-- Como la app hoy: acción sensible ejecutada sin flujo de autorización.
set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.mk('voidA', '0e000000-0000-4000-8000-000000000148', 148, 'PAYMENT_VOIDED', 'PAYMENT', :payA, :stayA,
    '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'REQUIRED_NOT_REQUESTED', :shift1,
    jsonb_build_object('paymentUuid', :payA, 'stayUuid', :stayA, 'amountClp', 1800, 'voidedAt', 1792505000000::bigint,
        'reason', '  PRUEBA cobro duplicado  '));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidA') = 'CONFLICT/accion_sensible_sin_autorizacion',
    'PAYMENT_VOIDED sin flujo de autorización se registra en conflicto');
select pg_temp.ok(pg_temp.sn(:dev1, 'voidA') = 'CONFLICT/accion_sensible_sin_autorizacion',
    'su reenvío repite el mismo resultado');
select pg_temp.mk('voidA2', '0e000000-0000-4000-8000-000000000149', 149, 'PAYMENT_VOIDED', 'PAYMENT', :payA, :stayA,
    '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'REQUIRED_NOT_REQUESTED', :shift1,
    jsonb_build_object('paymentUuid', :payA, 'stayUuid', :stayA, 'amountClp', 1800, 'voidedAt', 1792506000000::bigint,
        'reason', 'PRUEBA otra vez'));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidA2') = 'CONFLICT/cobro_ya_anulado', 'anular dos veces el mismo cobro queda en conflicto');
-- Mismo operationId con otro contenido.
update t_ops set op = jsonb_set(op, '{payload,reason}', '"PRUEBA contenido distinto"') where k = 'voidA';
select pg_temp.ok(pg_temp.sn(:dev1, 'voidA') = 'REJECTED/operation_id_reutilizado',
    'el mismo operationId con otro contenido se rechaza sin pisar nada');
reset role;
select pg_temp.ok((select status from public.payment where id = :payA) = 'VOIDED', 'el cobro queda anulado');
select pg_temp.ok((select count(*) = 1 and min(reason) = 'PRUEBA cobro duplicado' and min(amount_clp) = 1800
                     and bool_and(submitted_by = :emp1 and user_id = :emp1 and authorization_status = 'REQUIRED_NOT_REQUESTED')
                   from public.payment_void where payment_id = :payA),
    'una sola anulación guardada, con motivo, importe y autor');
select pg_temp.ok((select count(*) from public.incident where type = 'UNAUTHORIZED_PAYMENT_VOID' and payment_id = :payA
                   and stay_id = :stayA) = 1, 'con una incidencia UNAUTHORIZED_PAYMENT_VOID');
select pg_temp.ok((select paid_clp = 1800 and total_clp = 1800 from public.stay where id = :stayA),
    'los importes de la estancia cerrada no cambian (lo vigente se deriva de los cobros)');

-- Con autorización real del servidor, la anulación se acepta.
set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(public.request_authorization('aa000000-0000-4000-8000-000000000001', 'PAYMENT_VOID', null, :payB,
    'PRUEBA transferencia rechazada', '{}', :dev1) ->> 'status' = 'PENDING_AUTHORIZATION', 'el empleado pide anular un cobro');
select pg_temp.login(:owner);
select pg_temp.ok(public.decide_authorization('aa000000-0000-4000-8000-000000000001', 'AUTHORIZED', 'PRUEBA ok')
                  ->> 'status' = 'AUTHORIZED', 'el dueño la autoriza');
select pg_temp.login(:emp1);
select pg_temp.mk('voidB', '0e000000-0000-4000-8000-000000000150', 150, 'PAYMENT_VOIDED', 'PAYMENT', :payB, :stayB,
    '0e000000-0000-4000-8000-000000000004', :dev1, :emp1, 'AUTHORIZED', null,
    jsonb_build_object('paymentUuid', :payB, 'stayUuid', :stayB, 'amountClp', 900, 'voidedAt', 1792505000000::bigint,
        'reason', 'PRUEBA transferencia rechazada', 'authorizationRequestId', 'aa000000-0000-4000-8000-000000000001'));
select pg_temp.ok(pg_temp.sn(:dev1, 'voidB') = 'ACCEPTED/', 'PAYMENT_VOIDED autorizado en el servidor se acepta');
select pg_temp.ok(pg_temp.st(:dev1, 'voidB') = 'DUPLICATE', 'su reenvío responde DUPLICATE');
reset role;
select pg_temp.ok((select status from public.payment where id = :payB) = 'VOIDED'
              and (select count(*) from public.payment_void) = 2, 'segundo cobro anulado; dos anulaciones en total');

-- ───────────────────────── 7. SPECIAL_TICKET_ISSUED ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.mk('tick1', '0e000000-0000-4000-8000-000000000161', 161, 'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET', :tick1, null, null,
    :dev1, null, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('issueUuid', :tick1, 'code', 'BCDE3456', 'name', 'PRUEBA Cortesía', 'mode', 'FLAT_PRICE', 'value', 1000,
        'maxDurationMinutes', 120, 'maxUses', 1, 'validFrom', 1792500000000::bigint, 'validTo', null,
        'issuedAt', 1792500000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'tick1') = 'ACCEPTED/', 'SPECIAL_TICKET_ISSUED aceptado');
select pg_temp.ok(pg_temp.st(:dev1, 'tick1') = 'DUPLICATE', 'su reenvío responde DUPLICATE');

select pg_temp.mk('tickBad1', '0e000000-0000-4000-8000-000000000162', 162, 'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET',
    '7e000000-0000-4000-8000-000000000003', null, null, :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', '7e000000-0000-4000-8000-000000000003', 'code', 'DEFG5678', 'name', 'PRUEBA',
        'mode', 'PERCENT_DISCOUNT', 'value', 20000, 'maxDurationMinutes', null, 'maxUses', null,
        'validFrom', 1792500000000::bigint, 'validTo', null, 'issuedAt', 1792500000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'tickBad1') = 'REJECTED/value_invalido', 'un descuento mayor que 100 % se rechaza');
select pg_temp.mk('tickBad2', '0e000000-0000-4000-8000-000000000163', 163, 'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET',
    '7e000000-0000-4000-8000-000000000004', null, null, :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', '7e000000-0000-4000-8000-000000000004', 'code', 'abc', 'name', 'PRUEBA',
        'mode', 'FREE', 'value', 0, 'maxDurationMinutes', null, 'maxUses', null,
        'validFrom', 1792500000000::bigint, 'validTo', null, 'issuedAt', 1792500000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'tickBad2') = 'REJECTED/code_invalido', 'un código con otro formato se rechaza');
select pg_temp.mk('tickBad3', '0e000000-0000-4000-8000-000000000164', 164, 'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET',
    '7e000000-0000-4000-8000-000000000005', null, null, :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', '7e000000-0000-4000-8000-000000000005', 'code', 'DEFG5678', 'name', 'PRUEBA',
        'mode', 'FREE', 'value', 0, 'maxDurationMinutes', null, 'maxUses', null,
        'validFrom', 1792500000000::bigint, 'validTo', 1792400000000::bigint, 'issuedAt', 1792500000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'tickBad3') = 'REJECTED/validTo_invalido', 'una vigencia que termina antes de empezar se rechaza');
select pg_temp.mk('tickSameCode', '0e000000-0000-4000-8000-000000000165', 165, 'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET',
    '7e000000-0000-4000-8000-000000000006', null, null, :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', '7e000000-0000-4000-8000-000000000006', 'code', 'BCDE3456', 'name', 'PRUEBA',
        'mode', 'FREE', 'value', 0, 'maxDurationMinutes', null, 'maxUses', null,
        'validFrom', 1792500000000::bigint, 'validTo', null, 'issuedAt', 1792500000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'tickSameCode') = 'REJECTED/codigo_de_ticket_repetido',
    'un código de ticket repetido en el mismo teléfono se rechaza');

select pg_temp.login(:emp2);
select pg_temp.mk('tick2', '0e000000-0000-4000-8000-000000000203', 3, 'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET', :tick2, null, null,
    :dev2, null, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', :tick2, 'code', 'BCDE3456', 'name', 'PRUEBA Descuento', 'mode', 'PERCENT_DISCOUNT',
        'value', 5000, 'maxDurationMinutes', null, 'maxUses', null, 'validFrom', 1792500000000::bigint,
        'validTo', 1792600000000::bigint, 'issuedAt', 1792500000000::bigint));
select pg_temp.ok(pg_temp.sn(:dev2, 'tick2') = 'CONFLICT/codigo_de_ticket_repetido_en_otro_registro',
    'el mismo código en otro teléfono se guarda en conflicto');
reset role;
select pg_temp.ok((select count(*) from public.special_ticket_issue) = 2
              and exists (select 1 from public.incident where type = 'DUPLICATE_PUBLIC_CODE'
                          and operation_id = '0e000000-0000-4000-8000-000000000203'),
    'ambos tickets quedan guardados, con una incidencia DUPLICATE_PUBLIC_CODE');
select pg_temp.ok((select mode = 'FLAT_PRICE' and value = 1000 and max_uses = 1 and valid_to is null and status = 'ACTIVE'
                     and issue_submitted_by = :emp1 from public.special_ticket_issue where id = :tick1),
    'la emisión guarda sus condiciones tal como llegaron');

-- ───────────────────────── 8. SPECIAL_TICKET_VOIDED ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.mk('tvShort', '0e000000-0000-4000-8000-000000000171', 171, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET', :tick1, null, null,
    :dev1, null, 'REQUIRED_NOT_REQUESTED', :shift2,
    jsonb_build_object('issueUuid', :tick1, 'voidedAt', 1792505000000::bigint, 'reason', 'no'));
select pg_temp.ok(pg_temp.sn(:dev1, 'tvShort') = 'REJECTED/reason_invalido', 'anular un ticket sin motivo suficiente se rechaza');
select pg_temp.mk('tvUnknown', '0e000000-0000-4000-8000-000000000172', 172, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET',
    '7e000000-0000-4000-8000-0000000000ff', null, null, :dev1, null, 'REQUIRED_NOT_REQUESTED', :shift2,
    jsonb_build_object('issueUuid', '7e000000-0000-4000-8000-0000000000ff', 'voidedAt', 1792505000000::bigint,
        'reason', 'PRUEBA mal emitido'));
select pg_temp.ok(pg_temp.sn(:dev1, 'tvUnknown') = 'REJECTED/ticket_desconocido', 'anular un ticket desconocido se rechaza');
select pg_temp.mk('tvOther', '0e000000-0000-4000-8000-000000000173', 173, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET', :tick2, null, null,
    :dev1, null, 'REQUIRED_NOT_REQUESTED', :shift2,
    jsonb_build_object('issueUuid', :tick2, 'voidedAt', 1792505000000::bigint, 'reason', 'PRUEBA mal emitido'));
select pg_temp.ok(pg_temp.sn(:dev1, 'tvOther') = 'REJECTED/ticket_de_otro_telefono', 'un teléfono no anula tickets de otro');
select pg_temp.mk('tv1', '0e000000-0000-4000-8000-000000000174', 174, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET', :tick1, null, null,
    :dev1, null, 'REQUIRED_NOT_REQUESTED', :shift2,
    jsonb_build_object('issueUuid', :tick1, 'voidedAt', 1792505000000::bigint, 'reason', 'PRUEBA mal emitido'));
select pg_temp.ok(pg_temp.sn(:dev1, 'tv1') = 'CONFLICT/anulacion_de_ticket_solo_del_dueno',
    'SPECIAL_TICKET_VOIDED de un empleado queda en conflicto (solo el dueño anula tickets)');
select pg_temp.ok(pg_temp.sn(:dev1, 'tv1') = 'CONFLICT/anulacion_de_ticket_solo_del_dueno', 'su reenvío repite el resultado');
reset role;
select pg_temp.ok((select status from public.special_ticket_issue where id = :tick1) <> 'VOIDED',
    'la anulación de un empleado no se aplica: el ticket sigue vigente en el servidor');
set role authenticated;
select pg_temp.login(:owner);
select pg_temp.mk('tv1b', '0e000000-0000-4000-8000-000000000175', 175, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET', :tick1, null, null,
    :dev1, :owner, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('issueUuid', :tick1, 'voidedAt', 1792506000000::bigint, 'reason', 'PRUEBA mal emitido'));
select pg_temp.ok(pg_temp.sn(:dev1, 'tv1b') = 'ACCEPTED/', 'la anulación del dueño se acepta');
select pg_temp.mk('tv1c', '0e000000-0000-4000-8000-000000000176', 176, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET', :tick1, null, null,
    :dev1, :owner, 'NOT_REQUIRED', :shift2,
    jsonb_build_object('issueUuid', :tick1, 'voidedAt', 1792507000000::bigint, 'reason', 'PRUEBA otra vez'));
select pg_temp.ok(pg_temp.sn(:dev1, 'tv1c') = 'CONFLICT/ticket_ya_anulado', 'anular dos veces un ticket queda en conflicto');
reset role;
select pg_temp.ok((select status = 'VOIDED' and void_reason = 'PRUEBA mal emitido' and void_submitted_by = :owner
                     and void_operation_id = '0e000000-0000-4000-8000-000000000175'
                   from public.special_ticket_issue where id = :tick1), 'el ticket queda anulado con la anulación del dueño');
select pg_temp.ok(exists (select 1 from public.incident where type = 'UNAUTHORIZED_SPECIAL_TICKET_VOID'
                          and operation_id = '0e000000-0000-4000-8000-000000000174'), 'la del empleado deja una incidencia para revisión');

-- ───────────────────────── 9. Tipos y lotes ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(public.ingest_operations(:dev1, '[{"operationId":"0e000000-0000-4000-8000-000000000199","type":"SHIFT_PAUSED","entityType":"SHIFT","entityUuid":"5f000000-0000-4000-8000-000000000001","deviceId":"d0000000-0000-4000-8000-000000000001","schemaVersion":1,"payload":{},"createdAt":1792500000000}]'::jsonb)
                  -> 0 ->> 'status' = 'REJECTED', 'un tipo desconocido se sigue rechazando');
reset role;
select pg_temp.ok(not exists (select 1 from public.operation where id = '0e000000-0000-4000-8000-000000000199'),
    'y no se guarda');
select pg_temp.ok((select count(*) from public.operation o
                   where o.type in ('SHIFT_OPENED', 'SHIFT_CLOSED', 'CASH_MOVEMENT_REGISTERED')
                     and o.entity_type in ('SHIFT', 'CASH_MOVEMENT') and o.stay_id is null) > 0,
    'las operaciones de turno y caja se guardan sin estancia');

-- ───────────────────────── 10. Qué ve cada rol ─────────────────────────

set role authenticated;
select pg_temp.login(:emp3);
select pg_temp.ok((select count(*) from public.shift) = 0 and (select count(*) from public.cash_movement) = 0
              and (select count(*) from public.payment_void) = 0 and (select count(*) from public.special_ticket_issue) = 0,
    'otro empleado no ve turnos, caja, anulaciones ni tickets ajenos');
select pg_temp.login(:emp2);
select pg_temp.ok((select count(*) from public.shift) = 0 and (select count(*) from public.cash_movement) = 0
              and (select count(*) from public.payment_void) = 0,
    'empleado 2 no ve la caja del teléfono 1');
select pg_temp.ok((select count(*) from public.special_ticket_issue) = 1
              and exists (select 1 from public.special_ticket_issue where id = :tick2), 'empleado 2 solo ve el ticket que él emitió');
select pg_temp.login(:emp1);
select pg_temp.ok((select count(*) from public.shift) = 3 and (select count(*) from public.cash_movement) = 2
              and (select count(*) from public.payment_void) = 2 and (select count(*) from public.special_ticket_issue) = 1,
    'empleado 1 ve lo que él envió');
select pg_temp.login(:super);
-- P14 (20261028000300): la supervisora lee todas las cajas, movimientos y anulaciones; los tickets siguen como antes.
select pg_temp.ok((select count(*) from public.shift) = 3 and (select count(*) from public.cash_movement) = 2
              and (select count(*) from public.payment_void) = 2,
    'la supervisora ve la caja de todos (P14)');
select pg_temp.login(:owner);
select pg_temp.ok((select count(*) from public.shift) = 3 and (select count(*) from public.cash_movement) = 2
              and (select count(*) from public.payment_void) = 2 and (select count(*) from public.special_ticket_issue) = 2,
    'el dueño ve todo');
select pg_temp.ok((select count(*) from public.audit_log where table_name in ('shift', 'cash_movement', 'payment_void',
                   'special_ticket_issue')) >= 9, 'la auditoría registra las tablas nuevas');
reset role;

-- ───────────────────────── 11. Inmutabilidad, también para service_role ─────────────────────────

set role service_role;
select pg_temp.throws($$update public.cash_movement set amount_clp = 1$$, 'un movimiento de caja no se modifica', '42501');
select pg_temp.throws($$update public.payment_void set reason = 'PRUEBA cambiado'$$, 'una anulación de cobro no se modifica', '42501');
select pg_temp.throws($$update public.shift set status = 'OPEN' where id = '5f000000-0000-4000-8000-000000000001'$$,
    'un turno cerrado no se reabre', '42501');
select pg_temp.throws($$update public.shift set opening_float_clp = 777 where id = '5f000000-0000-4000-8000-000000000002'$$,
    'el fondo inicial de un turno no cambia', '42501');
select pg_temp.throws($$update public.special_ticket_issue set status = 'ACTIVE' where id = '7e000000-0000-4000-8000-000000000001'$$,
    'un ticket anulado no se reactiva', '42501');
select pg_temp.throws($$update public.special_ticket_issue set value = 0 where id = '7e000000-0000-4000-8000-000000000002'$$,
    'las condiciones de un ticket emitido no cambian', '42501');
select pg_temp.throws($$update public.payment set status = 'CONFIRMED' where id = '70000000-0000-4000-8000-00000000000a'$$,
    'un cobro anulado no se reactiva', '23514');
select pg_temp.throws($$delete from public.shift$$, 'service_role no borra turnos', '42501');
select pg_temp.throws($$delete from public.payment_void$$, 'service_role no borra anulaciones', '42501');
select pg_temp.throws($$truncate public.special_ticket_issue cascade$$, 'service_role no vacía los tickets', '42501');
reset role;

select format('%s pruebas pasaron', current_setting('t.n')) as resultado;
rollback;
