-- Prueba de la propuesta P18 (../20261028000500_conciliacion_pagos.sql), que va
-- después de P17 (../20261028000400_retiros_y_gastos.sql). La corre
-- supabase/local/validar_propuesta_p18.sh y la CI «Supabase base de datos».
-- Comprueba: el pago y su estado declarado no cambian; «no recibido» crea una sola
-- incidencia ligada al pago; permisos por rol; idempotencia y reintentos; orden de
-- los hechos; atomicidad; y que la incidencia se revisa y resuelve aparte.
-- Datos sintéticos PRUEBA; termina en ROLLBACK.

\set QUIET on
\set ON_ERROR_STOP on
begin;

-- P19 a P22 ya son migraciones (versiones de DEV). Para probar el antes y el después,
-- dentro de esta transacción se revierten las posteriores a lo que prueba este archivo.
\ir ../revertir_p22.sql
\ir ../revertir_p21.sql
\ir ../revertir_p20.sql
\ir ../revertir_p19.sql

-- P17 y P18 ya son migraciones (20261028000400/500, aplicadas en DEV el 28-10).
-- Para seguir probando el antes y el después, dentro de esta transacción se
-- vuelve al estado anterior con la reversión y luego se aplica la propuesta.
\ir ../revertir_p17_p18.sql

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
                           actor uuid, auth text, payload jsonb) returns jsonb language sql as $$
    select jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', cause, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', null, 'authorization', auth, 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792500000000::bigint)
$$;

-- Ingreso y cobro de una estadía, en un lote. kind = CASH o ELECTRONIC.
create function pg_temp.charge(dev uuid, actor uuid, n int, stay uuid, pay uuid, kind text, amount bigint) returns boolean
    language sql as $$
    select bool_and(r ->> 'status' = 'ACCEPTED') from jsonb_array_elements(public.ingest_operations(dev, jsonb_build_array(
        pg_temp.op(('0a180000-0000-4000-8000-' || lpad((n * 2)::text, 12, '0'))::uuid, n * 2, 'STAY_ENTRY_REGISTERED', 'STAY',
            stay, stay, null, dev, actor, 'NOT_REQUIRED',
            jsonb_build_object('stayUuid', stay, 'publicCode', 'PAG' || substr('23456789', n, 1) || 'ABCD', 'plate', 'PAG' || n || '1',
                'plateRaw', 'PAG' || n || '1', 'entryAt', 1792500000000::bigint, 'tariffVersion', 1,
                'tariffSnapshot', 'v=1;name=PRUEBA;mode=PER_BLOCK;price=900;unit=30', 'duplicateReason', null)),
        pg_temp.op(('0a180000-0000-4000-8000-' || lpad((n * 2 + 1)::text, 12, '0'))::uuid, n * 2 + 1, 'PAYMENT_REGISTERED',
            'PAYMENT', pay, stay, ('0a180000-0000-4000-8000-' || lpad((n * 2)::text, 12, '0'))::uuid, dev, actor, 'NOT_REQUIRED',
            jsonb_build_object('paymentUuid', pay, 'stayUuid', stay, 'amountClp', amount,
                'methodName', case kind when 'CASH' then 'Efectivo' else 'Débito' end, 'methodKind', kind,
                'verification', case kind when 'CASH' then 'CASH_RECEIVED' else 'DECLARED_UNVERIFIED' end,
                'reference', null, 'paidAt', 1792501800000::bigint, 'idempotencyKey', 'prueba-p18-' || n))))) r
$$;

grant execute on function pg_temp.op(uuid, int, text, text, uuid, uuid, uuid, uuid, uuid, text, jsonb),
    pg_temp.charge(uuid, uuid, int, uuid, uuid, text, bigint) to authenticated;

\set owner  '''b1800000-0000-4000-8000-000000000001'''
\set super  '''b1800000-0000-4000-8000-000000000002'''
\set emp    '''b1800000-0000-4000-8000-000000000003'''
\set superx '''b1800000-0000-4000-8000-000000000004'''
\set emp2   '''b1800000-0000-4000-8000-000000000005'''
\set nadie  '''b1800000-0000-4000-8000-000000000006'''
\set devE   '''d1800000-0000-4000-8000-00000000000e'''
\set devS   '''d1800000-0000-4000-8000-00000000000f'''
\set stE    '''51800000-0000-4000-8000-000000000001'''
\set stC    '''51800000-0000-4000-8000-000000000002'''
\set stV    '''51800000-0000-4000-8000-000000000003'''
\set stS    '''51800000-0000-4000-8000-000000000004'''
\set stF    '''51800000-0000-4000-8000-000000000005'''
\set payE   '''71800000-0000-4000-8000-000000000001'''
\set payC   '''71800000-0000-4000-8000-000000000002'''
\set payV   '''71800000-0000-4000-8000-000000000003'''
\set payS   '''71800000-0000-4000-8000-000000000004'''
\set payF   '''71800000-0000-4000-8000-000000000005'''
\set rc1    '''4c180000-0000-4000-8000-000000000001'''
\set rc2    '''4c180000-0000-4000-8000-000000000002'''
\set rc3    '''4c180000-0000-4000-8000-000000000003'''
\set rc4    '''4c180000-0000-4000-8000-000000000004'''
\set rc5    '''4c180000-0000-4000-8000-000000000005'''

insert into auth.users (id, email) values
    (:owner, 'dueno.p18@estacionamiento.invalid'),
    (:super, 'supervisora.p18@estacionamiento.invalid'),
    (:emp, 'empleado.p18@estacionamiento.invalid'),
    (:superx, 'supervisora.inactiva.p18@estacionamiento.invalid'),
    (:emp2, 'empleado2.p18@estacionamiento.invalid'),
    (:nadie, 'sin.perfil.p18@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:super, 'PRUEBA Supervisora', 'SUPERVISOR', true),
    (:emp, 'PRUEBA Empleado', 'EMPLOYEE', true),
    (:superx, 'PRUEBA Supervisora inactiva', 'SUPERVISOR', false),
    (:emp2, 'PRUEBA Empleado 2', 'EMPLOYEE', true);

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(public.register_device(:devE, 'PRUEBA Teléfono P18') ->> 'status' = 'REGISTERED', 'el empleado registra su teléfono');
select pg_temp.ok(pg_temp.charge(:devE, :emp, 1, :stE, :payE, 'ELECTRONIC', 2700)
                  and pg_temp.charge(:devE, :emp, 2, :stC, :payC, 'CASH', 900)
                  and pg_temp.charge(:devE, :emp, 3, :stV, :payV, 'ELECTRONIC', 1800)
                  and pg_temp.charge(:devE, :emp, 5, :stF, :payF, 'ELECTRONIC', 900),
    'el empleado cobra con débito y con efectivo');
-- Anula el cobro payV (sin solicitud: CONFLICT, pero el cobro queda anulado).
select pg_temp.ok((public.ingest_operations(:devE, jsonb_build_array(pg_temp.op('0a180000-0000-4000-8000-000000000020', 20,
        'PAYMENT_VOIDED', 'PAYMENT', :payV, :stV, '0a180000-0000-4000-8000-000000000006', :devE, :emp, 'REQUIRED_NOT_REQUESTED',
        jsonb_build_object('paymentUuid', :payV, 'stayUuid', :stV, 'amountClp', 1800, 'voidedAt', 1792505000000::bigint,
                           'reason', 'PRUEBA cobro repetido')))) -> 0 ->> 'status') = 'CONFLICT',
    'el empleado anula un débito (queda anulado, en conflicto)');
select pg_temp.login(:super);
select pg_temp.ok(public.register_device(:devS, 'PRUEBA Teléfono supervisora P18') ->> 'status' = 'REGISTERED'
                  and pg_temp.charge(:devS, :super, 4, :stS, :payS, 'ELECTRONIC', 900),
    'la supervisora cobra un débito en su teléfono');
reset role;

-- ───────────────────────── Se aplican P17 y P18 (solo en esta transacción) ─────────────────────────

select count(*) as incidencias_antes from public.incident \gset
\ir ../20261028000400_retiros_y_gastos.sql
\ir ../20261028000500_conciliacion_pagos.sql

select pg_temp.ok(pg_get_constraintdef(oid) like '%UNAUTHORIZED_CASH_EXPENSE%'
                  and pg_get_constraintdef(oid) like '%ELECTRONIC_PAYMENT_NOT_RECEIVED%'
                  and pg_get_constraintdef(oid) like '%UNAUTHORIZED_SHIFT_CLOSE%',
    'los tipos de incidencia conservan los anteriores y suman ELECTRONIC_PAYMENT_NOT_RECEIVED')
  from pg_constraint where conname = 'incident_type_check';
select pg_temp.ok((select prosecdef and proconfig = array['search_path=""'] from pg_proc
                   where oid = 'public.reconcile_payment(uuid, uuid, text, text)'::regprocedure),
    'reconcile_payment es SECURITY DEFINER con search_path vacío');
select pg_temp.ok(not has_function_privilege('anon', 'public.reconcile_payment(uuid, uuid, text, text)', 'execute')
                  and has_function_privilege('authenticated', 'public.reconcile_payment(uuid, uuid, text, text)', 'execute'),
    'reconcile_payment: anon no, authenticated sí');

-- ───────────────────────── Permisos ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, :payE, 'RECEIVED', 'PRUEBA llegó'),
    'el empleado no concilia', '42501');
select pg_temp.login(:superx);
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, :payE, 'RECEIVED', 'PRUEBA llegó'),
    'una supervisora desactivada no concilia', '42501');
select pg_temp.login(:nadie);
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, :payE, 'RECEIVED', 'PRUEBA llegó'),
    'una cuenta sin perfil no concilia', '42501');
select pg_temp.login(:super);
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, :payS, 'RECEIVED', 'PRUEBA el mío'),
    'nadie concilia un cobro que registró', '42501');

-- ───────────────────────── Validaciones ─────────────────────────

select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, :payE, 'OK', 'PRUEBA'),
    'un resultado desconocido se rechaza', '22023');
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, :payE, 'RECEIVED', '  '),
    'sin nota no se concilia', '22023');
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, '71800000-0000-4000-8000-0000000000ff',
                             'RECEIVED', 'PRUEBA no existe'),
    'un pago inexistente se rechaza', 'P0002');
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, :payC, 'NOT_RECEIVED', 'PRUEBA efectivo'),
    'un cobro en efectivo no se concilia', '23514');
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, :payV, 'NOT_RECEIVED', 'PRUEBA anulado'),
    'un cobro anulado no se concilia', '23514');

-- ───────────────────────── No recibido: incidencia, idempotencia y reintentos ─────────────────────────

select pg_temp.ok((select r ->> 'result' = 'NOT_RECEIVED' and r ->> 'incidentId' is not null and r ->> 'duplicate' = 'false'
                   from (select public.reconcile_payment(:rc1, :payE, 'NOT_RECEIVED', 'PRUEBA no está en la cartola') r) x),
    'la supervisora marca el débito como no recibido');
select pg_temp.ok(public.reconcile_payment(:rc1, :payE, 'NOT_RECEIVED', 'PRUEBA no está en la cartola') ->> 'duplicate' = 'true',
    'repetir la misma llamada (doble clic) devuelve lo guardado');
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc1, :payE, 'RECEIVED', 'PRUEBA otra cosa'),
    'el mismo id con otro resultado se rechaza', '23505');
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc2, :payE, 'NOT_RECEIVED', 'PRUEBA otra vez'),
    'otro «no recibido» del mismo pago se rechaza', '23514');
reset role;
select pg_temp.ok((select count(*) = :incidencias_antes + 1 from public.incident), 'una sola incidencia nueva');
select pg_temp.ok((select type = 'ELECTRONIC_PAYMENT_NOT_RECEIVED' and payment_id = :payE and stay_id = :stE
                          and status = 'OPEN' and reported_by = :super and operation_id is null
                   from public.incident where id = (select incident_id from public.payment_reconciliation where id = :rc1)),
    'la incidencia queda ligada al pago y a su estadía, abierta, a nombre de quien concilió');
select pg_temp.ok((select verification = 'DECLARED_UNVERIFIED' and status = 'CONFIRMED' and amount_clp = 2700
                   from public.payment where id = :payE),
    'el pago conserva su estado declarado y su monto');
select pg_temp.ok((select result = 'ACCEPTED' from public.operation where id = '0a180000-0000-4000-8000-000000000003'),
    'la operación original del cobro sigue igual');

-- ───────────────────────── Revisión y resolución de la incidencia ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((select count(*) = 0 from public.incident where payment_id = :payE),
    'el empleado no ve la incidencia (como las demás)');
select pg_temp.ok((select count(*) = 1 from public.payment_reconciliation where payment_id = :payE),
    'pero sí ve que su cobro se marcó como no recibido');
select pg_temp.throws(format('select public.resolve_incident(%L, %L)',
                             (select incident_id from public.payment_reconciliation where id = :rc1), 'PRUEBA yo'),
    'el empleado no resuelve la incidencia', '42501');
select pg_temp.login(:emp2);
select pg_temp.ok((select count(*) = 0 from public.payment_reconciliation), 'otro empleado no ve conciliaciones ajenas');
select pg_temp.login(:owner);
select pg_temp.ok(public.reconcile_payment(:rc3, :payE, 'RECEIVED', 'PRUEBA llegó al día siguiente') ->> 'result' = 'RECEIVED',
    'el dinero llegó tarde: el dueño lo marca como recibido');
select pg_temp.ok((select status = 'OPEN' from public.incident where payment_id = :payE),
    'marcarlo recibido NO resuelve la incidencia');
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc4, :payE, 'NOT_RECEIVED', 'PRUEBA vuelta atrás'),
    'un pago recibido ya no cambia', '23514');
select pg_temp.ok(public.resolve_incident((select incident_id from public.payment_reconciliation where id = :rc1),
                                          'PRUEBA el banco lo abonó tarde') ->> 'status' = 'RESOLVED',
    'el dueño resuelve la incidencia aparte');
select pg_temp.login(:owner);
select pg_temp.ok(public.reconcile_payment(:rc5, :payS, 'RECEIVED', 'PRUEBA en la cartola') ->> 'incidentId' is null,
    'el dueño concilia el débito de la supervisora como recibido, sin incidencia');

-- ───────────────────────── Atomicidad ─────────────────────────

reset role;
create function public.p18_falla() returns trigger language plpgsql as $$
begin raise exception 'PRUEBA falla al guardar la incidencia'; end $$;
create trigger p18_falla before insert on public.incident for each row execute function public.p18_falla();
set role authenticated;
select pg_temp.login(:super);
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', :rc2, :payF, 'NOT_RECEIVED', 'PRUEBA falla'),
    'si la incidencia no se puede guardar, la llamada falla');
reset role;
select pg_temp.ok((select count(*) = 0 from public.payment_reconciliation where payment_id = :payF),
    'y no queda una conciliación sin su incidencia');
drop trigger p18_falla on public.incident;
drop function public.p18_falla();
set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok(public.reconcile_payment(:rc2, :payF, 'NOT_RECEIVED', 'PRUEBA falla') ->> 'duplicate' = 'false',
    'el reintento con el mismo id funciona una vez arreglado');

-- ───────────────────────── Escritura directa ─────────────────────────

select pg_temp.throws(format('insert into public.payment_reconciliation (id, payment_id, result, note, reconciled_by) values (%L, %L, %L, %L, %L)',
                             :rc4, :payC, 'RECEIVED', 'PRUEBA directo', :super),
    'nadie inserta conciliaciones directo', '42501');
select pg_temp.login(:owner);
select pg_temp.throws('update public.payment_reconciliation set result = ''RECEIVED''', 'ni el dueño cambia una conciliación', '42501');
select pg_temp.throws('delete from public.payment_reconciliation', 'ni el dueño borra una conciliación', '42501');
reset role;
set role service_role;
select pg_temp.throws('update public.payment_reconciliation set note = ''PRUEBA cambiada''', 'service_role tampoco la cambia', '42501');
select pg_temp.throws('delete from public.payment_reconciliation', 'service_role tampoco la borra', '42501');
reset role;
select pg_temp.ok((select count(*) = 4 from public.audit_log where table_name = 'payment_reconciliation'),
    'cada conciliación queda en la auditoría');
select pg_temp.ok((select count(*) = :incidencias_antes + 2 from public.incident), 'dos incidencias de pago no recibido en total');

select format('== %s comprobaciones de la propuesta P18 en verde', current_setting('t.n'));
rollback;
