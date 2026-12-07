-- Datos PRUEBA para la prueba del dinero en el panel (e2e/dinero.mjs): retiros y gastos,
-- cierres de caja y pagos electrónicos. Para el Supabase LOCAL del runner de CI, con las
-- migraciones y P19 ya aplicadas; nunca dev ni producción. Va después de e2e/seed.sql.
-- Todo entra por ingest_operations con la sesión de cada cuenta, como lo manda la app.
--
--   psql "$DB_URL" -v ON_ERROR_STOP=1 -f web/e2e/seed-dinero.sql

\set ON_ERROR_STOP on
begin;

select set_config('t.emp', (select id::text from auth.users where email = 'empleado.panel@example.com'), false);
select set_config('t.sup', (select id::text from auth.users where email = 'supervisora.panel@example.com'), false);
select set_config('t.now', ((extract(epoch from now()) * 1000)::bigint)::text, false);

create function pg_temp.op(dev uuid, seq int, typ text, ent_type text, ent uuid, stay uuid, shift uuid, actor text, payload jsonb)
  returns jsonb language sql as $f$
  select jsonb_build_object('operationId', gen_random_uuid(), 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
      'stayUuid', stay, 'causationOperationId', null, 'deviceId', dev, 'actorUserRef', actor, 'shiftRef', shift,
      'authorization', 'NOT_REQUIRED', 'schemaVersion', 1, 'payload', payload, 'createdAt', current_setting('t.now')::bigint) $f$;
create function pg_temp.ms(ago_min int) returns bigint language sql as $f$
  select current_setting('t.now')::bigint - ago_min * 60000 $f$;
create function pg_temp.entry(dev uuid, seq int, stay uuid, code text, plate text, actor text) returns jsonb language sql as $f$
  select pg_temp.op(dev, seq, 'STAY_ENTRY_REGISTERED', 'STAY', stay, stay, null, actor,
      jsonb_build_object('stayUuid', stay, 'publicCode', code, 'plate', plate, 'plateRaw', plate, 'entryAt', pg_temp.ms(90),
        'tariffVersion', 1, 'tariffSnapshot', 'v=1;name=PRUEBA+General;mode=PER_BLOCK;price=900;unit=30;grace=0;qm=GENERAL',
        'duplicateReason', null)) $f$;
create function pg_temp.debit(dev uuid, seq int, stay uuid, pay uuid, amount bigint, actor text) returns jsonb language sql as $f$
  select pg_temp.op(dev, seq, 'PAYMENT_REGISTERED', 'PAYMENT', pay, stay, null, actor,
      jsonb_build_object('paymentUuid', pay, 'stayUuid', stay, 'amountClp', amount, 'methodName', 'Débito', 'methodKind', 'ELECTRONIC',
        'verification', 'DECLARED_UNVERIFIED', 'reference', null, 'paidAt', pg_temp.ms(30), 'idempotencyKey', 'prueba-dinero-' || pay)) $f$;
create function pg_temp.move(dev uuid, seq int, shift uuid, mov uuid, typ text, amount bigint, reason text, actor text) returns jsonb
  language sql as $f$
  select pg_temp.op(dev, seq, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT', mov, null, shift, actor,
      jsonb_build_object('movementUuid', mov, 'shiftUuid', shift, 'type', typ, 'amountClp', amount, 'reason', reason, 'at', pg_temp.ms(20))) $f$;
create temp table resultado (quien text, r jsonb);
grant all on resultado to authenticated;
grant execute on all functions in schema pg_temp to authenticated;

-- Empleado: una caja abierta con un retiro y un gasto (quedan en revisión), dos cobros con
-- débito y una segunda caja abierta en otro teléfono, que la prueba intentará cerrar.
select set_config('request.jwt.claims', json_build_object('sub', current_setting('t.emp'), 'role', 'authenticated')::text, false);
set local role authenticated;
select public.register_device('de000000-0000-4000-8000-0000000000d1', 'PRUEBA Caja abierta');
select public.register_device('de000000-0000-4000-8000-0000000000d2', 'PRUEBA Caja del empleado');
insert into resultado select 'empleado', x from jsonb_array_elements(public.ingest_operations('de000000-0000-4000-8000-0000000000d1', jsonb_build_array(
  pg_temp.op('de000000-0000-4000-8000-0000000000d1', 1, 'SHIFT_OPENED', 'SHIFT', 'd5000000-0000-4000-8000-0000000000e1', null,
             'd5000000-0000-4000-8000-0000000000e1', current_setting('t.emp'),
             jsonb_build_object('shiftUuid', 'd5000000-0000-4000-8000-0000000000e1', 'openedAt', pg_temp.ms(120), 'openingFloatClp', 10000)),
  pg_temp.move('de000000-0000-4000-8000-0000000000d1', 2, 'd5000000-0000-4000-8000-0000000000e1', 'd3000000-0000-4000-8000-000000000001',
               'WITHDRAWAL', 1500, 'PRUEBA retiro del empleado', current_setting('t.emp')),
  pg_temp.move('de000000-0000-4000-8000-0000000000d1', 3, 'd5000000-0000-4000-8000-0000000000e1', 'd3000000-0000-4000-8000-000000000002',
               'EXPENSE', 800, 'PRUEBA gasto del empleado', current_setting('t.emp')),
  pg_temp.entry('de000000-0000-4000-8000-0000000000d1', 4, 'd2000000-0000-4000-8000-00000000000a', 'DDDA2345', 'PRBN01', current_setting('t.emp')),
  pg_temp.entry('de000000-0000-4000-8000-0000000000d1', 5, 'd2000000-0000-4000-8000-00000000000b', 'DDDB2345', 'PRBR01', current_setting('t.emp')),
  pg_temp.debit('de000000-0000-4000-8000-0000000000d1', 6, 'd2000000-0000-4000-8000-00000000000a', 'd7000000-0000-4000-8000-00000000000a', 2000, current_setting('t.emp')),
  pg_temp.debit('de000000-0000-4000-8000-0000000000d1', 7, 'd2000000-0000-4000-8000-00000000000b', 'd7000000-0000-4000-8000-00000000000b', 1000, current_setting('t.emp'))
))) x;
insert into resultado select 'empleado', x from jsonb_array_elements(public.ingest_operations('de000000-0000-4000-8000-0000000000d2', jsonb_build_array(
  pg_temp.op('de000000-0000-4000-8000-0000000000d2', 1, 'SHIFT_OPENED', 'SHIFT', 'd5000000-0000-4000-8000-0000000000e2', null,
             'd5000000-0000-4000-8000-0000000000e2', current_setting('t.emp'),
             jsonb_build_object('shiftUuid', 'd5000000-0000-4000-8000-0000000000e2', 'openedAt', pg_temp.ms(120), 'openingFloatClp', 3000))
))) x;
reset role;

-- Supervisora: su caja con un retiro propio (autorizado, sin ejecutar) y un débito propio;
-- cierra la caja. La ejecución del retiro la confirma el dueño después, desde el panel.
select set_config('request.jwt.claims', json_build_object('sub', current_setting('t.sup'), 'role', 'authenticated')::text, false);
set local role authenticated;
select public.register_device('de000000-0000-4000-8000-0000000000d3', 'PRUEBA Caja de la supervisora');
insert into resultado select 'supervisora', x from jsonb_array_elements(public.ingest_operations('de000000-0000-4000-8000-0000000000d3', jsonb_build_array(
  pg_temp.op('de000000-0000-4000-8000-0000000000d3', 1, 'SHIFT_OPENED', 'SHIFT', 'd5000000-0000-4000-8000-0000000000e3', null,
             'd5000000-0000-4000-8000-0000000000e3', current_setting('t.sup'),
             jsonb_build_object('shiftUuid', 'd5000000-0000-4000-8000-0000000000e3', 'openedAt', pg_temp.ms(120), 'openingFloatClp', 2000)),
  pg_temp.move('de000000-0000-4000-8000-0000000000d3', 2, 'd5000000-0000-4000-8000-0000000000e3', 'd3000000-0000-4000-8000-000000000003',
               'WITHDRAWAL', 500, 'PRUEBA retiro de la supervisora', current_setting('t.sup')),
  pg_temp.entry('de000000-0000-4000-8000-0000000000d3', 3, 'd2000000-0000-4000-8000-00000000000c', 'DDDC2345', 'PRBS01', current_setting('t.sup')),
  pg_temp.debit('de000000-0000-4000-8000-0000000000d3', 4, 'd2000000-0000-4000-8000-00000000000c', 'd7000000-0000-4000-8000-00000000000c', 1500, current_setting('t.sup')),
  pg_temp.op('de000000-0000-4000-8000-0000000000d3', 5, 'SHIFT_CLOSED', 'SHIFT', 'd5000000-0000-4000-8000-0000000000e3', null,
             'd5000000-0000-4000-8000-0000000000e3', current_setting('t.sup'),
             jsonb_build_object('shiftUuid', 'd5000000-0000-4000-8000-0000000000e3', 'closedAt', pg_temp.ms(10), 'expectedCashClp', 1500,
               'declaredCashClp', 1500, 'differenceClp', 0, 'note', null))
))) x;
reset role;

-- Si algo no quedó como se espera, la prueba no sirve: se corta aquí.
do $$
declare bad text;
begin
    select string_agg(quien || ':' || (r ->> 'status') || '/' || coalesce(r ->> 'note', ''), ', ') into bad
    from resultado
    where not (r ->> 'status' = 'ACCEPTED' or (r ->> 'status' = 'CONFLICT' and r ->> 'note' in ('retiro_sin_permiso', 'gasto_sin_permiso')));
    if bad is not null then
        raise exception 'Semilla del dinero incompleta: %', bad;
    end if;
    if (select count(*) from public.cash_movement_states() where movement_id::text like 'd3000000-%') <> 3
       or (select count(*) from public.shift where id::text like 'd5000000-%') <> 3
       or (select count(*) from public.payment where id::text like 'd7000000-%') <> 3 then
        raise exception 'Semilla del dinero incompleta: faltan filas';
    end if;
end $$;
commit;
