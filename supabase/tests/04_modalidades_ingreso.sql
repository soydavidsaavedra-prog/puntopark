-- Ingresos con modalidad Camión y Ticket diario (plan B.6 y B.7): el servidor los
-- acepta igual que un ingreso General, guarda `entryMode` en la operación y la
-- instantánea con la modalidad (`qm`) en la estancia, y un reenvío no duplica nada.
-- No hay migración: la modalidad viaja como clave opcional del payload y dentro
-- de la instantánea, que el servidor guarda tal cual.
--
-- Igual que 01: se ejecuta con psql como `postgres`, todo dentro de una
-- transacción que termina en ROLLBACK, con datos sintéticos marcados PRUEBA.
--
--   psql "$DB_URL" -v ON_ERROR_STOP=1 -f supabase/tests/04_modalidades_ingreso.sql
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

create function pg_temp.login(uid uuid) returns void language plpgsql as $$
begin
    perform set_config('request.jwt.claims',
                       json_build_object('sub', uid, 'role', 'authenticated')::text, false);
end $$;

-- Operación con la forma de SyncWire.encodeBatch.
create function pg_temp.op(op_id uuid, seq int, typ text, ent_type text, ent uuid, stay uuid, cause uuid,
                           dev uuid, actor text, payload jsonb) returns jsonb language sql as $$
    select jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', cause, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', null, 'authorization', 'NOT_REQUIRED', 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792500000000::bigint)
$$;

-- Payload de OperationPayloads.stayEntry con la modalidad (TRUCK, DAILY) y la
-- instantánea que escribe TariffSnapshotCodec para las tarifas confirmadas.
create function pg_temp.entry(stay uuid, code text, plate text, mode text, snapshot text) returns jsonb language sql as $$
    select jsonb_build_object('stayUuid', stay, 'publicCode', code, 'plate', plate, 'plateRaw', plate,
        'entryAt', 1792500000000::bigint, 'tariffVersion', 1, 'tariffSnapshot', snapshot,
        'duplicateReason', null, 'entryMode', mode)
$$;

create function pg_temp.statuses(res jsonb) returns text language sql as $$
    select string_agg(e ->> 'status', ',' order by o) from jsonb_array_elements(res) with ordinality as t(e, o)
$$;

-- ───────────────────────── Datos de prueba ─────────────────────────

\set emp1    '''a0000000-0000-4000-8000-000000000003'''
\set dev1    '''d0000000-0000-4000-8000-000000000001'''
\set stayT   '''50000000-0000-4000-8000-0000000000c1'''
\set stayD   '''50000000-0000-4000-8000-0000000000d1'''
\set payD    '''70000000-0000-4000-8000-0000000000d1'''
\set snapT   '''v=1;id=2;ver=1;name=Cami%C3%B3n;mode=PER_BLOCK;price=1500;unit=30;frac=30;grace=0;graceMode=ALWAYS_DEDUCTED;max=;maxWin=;roundStep=1;round=UP;init=0;min=;vt=3;vtName=Cami%C3%B3n;qm=TRUCK'''
\set snapD   '''v=1;id=3;ver=1;name=Ticket+diario;mode=PER_BLOCK;price=4000;unit=1440;frac=1440;grace=0;graceMode=ALWAYS_DEDUCTED;max=;maxWin=;roundStep=1;round=UP;init=0;min=;vt=;vtName=;qm=DAILY'''

insert into auth.users (id, email) values (:emp1, 'empleado1.prueba@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values (:emp1, 'PRUEBA Empleado 1', 'EMPLOYEE', true);

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(public.register_device(:dev1, 'PRUEBA Teléfono 1') ->> 'status' = 'REGISTERED', 'el empleado registra su teléfono');

-- ───────────────────────── 1. Ingresos con modalidad ─────────────────────────

create temp table t_batch as select jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-0000000000c1', 1, 'STAY_ENTRY_REGISTERED', 'STAY', :stayT, :stayT, null,
               :dev1, :emp1, pg_temp.entry(:stayT, 'CDEFGHJK', 'PRBC01', 'TRUCK', :snapT)),
    pg_temp.op('0e000000-0000-4000-8000-0000000000d1', 2, 'STAY_ENTRY_REGISTERED', 'STAY', :stayD, :stayD, null,
               :dev1, :emp1, pg_temp.entry(:stayD, 'DEFGHJKL', 'PRBD01', 'DAILY', :snapD))) as ops;

select pg_temp.ok(pg_temp.statuses(public.ingest_operations(:dev1, (select ops from t_batch))) = 'ACCEPTED,ACCEPTED',
    'los ingresos Camión y Ticket diario se aceptan');
reset role;

select pg_temp.ok((select status = 'ACTIVE' and tariff_snapshot = :snapT from public.stay where id = :stayT),
    'la estancia de Camión guarda su instantánea completa, con qm=TRUCK');
select pg_temp.ok((select status = 'ACTIVE' and tariff_snapshot = :snapD from public.stay where id = :stayD),
    'la estancia de Ticket diario guarda su instantánea completa, con qm=DAILY');
select pg_temp.ok((select payload ->> 'entryMode' from public.operation where id = '0e000000-0000-4000-8000-0000000000c1') = 'TRUCK',
    'la operación de Camión conserva entryMode=TRUCK');
select pg_temp.ok((select payload ->> 'entryMode' from public.operation where id = '0e000000-0000-4000-8000-0000000000d1') = 'DAILY',
    'la operación de Ticket diario conserva entryMode=DAILY');

-- ───────────────────────── 2. Reenvío ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(pg_temp.statuses(public.ingest_operations(:dev1, (select ops from t_batch))) = 'DUPLICATE,DUPLICATE',
    'reenviar los mismos ingresos responde DUPLICATE');
reset role;
select pg_temp.ok((select count(*) from public.stay where id in (:stayT, :stayD)) = 2
              and (select count(*) from public.operation) = 2, 'el reenvío no duplica estancias ni operaciones');

-- ───────────────────────── 3. Cobro y salida del Ticket diario ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(pg_temp.statuses(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-0000000000d2', 3, 'PAYMENT_REGISTERED', 'PAYMENT', :payD, :stayD,
               '0e000000-0000-4000-8000-0000000000d1', :dev1, :emp1,
               jsonb_build_object('paymentUuid', :payD, 'stayUuid', :stayD, 'amountClp', 4000, 'methodName', 'Efectivo',
                   'methodKind', 'CASH', 'verification', 'CASH_RECEIVED', 'reference', null,
                   'paidAt', 1792503600000::bigint, 'idempotencyKey', 'k-diario')),
    pg_temp.op('0e000000-0000-4000-8000-0000000000d3', 4, 'STAY_CLOSED', 'STAY', :stayD, :stayD,
               '0e000000-0000-4000-8000-0000000000d1', :dev1, :emp1,
               jsonb_build_object('stayUuid', :stayD, 'exitAt', 1792503600000::bigint, 'totalClp', 4000,
                   'paidClp', 4000, 'balanceClp', 0, 'chargeBreakdown', 'Ticket diario: primeras 24 h $4.000',
                   'paymentUuid', :payD))))) = 'ACCEPTED,ACCEPTED',
    'el cobro y la salida del Ticket diario se aceptan');
reset role;
select pg_temp.ok((select status = 'CLOSED' and total_clp = 4000 and paid_clp = 4000 and tariff_snapshot = :snapD
                   from public.stay where id = :stayD),
    'la estancia diaria queda cerrada con $4.000 y su instantánea intacta');
select pg_temp.ok((select status = 'ACTIVE' from public.stay where id = :stayT), 'la de Camión sigue dentro');

select 'Modalidades de ingreso: ' || current_setting('t.n') || ' pruebas en verde' as resultado;
rollback;
