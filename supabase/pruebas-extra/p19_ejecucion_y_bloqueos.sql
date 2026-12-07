-- Prueba de la propuesta P19 (../20261028000600_ejecucion_y_bloqueos.sql), que va después
-- de P17 y P18 (ya migraciones). La corre supabase/local/validar_propuesta_p19.sh y la CI
-- «Supabase base de datos». Comprueba el antes (un segundo cobro del pago investigado se
-- acepta; repetir una resolución falla; la supervisora resuelve lo suyo) y el
-- después: estados pendiente, aprobado, rechazado y ejecutado; aprobar no ejecuta, tampoco
-- para lo que registra el personal; resolver no aprueba ni habilita cobros; reintentos;
-- permisos por rol; arqueo con lo confirmado aparte de lo pendiente y lo rechazado, ahora y
-- al cierre; bloqueo de cobros con un pago no recibido, nuevo intento solo habilitado y
-- nunca si el pago se recibió; estado para el teléfono. Datos sintéticos PRUEBA; termina en
-- ROLLBACK.

\set QUIET on
\set ON_ERROR_STOP on
begin;

-- P19 a P22 ya son migraciones (versiones de DEV). Para probar el antes y el después,
-- dentro de esta transacción se revierten las posteriores a lo que prueba este archivo.
\ir ../revertir_p22.sql
\ir ../revertir_p21.sql
\ir ../revertir_p20.sql
\ir ../revertir_p19.sql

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

-- Una operación por lote; devuelve la respuesta del servidor para esa operación.
create function pg_temp.send(dev uuid, op_id uuid, seq int, typ text, ent_type text, ent uuid, stay uuid, cause uuid,
                             actor uuid, shift uuid, auth text, payload jsonb) returns jsonb language sql as $$
    select public.ingest_operations(dev, jsonb_build_array(jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', cause, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', shift, 'authorization', auth, 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792500000000::bigint))) -> 0
$$;

create function pg_temp.entry(dev uuid, actor uuid, n int, stay uuid) returns text language sql as $$
    select pg_temp.send(dev, ('0e190000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid, n, 'STAY_ENTRY_REGISTERED', 'STAY',
        stay, stay, null, actor, null, 'NOT_REQUIRED',
        jsonb_build_object('stayUuid', stay, 'publicCode', 'NRC' || substr('23456789', n % 8 + 1, 1) || substr('ABCDEFGH', n % 7 + 1, 1) || 'XYZ',
            'plate', 'NRC' || n || '9', 'plateRaw', 'NRC' || n || '9', 'entryAt', 1792500000000::bigint, 'tariffVersion', 1,
            'tariffSnapshot', 'v=1;name=PRUEBA;mode=PER_BLOCK;price=900;unit=30', 'duplicateReason', null)) ->> 'status'
$$;

-- Cobro de una estadía ya recibida; kind = CASH o ELECTRONIC.
create function pg_temp.pay(dev uuid, actor uuid, op_id uuid, seq int, stay uuid, pay uuid, kind text, amount bigint,
                            shift uuid default null) returns jsonb language sql as $$
    select pg_temp.send(dev, op_id, seq, 'PAYMENT_REGISTERED', 'PAYMENT', pay, stay, null, actor, shift, 'NOT_REQUIRED',
        jsonb_build_object('paymentUuid', pay, 'stayUuid', stay, 'amountClp', amount,
            'methodName', case kind when 'CASH' then 'Efectivo' else 'Débito' end, 'methodKind', kind,
            'verification', case kind when 'CASH' then 'CASH_RECEIVED' else 'DECLARED_UNVERIFIED' end,
            'reference', null, 'paidAt', 1792501800000::bigint, 'idempotencyKey', 'prueba-p19-' || pay))
$$;

create function pg_temp.void(dev uuid, actor uuid, op_id uuid, seq int, stay uuid, pay uuid, amount bigint) returns jsonb
    language sql as $$
    select pg_temp.send(dev, op_id, seq, 'PAYMENT_VOIDED', 'PAYMENT', pay, stay, null, actor, null, 'REQUIRED_NOT_REQUESTED',
        jsonb_build_object('paymentUuid', pay, 'stayUuid', stay, 'amountClp', amount, 'voidedAt', 1792505000000::bigint,
                           'reason', 'PRUEBA anulación'))
$$;

create function pg_temp.open_shift(dev uuid, actor uuid, op_id uuid, seq int, shift uuid, opening bigint) returns text
    language sql as $$
    select pg_temp.send(dev, op_id, seq, 'SHIFT_OPENED', 'SHIFT', shift, null, null, actor, shift, 'NOT_REQUIRED',
        jsonb_build_object('shiftUuid', shift, 'openedAt', 1792500000000::bigint, 'openingFloatClp', opening)) ->> 'status'
$$;

create function pg_temp.close_shift(dev uuid, actor uuid, op_id uuid, seq int, shift uuid, expected bigint, declared bigint,
                                   note text) returns text language sql as $$
    select pg_temp.send(dev, op_id, seq, 'SHIFT_CLOSED', 'SHIFT', shift, null, null, actor, shift, 'NOT_REQUIRED',
        jsonb_build_object('shiftUuid', shift, 'closedAt', 1792510000000::bigint, 'expectedCashClp', expected,
            'declaredCashClp', declared, 'differenceClp', declared - expected, 'note', note, 'role', 'SUPERVISOR')) ->> 'status'
$$;

create function pg_temp.mv(dev uuid, actor uuid, op_id uuid, seq int, shift uuid, mov uuid, typ text, amount bigint)
    returns jsonb language sql as $$
    select pg_temp.send(dev, op_id, seq, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT', mov, null, null, actor, shift,
        'NOT_REQUIRED', jsonb_build_object('movementUuid', mov, 'shiftUuid', shift, 'type', typ, 'amountClp', amount,
                                           'reason', 'PRUEBA P19 ' || typ, 'at', 1792501000000::bigint))
$$;

-- plpgsql: se resuelve al llamarla, después de aplicar P19.
create function pg_temp.state(mov uuid) returns text language plpgsql as $$
begin
    return (select s.state from public.cash_movement_states() s where s.movement_id = mov);
end $$;

grant execute on function pg_temp.send(uuid, uuid, int, text, text, uuid, uuid, uuid, uuid, uuid, text, jsonb),
    pg_temp.entry(uuid, uuid, int, uuid), pg_temp.pay(uuid, uuid, uuid, int, uuid, uuid, text, bigint, uuid),
    pg_temp.void(uuid, uuid, uuid, int, uuid, uuid, bigint), pg_temp.open_shift(uuid, uuid, uuid, int, uuid, bigint),
    pg_temp.close_shift(uuid, uuid, uuid, int, uuid, bigint, bigint, text),
    pg_temp.mv(uuid, uuid, uuid, int, uuid, uuid, text, bigint), pg_temp.state(uuid) to authenticated;

\set owner  '''b1900000-0000-4000-8000-000000000001'''
\set super  '''b1900000-0000-4000-8000-000000000002'''
\set emp    '''b1900000-0000-4000-8000-000000000003'''
\set superx '''b1900000-0000-4000-8000-000000000004'''
\set emp2   '''b1900000-0000-4000-8000-000000000005'''
\set devE   '''d1900000-0000-4000-8000-00000000000e'''
\set devS   '''d1900000-0000-4000-8000-00000000000f'''
\set devF   '''d1900000-0000-4000-8000-000000000010'''
\set shE    '''5f190000-0000-4000-8000-0000000000e1'''
\set shS    '''5f190000-0000-4000-8000-0000000000e2'''
\set shF    '''5f190000-0000-4000-8000-0000000000e3'''
\set mW1    '''3c190000-0000-4000-8000-000000000001'''
\set mX1    '''3c190000-0000-4000-8000-000000000002'''
\set mW2    '''3c190000-0000-4000-8000-000000000003'''
\set mX2    '''3c190000-0000-4000-8000-000000000004'''
\set mD1    '''3c190000-0000-4000-8000-000000000005'''
\set mA1    '''3c190000-0000-4000-8000-000000000006'''
\set mWS    '''3c190000-0000-4000-8000-000000000007'''
\set mWF    '''3c190000-0000-4000-8000-000000000008'''
\set oW1    '''0c190000-0000-4000-8000-000000000001'''
\set oX1    '''0c190000-0000-4000-8000-000000000002'''
\set oW2    '''0c190000-0000-4000-8000-000000000003'''
\set oX2    '''0c190000-0000-4000-8000-000000000004'''
\set stE    '''51900000-0000-4000-8000-000000000001'''
\set stK    '''51900000-0000-4000-8000-000000000002'''
\set stS    '''51900000-0000-4000-8000-000000000003'''
\set payE   '''71900000-0000-4000-8000-000000000001'''
\set payK   '''71900000-0000-4000-8000-000000000002'''
\set payS   '''71900000-0000-4000-8000-000000000003'''
\set payE2  '''71900000-0000-4000-8000-000000000004'''
\set payE3  '''71900000-0000-4000-8000-000000000005'''
\set payE4  '''71900000-0000-4000-8000-000000000006'''
\set oPayE  '''0b190000-0000-4000-8000-000000000001'''
\set oPayE2 '''0b190000-0000-4000-8000-000000000004'''
\set rv1    '''a1900000-0000-4000-8000-000000000001'''
\set rv2    '''a1900000-0000-4000-8000-000000000002'''
\set rv3    '''a1900000-0000-4000-8000-000000000003'''
\set rv4    '''a1900000-0000-4000-8000-000000000004'''
\set ex1    '''e1900000-0000-4000-8000-000000000001'''
\set ex2    '''e1900000-0000-4000-8000-000000000002'''
\set ex3    '''e1900000-0000-4000-8000-000000000003'''
\set rc1    '''4c190000-0000-4000-8000-000000000001'''
\set rc2    '''4c190000-0000-4000-8000-000000000002'''
\set rc3    '''4c190000-0000-4000-8000-000000000003'''
\set ex3    '''e1900000-0000-4000-8000-000000000004'''
\set ex4    '''e1900000-0000-4000-8000-000000000005'''
\set ra1    '''a2900000-0000-4000-8000-000000000001'''
\set devO   '''d1900000-0000-4000-8000-000000000011'''
\set shO    '''5f190000-0000-4000-8000-0000000000e4'''
\set mWO    '''3c190000-0000-4000-8000-000000000009'''
\set payS2  '''71900000-0000-4000-8000-000000000008'''
\set payS3  '''71900000-0000-4000-8000-000000000009'''

insert into auth.users (id, email) values
    (:owner, 'dueno.p19@estacionamiento.invalid'),
    (:super, 'supervisora.p19@estacionamiento.invalid'),
    (:emp, 'empleado.p19@estacionamiento.invalid'),
    (:superx, 'supervisora.inactiva.p19@estacionamiento.invalid'),
    (:emp2, 'empleado2.p19@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:super, 'PRUEBA Supervisora', 'SUPERVISOR', true),
    (:emp, 'PRUEBA Empleado', 'EMPLOYEE', true),
    (:superx, 'PRUEBA Supervisora inactiva', 'SUPERVISOR', false),
    (:emp2, 'PRUEBA Empleado 2', 'EMPLOYEE', true);

-- ───────────────────────── Datos (con P17 y P18) ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select public.register_device(:devE, 'PRUEBA Teléfono P19');
select pg_temp.ok(pg_temp.open_shift(:devE, :emp, '0d190000-0000-4000-8000-000000000001', 1, :shE, 10000) = 'ACCEPTED'
                  and pg_temp.entry(:devE, :emp, 2, :stE) = 'ACCEPTED'
                  and pg_temp.entry(:devE, :emp, 3, :stK) = 'ACCEPTED',
    'el empleado abre caja y registra dos ingresos');
select pg_temp.ok((pg_temp.pay(:devE, :emp, :oPayE, 4, :stE, :payE, 'ELECTRONIC', 2700, :shE) ->> 'status') = 'ACCEPTED'
                  and (pg_temp.pay(:devE, :emp, '0b190000-0000-4000-8000-000000000002', 5, :stK, :payK, 'CASH', 900, :shE) ->> 'status') = 'ACCEPTED',
    'cobra un débito y un efectivo en su caja');
select pg_temp.ok((pg_temp.mv(:devE, :emp, :oW1, 6, :shE, :mW1, 'WITHDRAWAL', 500) ->> 'status') = 'CONFLICT'
                  and (pg_temp.mv(:devE, :emp, :oX1, 7, :shE, :mX1, 'EXPENSE', 300) ->> 'status') = 'CONFLICT'
                  and (pg_temp.mv(:devE, :emp, :oW2, 8, :shE, :mW2, 'WITHDRAWAL', 700) ->> 'status') = 'CONFLICT'
                  and (pg_temp.mv(:devE, :emp, :oX2, 9, :shE, :mX2, 'EXPENSE', 200) ->> 'status') = 'CONFLICT'
                  and (pg_temp.mv(:devE, :emp, '0c190000-0000-4000-8000-000000000005', 10, :shE, :mD1, 'DEPOSIT', 100) ->> 'status') = 'ACCEPTED'
                  and (pg_temp.mv(:devE, :emp, '0c190000-0000-4000-8000-000000000006', 11, :shE, :mA1, 'ADJUSTMENT', -50) ->> 'status') = 'ACCEPTED',
    'dos retiros y dos gastos del empleado quedan en revisión; ingreso y ajuste se aceptan');

select pg_temp.login(:super);
select public.register_device(:devS, 'PRUEBA Teléfono supervisora P19');
select pg_temp.ok(pg_temp.open_shift(:devS, :super, '0d190000-0000-4000-8000-000000000002', 1, :shS, 1000) = 'ACCEPTED'
                  and (pg_temp.mv(:devS, :super, '0c190000-0000-4000-8000-000000000007', 2, :shS, :mWS, 'WITHDRAWAL', 400) ->> 'status') = 'ACCEPTED'
                  and pg_temp.entry(:devS, :super, 7, :stS) = 'ACCEPTED'
                  and (pg_temp.pay(:devS, :super, '0b190000-0000-4000-8000-000000000003', 4, :stS, :payS, 'ELECTRONIC', 900) ->> 'status') = 'ACCEPTED',
    'la supervisora retira de su caja (aceptado) y cobra un débito');

select pg_temp.login(:emp2);
select public.register_device(:devF, 'PRUEBA Teléfono empleado 2 P19');
select pg_temp.ok(pg_temp.open_shift(:devF, :emp2, '0d190000-0000-4000-8000-000000000003', 1, :shF, 0) = 'ACCEPTED'
                  and (pg_temp.mv(:devF, :emp2, '0c190000-0000-4000-8000-000000000008', 2, :shF, :mWF, 'WITHDRAWAL', 150) ->> 'status') = 'CONFLICT',
    'el empleado 2 retira: en revisión');

-- El dueño marca el débito del empleado como no recibido: abre la incidencia de P18.
select pg_temp.login(:owner);
select public.reconcile_payment(:rc1, :payE, 'NOT_RECEIVED', 'PRUEBA cartola sin abono');
reset role;
select id as inc_nr from public.incident where payment_id = :payE and type = 'ELECTRONIC_PAYMENT_NOT_RECEIVED' \gset

-- ───────────────────────── Antes de P19 (se deshace) ─────────────────────────

savepoint antes;
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((pg_temp.pay(:devE, :emp, :oPayE2, 12, :stE, :payE2, 'ELECTRONIC', 2700) ->> 'status') = 'ACCEPTED',
    'ANTES: un segundo cobro del pago investigado, desde el mismo teléfono, se acepta');
select pg_temp.login(:super);
select public.resolve_incident(:'inc_nr', 'PRUEBA primera resolución');
select pg_temp.throws(format('select public.resolve_incident(%L, %L)', :'inc_nr', 'PRUEBA primera resolución'),
    'ANTES: repetir la misma resolución (doble clic) falla en vez de devolver lo guardado', '23514');
select pg_temp.login(:owner);
select public.reconcile_payment('4c190000-0000-4000-8000-000000000009', :payS, 'NOT_RECEIVED', 'PRUEBA antes');
select pg_temp.login(:super);
select pg_temp.ok((public.resolve_incident((select id from public.incident where payment_id = :payS), 'PRUEBA la cierro yo')
                   ->> 'status') = 'RESOLVED',
    'ANTES: la supervisora resuelve la incidencia sobre su propio cobro');
reset role;
select current_setting('t.n') as n_antes \gset
rollback to savepoint antes;
select set_config('t.n', :'n_antes', false);

-- ───────────────────────── Se aplica P19 (solo en esta transacción) ─────────────────────────

select count(*) as incidencias_antes from public.incident \gset
select count(*) as pagos_antes from public.payment \gset
\ir ../../migrations/20261028040000_ejecucion_y_bloqueos.sql

select pg_temp.ok((select count(*) from public.incident) = :incidencias_antes
                  and (select count(*) from public.payment) = :pagos_antes,
    'aplicar P19 no cambia incidencias ni pagos');
select pg_temp.ok(
    (select bool_and(p.prosecdef and p.proconfig = array['search_path=""'])
     from pg_proc p join pg_namespace n on n.oid = p.pronamespace
     where (n.nspname, p.proname) in (('public', 'confirm_cash_movement_execution'), ('public', 'cash_movement_states'),
                                      ('public', 'authorize_payment_retry'),
                                      ('public', 'shift_cash_summary'), ('public', 'my_operation_reviews'),
                                      ('public', 'resolve_incident'), ('app', 'cash_movement_state_rows'),
                                      ('app', 'charge_block'), ('app', 'incident_involves'))),
    'las funciones nuevas son SECURITY DEFINER con search_path vacío');
select pg_temp.ok(
    not has_function_privilege('anon', 'public.confirm_cash_movement_execution(uuid, uuid, text)', 'execute')
    and not has_function_privilege('anon', 'public.cash_movement_states(uuid[])', 'execute')
    and not has_function_privilege('anon', 'public.shift_cash_summary(uuid[])', 'execute')
    and not has_function_privilege('anon', 'public.authorize_payment_retry(uuid, uuid, text)', 'execute')
    and not has_function_privilege('authenticated', 'app.charge_block(uuid)', 'execute')
    and has_function_privilege('authenticated', 'public.authorize_payment_retry(uuid, uuid, text)', 'execute')
    and not has_function_privilege('authenticated', 'app.cash_movement_state_rows()', 'execute')
    and has_function_privilege('authenticated', 'public.confirm_cash_movement_execution(uuid, uuid, text)', 'execute')
    and has_function_privilege('authenticated', 'public.my_operation_reviews(uuid[])', 'execute'),
    'permisos de ejecución: anon no, authenticated sí; la regla interna no se llama directo');

-- ───────────────────────── Estados de los movimientos ─────────────────────────

set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.state(:mW1) = 'PENDING_REVIEW' and pg_temp.state(:mX1) = 'PENDING_REVIEW'
                  and pg_temp.state(:mD1) = 'CONFIRMED' and pg_temp.state(:mA1) = 'CONFIRMED'
                  and pg_temp.state(:mWS) = 'APPROVED_PENDING_EXECUTION',
    'en revisión: retiros y gastos del empleado; confirmados: ingreso y ajuste; el retiro de la supervisora está autorizado pero sin ejecución');

-- Aprobar no ejecuta.
select public.review_cash_movement(:rv1, :mW1, 'APPROVED', 'PRUEBA retiro para banco');
select pg_temp.ok(pg_temp.state(:mW1) = 'APPROVED_PENDING_EXECUTION'
                  and not exists (select 1 from public.cash_movement_execution where movement_id = :mW1),
    'aprobar NO ejecuta: el retiro queda aprobado, pendiente de ejecución');

-- Rechazo con motivo: se conserva con importe y motivo.
select pg_temp.throws($$select public.review_cash_movement('a1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-000000000002', 'REJECTED', ' ')$$,
    'no se rechaza sin motivo', '22023');
select pg_temp.login(:owner);
select public.review_cash_movement(:rv2, :mX1, 'REJECTED', 'PRUEBA gasto sin boleta');
select pg_temp.ok((select state = 'REJECTED' and amount_clp = 300 and review_note = 'PRUEBA gasto sin boleta'
                   from public.cash_movement_states() where movement_id = :mX1),
    'el gasto rechazado se conserva con su importe y su motivo');

-- Ejecución: solo de lo aprobado, por personal, no lo propio, idempotente.
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-000000000002', 'PRUEBA salió')$$,
    'un gasto rechazado no se ejecuta', '23514');
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-000000000004', 'PRUEBA salió')$$,
    'un gasto sin revisar no se ejecuta', '23514');
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-000000000005', 'PRUEBA salió')$$,
    'un ingreso no se ejecuta', '23514');
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-000000000001', 'x')$$,
    'sin nota no se confirma', '22023');
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-0000000000ff', 'PRUEBA salió')$$,
    'un movimiento inexistente se rechaza', 'P0002');

select pg_temp.login(:super);
select public.review_cash_movement(:rv3, :mW2, 'APPROVED', 'PRUEBA retiro para cambio');
select pg_temp.login(:owner);
select pg_temp.ok((public.confirm_cash_movement_execution(:ex1, :mW2, 'PRUEBA comprobante de depósito') ->> 'duplicate') = 'false',
    'el dueño confirma la ejecución del retiro aprobado');
select pg_temp.ok((public.confirm_cash_movement_execution(:ex1, :mW2, 'PRUEBA comprobante de depósito') ->> 'duplicate') = 'true'
                  and (select count(*) from public.cash_movement_execution where movement_id = :mW2) = 1,
    'repetir la misma confirmación (doble clic) devuelve lo guardado, sin duplicar');
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000001', '3c190000-0000-4000-8000-000000000001', 'PRUEBA otra')$$,
    'el mismo id para otro movimiento se rechaza', '23505');
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000008', '3c190000-0000-4000-8000-000000000003', 'PRUEBA otra vez')$$,
    'una segunda ejecución del mismo retiro se rechaza', '23514');
select pg_temp.ok(pg_temp.state(:mW2) = 'CONFIRMED', 'aprobado y ejecutado: confirmado');
select pg_temp.login(:super);
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-000000000007', 'PRUEBA lo saqué yo')$$,
    'la supervisora no confirma la ejecución de su propio retiro', '42501');

select pg_temp.login(:emp);
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-000000000001', 'PRUEBA salió')$$,
    'el empleado no confirma ejecuciones', '42501');
select pg_temp.login(:superx);
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-000000000001', 'PRUEBA salió')$$,
    'una supervisora desactivada no confirma', '42501');
-- El empleado 2 pasa a supervisora: su propio retiro lo aprueba y lo ejecuta otra persona.
reset role;
update public.profile set role = 'SUPERVISOR' where id = :emp2;
set role authenticated;
select pg_temp.login(:super);
select public.review_cash_movement(:rv4, :mWF, 'APPROVED', 'PRUEBA retiro del empleado 2');
select pg_temp.login(:emp2);
select pg_temp.throws($$select public.confirm_cash_movement_execution('e1900000-0000-4000-8000-000000000009', '3c190000-0000-4000-8000-000000000008', 'PRUEBA lo saqué yo')$$,
    'una supervisora no confirma la ejecución de su propio movimiento', '42501');
reset role;
update public.profile set role = 'EMPLOYEE' where id = :emp2;
set role authenticated;

-- Resolver la incidencia NO aprueba ni ejecuta.
select pg_temp.login(:super);
select public.resolve_incident((select id from public.incident where operation_id = :oX2), 'PRUEBA conversado con el empleado');
select pg_temp.ok(pg_temp.state(:mX2) = 'PENDING_REVIEW',
    'resolver la incidencia del gasto NO lo aprueba: sigue en revisión');
select public.resolve_incident((select id from public.incident where operation_id = :oW1), 'PRUEBA conversado');
select pg_temp.ok(pg_temp.state(:mW1) = 'APPROVED_PENDING_EXECUTION',
    'resolver la incidencia de un retiro aprobado NO lo ejecuta');

-- La ejecución es inmutable y queda en la auditoría.
select pg_temp.login(:owner);
select pg_temp.throws($$insert into public.cash_movement_execution (id, movement_id, note, executed_by) values ('e1900000-0000-4000-8000-000000000007', '3c190000-0000-4000-8000-000000000001', 'PRUEBA directo', 'b1900000-0000-4000-8000-000000000001')$$,
    'nadie inserta ejecuciones directo', '42501');
select pg_temp.throws($$update public.cash_movement_execution set note = 'PRUEBA cambiada'$$, 'ni el dueño cambia una ejecución', '42501');
select pg_temp.throws($$delete from public.cash_movement_execution$$, 'ni el dueño borra una ejecución', '42501');
reset role;
set role service_role;
select pg_temp.throws($$update public.cash_movement_execution set note = 'PRUEBA cambiada'$$, 'service_role tampoco la cambia');
select pg_temp.throws($$delete from public.cash_movement_execution$$, 'service_role tampoco la borra');
reset role;
select pg_temp.ok(exists (select 1 from public.audit_log a
                          where a.table_name = 'cash_movement_execution' and a.row_id = :ex1::text and a.action = 'INSERT'),
    'la ejecución queda en la auditoría');

-- ───────────────────────── Arqueo del servidor ─────────────────────────

set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok((select opening_float_clp = 10000 and cash_sales_clp = 900 and deposits_clp = 100 and adjustments_clp = -50
                          and withdrawals_confirmed_clp = 700 and expenses_confirmed_clp = 0
                          and pending_review_clp = 200 and approved_pending_execution_clp = 500 and rejected_clp = 300
                          and expected_confirmed_clp = 10250 and phone_expected_cash_clp is null
                   from public.shift_cash_summary(array[:shE]::uuid[])),
    'arqueo: confirmado 10.250 (fondo + efectivo + ingreso ± ajuste − retiro ejecutado); en revisión 200, aprobado sin ejecutar 500 y rechazado 300 aparte');
select pg_temp.ok((select expected_confirmed_clp = opening_float_clp + cash_sales_clp + deposits_clp + adjustments_clp
                                               - withdrawals_confirmed_clp - expenses_confirmed_clp
                   from public.shift_cash_summary(array[:shE]::uuid[])),
    'el efectivo confirmado sigue la fórmula del teléfono (ShiftCalculator) con solo lo confirmado');
select pg_temp.ok((select sum(amount_clp) from public.cash_movement_states(array[:shE]::uuid[])
                   where type in ('WITHDRAWAL', 'EXPENSE')) = 700 + 200 + 500 + 300,
    'cada salida está en una sola categoría: confirmada, en revisión, aprobada sin ejecutar o rechazada');
select pg_temp.ok((select expected_confirmed_clp = 1000 and withdrawals_confirmed_clp = 0 and approved_pending_execution_clp = 400
                          and expected_confirmed_at_close_clp is null and changes_after_close = 0
                   from public.shift_cash_summary(array[:shS]::uuid[])),
    'el retiro de la supervisora no resta del efectivo confirmado mientras no se confirme su ejecución');
-- Tras confirmar la ejecución del retiro aprobado, el arqueo lo pasa a confirmado.
select public.confirm_cash_movement_execution(:ex2, :mW1, 'PRUEBA llegó al banco');
select pg_temp.ok((select withdrawals_confirmed_clp = 1200 and approved_pending_execution_clp = 0 and expected_confirmed_clp = 9750
                   from public.shift_cash_summary(array[:shE]::uuid[])),
    'al confirmarse la ejecución, el retiro pasa a confirmado y el efectivo confirmado baja');

-- El cierre histórico y lo posterior. La supervisora cierra con el retiro sin confirmar: el
-- teléfono esperaba 1.000 y contó 600.
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.close_shift(:devS, :super, '0d190000-0000-4000-8000-000000000005', 9, :shS, 1000, 600,
                                      'PRUEBA retiro al banco sin confirmar') = 'ACCEPTED',
    'la supervisora cierra su caja');
-- Solo en la prueba: todo ocurre en una transacción (now() fijo), así que se adelanta la hora en
-- que el servidor recibió el cierre para que la ejecución quede después.
reset role;
set session_replication_role = replica;
update public.operation set received_at = received_at - interval '1 hour'
 where id = '0d190000-0000-4000-8000-000000000005';
set session_replication_role = origin;
set role authenticated;
select pg_temp.login(:owner);
select public.confirm_cash_movement_execution(:ex3, :mWS, 'PRUEBA depósito del retiro de la supervisora');
select pg_temp.ok((select expected_confirmed_clp = 600 and expected_confirmed_at_close_clp = 1000 and changes_after_close = 1
                          and phone_expected_cash_clp = 1000 and phone_difference_clp = -400 and difference_vs_confirmed_clp = 0
                   from public.shift_cash_summary(array[:shS]::uuid[])),
    'tras el cierre: el arqueo del teléfono (1.000, −400) se conserva; al cierre eran 1.000 confirmados; hoy 600 con una ejecución posterior');
reset role;
select pg_temp.ok((select expected_cash_clp = 1000 and difference_clp = -400 from public.shift where id = :shS),
    'la caja guardada no cambia');
set role authenticated;

-- El dueño confirma su propio retiro (acceso total), pero también explícitamente.
select public.register_device(:devO, 'PRUEBA Teléfono dueño P19');
select pg_temp.ok(pg_temp.open_shift(:devO, :owner, '0d190000-0000-4000-8000-000000000004', 1, :shO, 500) = 'ACCEPTED'
                  and (pg_temp.mv(:devO, :owner, '0c190000-0000-4000-8000-000000000009', 2, :shO, :mWO, 'WITHDRAWAL', 200) ->> 'status') = 'ACCEPTED'
                  and pg_temp.state(:mWO) = 'APPROVED_PENDING_EXECUTION',
    'el retiro del dueño tampoco cuenta hasta confirmar su ejecución');
select public.confirm_cash_movement_execution(:ex4, :mWO, 'PRUEBA lo deposité yo');
select pg_temp.ok(pg_temp.state(:mWO) = 'CONFIRMED'
                  and (select expected_confirmed_clp from public.shift_cash_summary(array[:shO]::uuid[])) = 300,
    'el dueño confirma la ejecución de su propio retiro y recién ahí resta');

-- Quién ve qué.
select pg_temp.login(:emp);
select pg_temp.ok((select count(*) from public.shift_cash_summary(array[:shE, :shS]::uuid[])) = 1
                  and (select count(*) from public.cash_movement_states() where submitted_by <> :emp) = 0
                  and (select count(*) from public.cash_movement_states()) = 6,
    'el empleado ve el arqueo y los estados solo de su caja');
select pg_temp.login(:emp2);
select pg_temp.ok((select count(*) from public.shift_cash_summary(array[:shE]::uuid[])) = 0,
    'otro empleado no ve el arqueo ajeno');
reset role;
set role anon;
select pg_temp.throws($$select * from public.shift_cash_summary(array['5f190000-0000-4000-8000-0000000000e1']::uuid[])$$, 'anon no lee arqueos', '42501');
select pg_temp.throws($$select * from public.cash_movement_states()$$, 'anon no lee estados', '42501');
reset role;

-- ───────────────────────── Estado para el teléfono ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((select review_decision = 'REJECTED' and review_note = 'PRUEBA gasto sin boleta' and executed_at is null
                   from public.my_operation_reviews(array[:oX1]::uuid[]))
                  and (select review_decision = 'APPROVED' and executed_at is not null
                       from public.my_operation_reviews(array[:oW2]::uuid[]))
                  and (select review_decision is null and incident_status = 'RESOLVED'
                       from public.my_operation_reviews(array[:oX2]::uuid[])),
    'el teléfono ve el motivo del rechazo, la ejecución y lo que sigue en revisión');
select pg_temp.ok((select reconciliation_result from public.my_operation_reviews(array[:oPayE]::uuid[])) = 'NOT_RECEIVED',
    'el teléfono ve que su cobro se marcó como no recibido');

-- ───────────────────────── Cobros mientras se investiga un pago ─────────────────────────

select pg_temp.ok((pg_temp.pay(:devE, :emp, :oPayE2, 12, :stE, :payE2, 'ELECTRONIC', 2700) ->> 'note') = 'cobro_con_pago_en_investigacion'
                  and (pg_temp.pay(:devE, :emp, :oPayE2, 12, :stE, :payE2, 'ELECTRONIC', 2700) ->> 'status') = 'CONFLICT',
    'un nuevo cobro de la estadía investigada queda en CONFLICT, también al reintentar');
reset role;
select pg_temp.ok(not exists (select 1 from public.payment where id = :payE2)
                  and (select count(*) from public.incident where operation_id = :oPayE2) = 1
                  and (select type = 'POSSIBLE_DOUBLE_CHARGE' and payment_id = :payE and stay_id = :stE and status = 'OPEN'
                       from public.incident where operation_id = :oPayE2)
                  and (select payload ->> 'paymentUuid' from public.operation where id = :oPayE2) = :payE2::text,
    'el cobro no se crea: queda la operación como evidencia y una sola incidencia ligada al pago investigado');
set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok((pg_temp.pay(:devS, :super, '0b190000-0000-4000-8000-000000000005', 5, :stE, :payE3, 'CASH', 2700) ->> 'note') = 'cobro_con_pago_en_investigacion',
    'desde otro teléfono tampoco: el bloqueo es del servidor, no de la app');
select pg_temp.login(:emp);
select pg_temp.ok((pg_temp.void(:devE, :emp, '0b190000-0000-4000-8000-000000000010', 13, :stE, :payE, 2700) ->> 'note') = 'cobro_en_investigacion',
    'anular el pago investigado queda en CONFLICT');
select pg_temp.ok((pg_temp.void(:devE, :emp, '0b190000-0000-4000-8000-000000000011', 14, :stE, :payE2, 2700) ->> 'status') = 'REJECTED',
    'anular el cobro bloqueado se rechaza (no existe): no queda esperando para siempre');
reset role;
select pg_temp.ok((select status = 'CONFIRMED' and verification = 'DECLARED_UNVERIFIED' and amount_clp = 2700
                   from public.payment where id = :payE)
                  and not exists (select 1 from public.payment_void where payment_id = :payE),
    'el pago investigado conserva su registro original');

-- Llegó tarde: el pago se recibió, así que no se cobra de nuevo, y la incidencia no se
-- resuelve sola.
set role authenticated;
select pg_temp.login(:owner);
select public.reconcile_payment(:rc2, :payE, 'RECEIVED', 'PRUEBA abono atrasado');
select pg_temp.login(:emp);
select pg_temp.ok((select status = 'CONFLICT' and note = 'cobro_con_pago_recibido'
                   from (select pg_temp.pay(:devE, :emp, '0b190000-0000-4000-8000-000000000012', 15, :stE, :payE4, 'CASH', 100) r) x,
                        lateral (select r ->> 'status' as status, r ->> 'note' as note) y),
    'con el pago recibido (aunque tarde) no se cobra de nuevo: CONFLICT cobro_con_pago_recibido');
reset role;
select pg_temp.ok((select status = 'OPEN' from public.incident where id = :'inc_nr')
                  and not exists (select 1 from public.payment where id = :payE4),
    'el pago recibido tarde no resuelve la incidencia y el cobro no se crea');
set role authenticated;

-- ───────────────────────── Resolver incidencias ─────────────────────────

select pg_temp.login(:emp);
select pg_temp.throws(format('select public.resolve_incident(%L, %L)', :'inc_nr', 'PRUEBA'), 'el empleado no resuelve', '42501');
select pg_temp.login(:superx);
select pg_temp.throws(format('select public.resolve_incident(%L, %L)', :'inc_nr', 'PRUEBA'), 'una supervisora desactivada no resuelve', '42501');
-- El débito de la supervisora no llegó: la incidencia trata de su cobro.
select pg_temp.login(:owner);
select public.reconcile_payment(:rc3, :payS, 'NOT_RECEIVED', 'PRUEBA no aparece');
reset role;
select id as inc_sup from public.incident where payment_id = :payS and type = 'ELECTRONIC_PAYMENT_NOT_RECEIVED' \gset
set role authenticated;
select pg_temp.login(:super);
select pg_temp.throws(format('select public.resolve_incident(%L, %L)', :'inc_sup', 'PRUEBA lo veo yo'),
    'la supervisora no resuelve una incidencia sobre su propio cobro', '42501');
select pg_temp.ok((public.resolve_incident(:'inc_nr', 'PRUEBA cliente pagó de nuevo por transferencia') ->> 'duplicate') = 'false',
    'la supervisora resuelve la incidencia del cobro del empleado');
select pg_temp.ok((public.resolve_incident(:'inc_nr', 'PRUEBA cliente pagó de nuevo por transferencia') ->> 'duplicate') = 'true',
    'repetir la misma resolución devuelve lo guardado');
select pg_temp.throws(format('select public.resolve_incident(%L, %L)', :'inc_nr', 'PRUEBA otra versión'),
    'otra resolución distinta se rechaza: no se reescribe (como antes)', '23514');
select pg_temp.login(:owner);
select pg_temp.throws(format('select public.resolve_incident(%L, %L)', :'inc_nr', 'PRUEBA del dueño'),
    'tampoco el dueño reescribe una resolución', '23514');
select pg_temp.ok((public.resolve_incident(:'inc_sup', 'PRUEBA revisado por el dueño') ->> 'duplicate') = 'false',
    'el dueño resuelve la incidencia sobre el cobro de la supervisora');
reset role;
select pg_temp.ok((select resolution = 'PRUEBA cliente pagó de nuevo por transferencia' and resolved_by = :super
                   from public.incident where id = :'inc_nr'),
    'la resolución guardada no cambió');

-- Resolver no habilita cobros: el pago recibido los impide para siempre y el no recibido
-- necesita un nuevo intento habilitado explícitamente.
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((pg_temp.pay(:devE, :emp, '0b190000-0000-4000-8000-000000000013', 16, :stE, '71900000-0000-4000-8000-000000000007', 'CASH', 100) ->> 'note') = 'cobro_con_pago_recibido',
    'resuelta la incidencia, el pago recibido sigue impidiendo un nuevo cobro');
select pg_temp.login(:super);
select pg_temp.ok((pg_temp.pay(:devS, :super, '0b190000-0000-4000-8000-000000000014', 10, :stS, :payS2, 'CASH', 900) ->> 'note') = 'cobro_con_pago_en_investigacion',
    'resuelta por el dueño la incidencia del débito no recibido, la estadía sigue bloqueada sin un nuevo intento habilitado');

-- ───────────────────────── Nuevo intento de cobro ─────────────────────────

select pg_temp.login(:emp);
select pg_temp.throws($$select public.authorize_payment_retry('a2900000-0000-4000-8000-000000000009', '71900000-0000-4000-8000-000000000003', 'PRUEBA')$$,
    'el empleado no habilita un nuevo cobro', '42501');
select pg_temp.login(:superx);
select pg_temp.throws($$select public.authorize_payment_retry('a2900000-0000-4000-8000-000000000009', '71900000-0000-4000-8000-000000000003', 'PRUEBA')$$,
    'una supervisora desactivada tampoco', '42501');
select pg_temp.login(:super);
select pg_temp.throws($$select public.authorize_payment_retry('a2900000-0000-4000-8000-000000000009', '71900000-0000-4000-8000-000000000003', 'PRUEBA lo habilito yo')$$,
    'la supervisora no habilita un nuevo cobro sobre un cobro suyo', '42501');
select pg_temp.throws($$select public.authorize_payment_retry('a2900000-0000-4000-8000-000000000009', '71900000-0000-4000-8000-000000000001', 'PRUEBA otra vez')$$,
    'un pago recibido (aunque tarde) no habilita un nuevo cobro', '23514');
select pg_temp.throws($$select public.authorize_payment_retry('a2900000-0000-4000-8000-000000000009', '71900000-0000-4000-8000-000000000002', 'PRUEBA efectivo')$$,
    'un pago que no se confirmó como no recibido no habilita nada', '23514');
select pg_temp.login(:owner);
select pg_temp.throws($$select public.authorize_payment_retry('a2900000-0000-4000-8000-000000000009', '71900000-0000-4000-8000-000000000003', ' ')$$,
    'sin motivo no se habilita', '22023');
select pg_temp.ok((public.authorize_payment_retry(:ra1, :payS, 'PRUEBA cliente vuelve a pagar en efectivo') ->> 'duplicate') = 'false',
    'el dueño habilita un nuevo intento de cobro del débito no recibido');
select pg_temp.ok((public.authorize_payment_retry(:ra1, :payS, 'PRUEBA cliente vuelve a pagar en efectivo') ->> 'duplicate') = 'true'
                  and (select count(*) from public.payment_retry_authorization where payment_id = :payS) = 1,
    'repetir la misma habilitación devuelve lo guardado');
select pg_temp.throws($$select public.authorize_payment_retry('a2900000-0000-4000-8000-000000000008', '71900000-0000-4000-8000-000000000003', 'PRUEBA dos veces')$$,
    'una segunda habilitación del mismo pago se rechaza', '23514');
select pg_temp.throws($$select public.authorize_payment_retry('a2900000-0000-4000-8000-000000000001', '71900000-0000-4000-8000-000000000002', 'PRUEBA otro')$$,
    'el mismo id para otro pago se rechaza', '23505');
select pg_temp.login(:emp);
select pg_temp.ok((select count(*) from public.payment_retry_authorization) = 0,
    'el empleado no ve habilitaciones de cobros ajenos');
select pg_temp.login(:super);
select pg_temp.ok((pg_temp.pay(:devS, :super, '0b190000-0000-4000-8000-000000000015', 11, :stS, :payS2, 'CASH', 900) ->> 'status') = 'ACCEPTED',
    'con el nuevo intento habilitado, el cobro se acepta');
select pg_temp.login(:emp);
select pg_temp.ok((pg_temp.pay(:devE, :emp, '0b190000-0000-4000-8000-000000000016', 17, :stS, :payS3, 'CASH', 900) ->> 'note') = 'reintento_ya_usado',
    'un segundo intento, desde cualquier teléfono, se bloquea: el habilitado ya se usó');
select pg_temp.ok((pg_temp.void(:devE, :emp, '0b190000-0000-4000-8000-000000000017', 18, :stS, :payS, 900) ->> 'note') = 'cobro_en_investigacion',
    'el débito no recibido sigue sin poder anularse: conserva su registro');
reset role;
select pg_temp.ok((select count(*) from public.payment where stay_id = :stS) = 2
                  and not exists (select 1 from public.payment where id = :payS3)
                  and (select status = 'CONFIRMED' from public.payment where id = :payS)
                  and (select status from public.incident where id = :'inc_sup') = 'RESOLVED'
                  and not exists (select 1 from public.incident where operation_id = '0b190000-0000-4000-8000-000000000015'),
    'quedan el pago original y el nuevo intento, sin incidencia de cobro doble por el intento habilitado');
select pg_temp.ok(exists (select 1 from public.audit_log a
                          where a.table_name = 'payment_retry_authorization' and a.row_id = :ra1::text and a.action = 'INSERT'),
    'la habilitación queda en la auditoría');
set role authenticated;
select pg_temp.login(:owner);
select pg_temp.throws($$update public.payment_retry_authorization set note = 'PRUEBA cambiada'$$, 'ni el dueño cambia una habilitación', '42501');
select pg_temp.throws($$delete from public.payment_retry_authorization$$, 'ni el dueño la borra', '42501');
reset role;

-- ───────────────────────── Sincronización sin conexión ─────────────────────────

-- Un lote de la cola con los mismos envíos (como tras volver la red) no duplica nada.
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((pg_temp.mv(:devE, :emp, :oW1, 6, :shE, :mW1, 'WITHDRAWAL', 500) ->> 'status') = 'CONFLICT'
                  and (pg_temp.mv(:devE, :emp, '0c190000-0000-4000-8000-000000000005', 10, :shE, :mD1, 'DEPOSIT', 100) ->> 'status') = 'DUPLICATE',
    'reenviar la cola devuelve el resultado guardado');
reset role;
select pg_temp.ok((select count(*) from public.cash_movement where shift_id = :shE) = 6
                  and (select count(*) from public.cash_movement_review where movement_id = :mW1) = 1
                  and (select count(*) from public.cash_movement_execution where movement_id = :mW1) = 1,
    'sin duplicados: seis movimientos, una revisión y una ejecución');

select format('== %s comprobaciones de la propuesta P19 en verde', current_setting('t.n'));
rollback;
