-- Prueba de la propuesta P17 (../20261028000400_retiros_y_gastos.sql).
-- La corre supabase/local/validar_propuesta_p17.sh en un PostgreSQL local vacío, y
-- la CI «Supabase base de datos». Comprueba el antes (el servidor acepta el retiro
-- de un empleado y no conoce el gasto) y el después: retiros y gastos de empleado
-- en CONFLICT con incidencia, permisos por rol, atomicidad, idempotencia,
-- revisión separada de la incidencia y el estado de revisión para el teléfono.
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

create function pg_temp.send(dev uuid, op_id uuid, seq int, typ text, ent_type text, ent uuid, actor uuid, payload jsonb)
    returns jsonb language sql as $$
    select public.ingest_operations(dev, jsonb_build_array(jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', null, 'causationOperationId', null, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', ent, 'authorization', 'NOT_REQUIRED', 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792500000000::bigint))) -> 0
$$;

create function pg_temp.open_shift(dev uuid, op_id uuid, shift uuid, actor uuid) returns jsonb language sql as $$
    select pg_temp.send(dev, op_id, 1, 'SHIFT_OPENED', 'SHIFT', shift, actor,
        jsonb_build_object('shiftUuid', shift, 'openedAt', 1792500000000::bigint, 'openingFloatClp', 10000))
$$;

-- Movimiento de caja. El número de secuencia (único por teléfono) sale del final del id
-- de la operación: un reenvío lleva el mismo número, como en la cola del teléfono.
create function pg_temp.move(dev uuid, op_id uuid, mov uuid, shift uuid, actor uuid, typ text, amount bigint)
    returns jsonb language sql as $$
    select pg_temp.send(dev, op_id, 1000 + ('x' || right(op_id::text, 6))::bit(24)::int, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT', mov, actor,
        jsonb_build_object('movementUuid', mov, 'shiftUuid', shift, 'type', typ, 'amountClp', amount,
                           'reason', 'PRUEBA ' || typ, 'at', 1792501000000::bigint))
$$;

grant execute on function pg_temp.send(uuid, uuid, int, text, text, uuid, uuid, jsonb),
    pg_temp.open_shift(uuid, uuid, uuid, uuid), pg_temp.move(uuid, uuid, uuid, uuid, uuid, text, bigint) to authenticated;

\set owner  '''b1700000-0000-4000-8000-000000000001'''
\set super  '''b1700000-0000-4000-8000-000000000002'''
\set emp    '''b1700000-0000-4000-8000-000000000003'''
\set superx '''b1700000-0000-4000-8000-000000000004'''
\set emp2   '''b1700000-0000-4000-8000-000000000005'''
\set nadie  '''b1700000-0000-4000-8000-000000000006'''
\set devE   '''d1700000-0000-4000-8000-00000000000e'''
\set devS   '''d1700000-0000-4000-8000-00000000000f'''
\set devO   '''d1700000-0000-4000-8000-000000000010'''
\set devF   '''d1700000-0000-4000-8000-000000000011'''
\set shE    '''5f170000-0000-4000-8000-00000000000e'''
\set shS    '''5f170000-0000-4000-8000-00000000000f'''
\set shO    '''5f170000-0000-4000-8000-000000000010'''
\set shF    '''5f170000-0000-4000-8000-000000000011'''
-- Operaciones (o…) y movimientos (m…) con el mismo sufijo.
\set oAntes '''0c170000-0000-4000-8000-000000000001'''
\set mAntes '''3c170000-0000-4000-8000-000000000001'''
\set oGastoAntes '''0c170000-0000-4000-8000-000000000002'''
\set mGastoAntes '''3c170000-0000-4000-8000-000000000002'''
\set oRet   '''0c170000-0000-4000-8000-000000000010'''
\set mRet   '''3c170000-0000-4000-8000-000000000010'''
\set oGas   '''0c170000-0000-4000-8000-000000000011'''
\set mGas   '''3c170000-0000-4000-8000-000000000011'''
\set oRetS  '''0c170000-0000-4000-8000-000000000020'''
\set mRetS  '''3c170000-0000-4000-8000-000000000020'''
\set oGasS  '''0c170000-0000-4000-8000-000000000021'''
\set mGasS  '''3c170000-0000-4000-8000-000000000021'''
\set oRetO  '''0c170000-0000-4000-8000-000000000030'''
\set mRetO  '''3c170000-0000-4000-8000-000000000030'''
\set oFalla '''0c170000-0000-4000-8000-000000000040'''
\set mFalla '''3c170000-0000-4000-8000-000000000040'''
\set oRet2  '''0c170000-0000-4000-8000-000000000050'''
\set mRet2  '''3c170000-0000-4000-8000-000000000050'''
\set rev1   '''4e170000-0000-4000-8000-000000000001'''
\set rev2   '''4e170000-0000-4000-8000-000000000002'''
\set rev3   '''4e170000-0000-4000-8000-000000000003'''

insert into auth.users (id, email) values
    (:owner, 'dueno.p17@estacionamiento.invalid'),
    (:super, 'supervisora.p17@estacionamiento.invalid'),
    (:emp, 'empleado.p17@estacionamiento.invalid'),
    (:superx, 'supervisora.inactiva.p17@estacionamiento.invalid'),
    (:emp2, 'empleado2.p17@estacionamiento.invalid'),
    (:nadie, 'sin.perfil.p17@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:super, 'PRUEBA Supervisora', 'SUPERVISOR', true),
    (:emp, 'PRUEBA Empleado', 'EMPLOYEE', true),
    (:superx, 'PRUEBA Supervisora inactiva', 'SUPERVISOR', false),
    (:emp2, 'PRUEBA Empleado 2', 'EMPLOYEE', true);

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(bool_and(public.register_device(d, 'PRUEBA Teléfono P17') ->> 'status' = 'REGISTERED'),
    'el empleado registra sus teléfonos')
  from unnest(array[:devE, :devF]::uuid[]) d;
select pg_temp.ok(pg_temp.open_shift(:devE, '0c170000-0000-4000-8000-0000000000e0', :shE, :emp) ->> 'status' = 'ACCEPTED'
                  and pg_temp.open_shift(:devF, '0c170000-0000-4000-8000-0000000000f0', :shF, :emp) ->> 'status' = 'ACCEPTED',
    'el empleado abre caja en sus dos teléfonos');
select pg_temp.login(:super);
select pg_temp.ok(public.register_device(:devS, 'PRUEBA Teléfono supervisora') ->> 'status' = 'REGISTERED'
                  and pg_temp.open_shift(:devS, '0c170000-0000-4000-8000-0000000000f1', :shS, :super) ->> 'status' = 'ACCEPTED',
    'la supervisora abre caja en su teléfono');
select pg_temp.login(:owner);
select pg_temp.ok(public.register_device(:devO, 'PRUEBA Teléfono dueño') ->> 'status' = 'REGISTERED'
                  and pg_temp.open_shift(:devO, '0c170000-0000-4000-8000-0000000000f2', :shO, :owner) ->> 'status' = 'ACCEPTED',
    'el dueño abre caja en su teléfono');

-- ───────────────────────── Antes: lo que hay hoy ─────────────────────────

select pg_temp.login(:emp);
select pg_temp.ok(pg_temp.move(:devE, :oAntes, :mAntes, :shE, :emp, 'WITHDRAWAL', 3000) ->> 'status' = 'ACCEPTED',
    'hoy el servidor acepta el retiro de un empleado (el hueco que corrige P17)');
select pg_temp.ok((select r ->> 'status' = 'REJECTED' and r ->> 'note' = 'type_invalido'
                   from (select pg_temp.move(:devE, :oGastoAntes, :mGastoAntes, :shE, :emp, 'EXPENSE', 1000) r) x),
    'y hoy no conoce el gasto: REJECTED type_invalido');
reset role;
select pg_temp.ok((select count(*) = 0 from public.incident), 'sin incidencias');

-- ───────────────────────── Se aplica la propuesta (solo en esta transacción) ─────────────────────────

\ir ../20261028000400_retiros_y_gastos.sql

select pg_temp.ok((select prosecdef and proconfig = array['search_path=""'] from pg_proc
                   where oid = 'app.ingest_one_v2(uuid, uuid, jsonb)'::regprocedure),
    'ingest_one_v2 sigue siendo SECURITY DEFINER con search_path vacío');
select pg_temp.ok(not has_function_privilege(r, 'app.ingest_one_v2(uuid, uuid, jsonb)', 'execute'),
    'ni ' || r || ' puede llamar directo a ingest_one_v2')
  from unnest(array['anon', 'authenticated']) r;
select pg_temp.ok(pg_get_constraintdef(oid) like '%UNAUTHORIZED_SHIFT_CLOSE%' and pg_get_constraintdef(oid) like '%SHIFT_OVERLAP%'
                  and pg_get_constraintdef(oid) like '%UNAUTHORIZED_CASH_WITHDRAWAL%'
                  and pg_get_constraintdef(oid) like '%UNAUTHORIZED_CASH_EXPENSE%',
    'los tipos de incidencia conservan los anteriores (P15 incluido) y suman los de P17')
  from pg_constraint where conname = 'incident_type_check';
select pg_temp.ok(pg_get_constraintdef(oid) like '%DEPOSIT%' and pg_get_constraintdef(oid) like '%ADJUSTMENT%'
                  and pg_get_constraintdef(oid) like '%EXPENSE%',
    'cash_movement admite EXPENSE sin perder los tipos anteriores')
  from pg_constraint where conname = 'cash_movement_type_check';
select pg_temp.ok(prosecdef and proconfig = array['search_path=""'], p.oid::regprocedure::text || ' es SECURITY DEFINER con search_path vacío')
  from pg_proc p where p.oid in ('public.review_cash_movement(uuid, uuid, text, text)'::regprocedure,
                                 'public.my_operation_reviews(uuid[])'::regprocedure);
select pg_temp.ok(not has_function_privilege('anon', f, 'execute') and has_function_privilege('authenticated', f, 'execute'),
    f || ': anon no, authenticated sí')
  from unnest(array['public.review_cash_movement(uuid, uuid, text, text)', 'public.my_operation_reviews(uuid[])']) f;
select pg_temp.ok((select mov.type = 'WITHDRAWAL' from public.cash_movement mov where mov.id = :mAntes)
                  and (select result = 'ACCEPTED' from public.operation where id = :oAntes),
    'el retiro histórico sigue igual (ACCEPTED): la propuesta no reevalúa lo ya recibido');

-- ───────────────────────── Empleado: CONFLICT con incidencia ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((select r ->> 'status' = 'CONFLICT' and r ->> 'note' = 'retiro_sin_permiso'
                   from (select pg_temp.move(:devE, :oRet, :mRet, :shE, :emp, 'WITHDRAWAL', 5000) r) x),
    'el retiro del empleado queda en CONFLICT retiro_sin_permiso');
select pg_temp.ok((select r ->> 'status' = 'CONFLICT' and r ->> 'note' = 'retiro_sin_permiso'
                   from (select pg_temp.move(:devE, :oRet, :mRet, :shE, :emp, 'WITHDRAWAL', 5000) r) x),
    'reenviarlo devuelve el mismo CONFLICT');
select pg_temp.ok((select r ->> 'status' = 'CONFLICT' and r ->> 'note' = 'gasto_sin_permiso'
                   from (select pg_temp.move(:devE, :oGas, :mGas, :shE, :emp, 'EXPENSE', 2000) r) x),
    'el gasto del empleado queda en CONFLICT gasto_sin_permiso');
select pg_temp.ok(pg_temp.move(:devE, '0c170000-0000-4000-8000-000000000012', '3c170000-0000-4000-8000-000000000012',
                               :shE, :emp, 'DEPOSIT', 4000) ->> 'status' = 'ACCEPTED',
    'un ingreso de caja del empleado sigue ACCEPTED (regla sin cambios)');
select pg_temp.ok(pg_temp.move(:devE, '0c170000-0000-4000-8000-000000000013', '3c170000-0000-4000-8000-000000000013',
                               :shE, :emp, 'ADJUSTMENT', -100) ->> 'status' = 'ACCEPTED',
    'un ajuste del empleado sigue ACCEPTED (regla sin cambios)');
select pg_temp.ok((select r ->> 'status' = 'REJECTED' and r ->> 'note' = 'amountClp_invalido'
                   from (select pg_temp.move(:devE, '0c170000-0000-4000-8000-000000000014', '3c170000-0000-4000-8000-000000000014',
                                             :shE, :emp, 'EXPENSE', -500) r) x),
    'un gasto negativo se rechaza: amountClp_invalido');
select pg_temp.ok((select r ->> 'note' = 'type_invalido'
                   from (select pg_temp.move(:devE, '0c170000-0000-4000-8000-000000000015', '3c170000-0000-4000-8000-000000000015',
                                             :shE, :emp, 'GASTO', 500) r) x),
    'un tipo desconocido sigue rechazado: type_invalido');
-- El rol lo decide el servidor: claves role/authorization del teléfono no cuentan.
select pg_temp.ok((select r ->> 'status' = 'CONFLICT' and r ->> 'note' = 'retiro_sin_permiso'
                   from (select public.ingest_operations(:devE, jsonb_build_array(jsonb_build_object(
        'operationId', '0c170000-0000-4000-8000-000000000016', 'seq', 999, 'type', 'CASH_MOVEMENT_REGISTERED',
        'entityType', 'CASH_MOVEMENT', 'entityUuid', '3c170000-0000-4000-8000-000000000016', 'stayUuid', null,
        'causationOperationId', null, 'deviceId', :devE, 'actorUserRef', :emp, 'shiftRef', :shE,
        'authorization', 'AUTHORIZED', 'schemaVersion', 1, 'role', 'OWNER',
        'payload', jsonb_build_object('movementUuid', '3c170000-0000-4000-8000-000000000016', 'shiftUuid', :shE,
            'type', 'WITHDRAWAL', 'amountClp', 100, 'reason', 'PRUEBA dice ser dueño', 'at', 1792501000000::bigint,
            'role', 'OWNER'),
        'createdAt', 1792500000000::bigint))) -> 0 r) x),
    'un retiro que se declara role=OWNER y authorization=AUTHORIZED igual queda en CONFLICT');
select pg_temp.ok(pg_temp.move(:devE, '0c170000-0000-4000-8000-000000000017', '3c170000-0000-4000-8000-000000000017',
                               :shE, :super, 'WITHDRAWAL', 100) ->> 'note' = 'autor_distinto_de_la_sesion',
    'el empleado no puede firmar un retiro a nombre de la supervisora (DEFERRED)');
reset role;
select pg_temp.ok((select count(*) = 1 from public.cash_movement where id = :mRet and type = 'WITHDRAWAL' and amount_clp = 5000
                   and submitted_by = :emp and user_id = :emp),
    'el retiro en conflicto se guarda una vez, con su autor');
select pg_temp.ok((select count(*) = 1 from public.cash_movement where id = :mGas and type = 'EXPENSE'),
    'el gasto en conflicto se guarda con su tipo propio');
select pg_temp.ok((select count(*) = 1 from public.incident where operation_id = :oRet and type = 'UNAUTHORIZED_CASH_WITHDRAWAL'
                   and status = 'OPEN' and stay_id is null and payment_id is null),
    'una sola incidencia de retiro, ligada al envío, aunque se reenvió');
select pg_temp.ok((select count(*) = 1 from public.incident where operation_id = :oGas and type = 'UNAUTHORIZED_CASH_EXPENSE'),
    'una incidencia de gasto');
select pg_temp.ok((select count(*) = 3 from public.incident), 'tres incidencias en total (retiro, gasto y el que se declaraba dueño)');

-- ───────────────────────── Supervisora y dueño: ACCEPTED ─────────────────────────

set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.move(:devS, :oRetS, :mRetS, :shS, :super, 'WITHDRAWAL', 7000) ->> 'status' = 'ACCEPTED',
    'el retiro de la supervisora activa queda ACCEPTED');
select pg_temp.ok(pg_temp.move(:devS, :oGasS, :mGasS, :shS, :super, 'EXPENSE', 1500) ->> 'status' = 'ACCEPTED',
    'el gasto de la supervisora activa queda ACCEPTED');
select pg_temp.login(:owner);
select pg_temp.ok(pg_temp.move(:devO, :oRetO, :mRetO, :shO, :owner, 'WITHDRAWAL', 9000) ->> 'status' = 'ACCEPTED',
    'el retiro del dueño queda ACCEPTED');
select pg_temp.login(:superx);
select pg_temp.throws(format('select pg_temp.move(%L, %L, %L, %L, %L, %L, 100)', :devS,
                             '0c170000-0000-4000-8000-000000000022', '3c170000-0000-4000-8000-000000000022', :shS, :superx, 'WITHDRAWAL'),
    'una supervisora desactivada no envía retiros', '42501');
select pg_temp.login(:nadie);
select pg_temp.throws(format('select pg_temp.move(%L, %L, %L, %L, %L, %L, 100)', :devS,
                             '0c170000-0000-4000-8000-000000000023', '3c170000-0000-4000-8000-000000000023', :shS, :nadie, 'WITHDRAWAL'),
    'una cuenta sin perfil no envía retiros', '42501');
reset role;
select pg_temp.ok((select count(*) = 3 from public.incident), 'los movimientos aceptados no crean incidencias');

-- ───────────────────────── Atomicidad ─────────────────────────

create function public.p17_falla() returns trigger language plpgsql as $$
begin raise exception 'PRUEBA falla al guardar la incidencia'; end $$;
create trigger p17_falla before insert on public.incident for each row execute function public.p17_falla();
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((select r ->> 'status' = 'REJECTED' and r ->> 'note' like 'error_de_validacion:%PRUEBA falla%'
                   from (select pg_temp.move(:devF, :oFalla, :mFalla, :shF, :emp, 'WITHDRAWAL', 800) r) x),
    'si falla la incidencia, el retiro queda REJECTED con el error');
reset role;
select pg_temp.ok((select count(*) = 0 from public.cash_movement where id = :mFalla),
    'y no queda un retiro sin su incidencia');
drop trigger p17_falla on public.incident;
drop function public.p17_falla();
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(pg_temp.move(:devF, :oFalla, :mFalla, :shF, :emp, 'WITHDRAWAL', 800) ->> 'status' = 'REJECTED',
    'reenviarlo devuelve su REJECTED guardado (no se aplica a medias después)');
reset role;
select pg_temp.ok((select count(*) = 3 from public.incident) and (select count(*) = 0 from public.cash_movement where id = :mFalla),
    'sin incidencias ni movimientos de más');

-- ───────────────────────── Estado de revisión para el teléfono ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((select result = 'CONFLICT' and note = 'retiro_sin_permiso' and incident_type = 'UNAUTHORIZED_CASH_WITHDRAWAL'
                          and incident_status = 'OPEN' and review_decision is null
                   from public.my_operation_reviews(array[:oRet]::uuid[])),
    'el empleado ve su retiro: CONFLICT, incidencia abierta, sin revisión');
select pg_temp.ok((select count(*) = 0 from public.my_operation_reviews(array[:oRetS, :oRetO]::uuid[])),
    'no ve operaciones que envió otra cuenta');
select pg_temp.ok((select count(*) = 1 from public.my_operation_reviews(
                       array(select :oRet::uuid from generate_series(1, 200)) || array[:oGas]::uuid[])),
    'los ids después del 200 no se consultan');
select pg_temp.ok((select count(*) = 0 from public.my_operation_reviews(null)), 'sin ids no devuelve nada');
select pg_temp.login(:emp2);
select pg_temp.ok((select count(*) = 0 from public.my_operation_reviews(array[:oRet, :oGas]::uuid[])),
    'otro empleado no ve el estado de revisión ajeno');
reset role;
set role anon;
select pg_temp.throws(format('select * from public.my_operation_reviews(array[%L]::uuid[])', :oRet),
    'anon no consulta estados de revisión', '42501');
reset role;

-- ───────────────────────── Revisión: separada de la incidencia ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev1, :mRet, 'APPROVED', 'PRUEBA yo mismo'),
    'el empleado no revisa retiros', '42501');
select pg_temp.login(:superx);
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev1, :mRet, 'APPROVED', 'PRUEBA inactiva'),
    'una supervisora desactivada no revisa', '42501');
select pg_temp.login(:nadie);
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev1, :mRet, 'APPROVED', 'PRUEBA sin perfil'),
    'una cuenta sin perfil no revisa', '42501');

select pg_temp.login(:super);
select pg_temp.ok(public.resolve_incident((select id from public.incident where operation_id = :oRet), 'PRUEBA se habló con el empleado')
                  ->> 'status' = 'RESOLVED',
    'la supervisora resuelve la incidencia del retiro');
select pg_temp.ok(not exists (select 1 from public.cash_movement_review where movement_id = :mRet),
    'resolver la incidencia NO aprueba el retiro');
select pg_temp.login(:emp);
select pg_temp.ok((select incident_status = 'RESOLVED' and review_decision is null
                   from public.my_operation_reviews(array[:oRet]::uuid[])),
    'el teléfono ve la incidencia resuelta y el retiro aún sin revisar');

select pg_temp.login(:super);
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev1, :mRet, 'APROBADO', 'PRUEBA'),
    'una decisión desconocida se rechaza', '22023');
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev1, :mRet, 'APPROVED', ' '),
    'sin nota no se revisa', '22023');
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev1, '3c170000-0000-4000-8000-0000000000ff',
                             'APPROVED', 'PRUEBA no existe'),
    'un movimiento inexistente se rechaza', 'P0002');
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev1, :mRetO, 'APPROVED', 'PRUEBA aceptado'),
    'un retiro ACCEPTED no se revisa: no está en revisión', '23514');
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev1, :mAntes, 'APPROVED', 'PRUEBA histórico'),
    'el retiro histórico ACCEPTED tampoco', '23514');
select pg_temp.ok(public.review_cash_movement(:rev1, :mRet, 'APPROVED', 'PRUEBA retiro para el banco') ->> 'duplicate' = 'false',
    'la supervisora aprueba el retiro');
select pg_temp.ok(public.review_cash_movement(:rev1, :mRet, 'APPROVED', 'PRUEBA retiro para el banco') ->> 'duplicate' = 'true',
    'repetir la misma revisión (doble clic) devuelve lo guardado, sin duplicar');
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev1, :mRet, 'REJECTED', 'PRUEBA cambio'),
    'el mismo id con otra decisión se rechaza', '23505');
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev2, :mRet, 'REJECTED', 'PRUEBA otra'),
    'un retiro ya revisado no se vuelve a revisar', '23514');
select pg_temp.login(:owner);
select pg_temp.ok(public.review_cash_movement(:rev2, :mGas, 'REJECTED', 'PRUEBA no hay boleta') ->> 'decision' = 'REJECTED',
    'el dueño marca el gasto como no aprobado');
select pg_temp.ok((select status = 'OPEN' from public.incident where operation_id = :oGas),
    'revisar el gasto NO resuelve su incidencia');
select pg_temp.login(:emp);
select pg_temp.ok((select review_decision = 'APPROVED' and reviewed_at is not null
                   from public.my_operation_reviews(array[:oRet]::uuid[]))
                  and (select review_decision = 'REJECTED' and incident_status = 'OPEN'
                       from public.my_operation_reviews(array[:oGas]::uuid[])),
    'el teléfono ve el retiro aprobado y el gasto no aprobado con su incidencia abierta');

-- Nadie revisa su propio movimiento, aunque después pase a supervisora.
set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.ok(public.register_device('d1700000-0000-4000-8000-000000000012', 'PRUEBA Teléfono 2') ->> 'status' = 'REGISTERED'
                  and pg_temp.open_shift('d1700000-0000-4000-8000-000000000012', '0c170000-0000-4000-8000-0000000000f3',
                                         '5f170000-0000-4000-8000-000000000012', :emp2) ->> 'status' = 'ACCEPTED'
                  and pg_temp.move('d1700000-0000-4000-8000-000000000012', :oRet2, :mRet2, '5f170000-0000-4000-8000-000000000012',
                                   :emp2, 'WITHDRAWAL', 600) ->> 'status' = 'CONFLICT',
    'el empleado 2 retira: CONFLICT');
-- El dueño la asciende (aquí como postgres, solo en esta transacción).
reset role;
update public.profile set role = 'SUPERVISOR' where id = :emp2;
set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.throws(format('select public.review_cash_movement(%L, %L, %L, %L)', :rev3, :mRet2, 'APPROVED', 'PRUEBA el mío'),
    'ya como supervisora, no aprueba su propio retiro', '42501');

-- ───────────────────────── Lectura y escritura directas ─────────────────────────

select pg_temp.login(:emp);
select pg_temp.ok((select count(*) = 2 from public.cash_movement_review),
    'el empleado ve las revisiones de sus movimientos');
select pg_temp.throws(format('insert into public.cash_movement_review (id, movement_id, decision, note, reviewed_by) values (%L, %L, %L, %L, %L)',
                             :rev3, :mRet2, 'APPROVED', 'PRUEBA directo', :emp),
    'nadie inserta revisiones directo', '42501');
select pg_temp.login(:owner);
select pg_temp.ok((select count(*) = 2 from public.cash_movement_review), 'el dueño ve todas las revisiones');
select pg_temp.throws('update public.cash_movement_review set decision = ''REJECTED''', 'ni el dueño cambia una revisión', '42501');
select pg_temp.throws('delete from public.cash_movement_review', 'ni el dueño borra una revisión', '42501');
reset role;
set role service_role;
select pg_temp.throws('update public.cash_movement_review set note = ''PRUEBA cambiada''', 'service_role tampoco la cambia', '42501');
select pg_temp.throws('delete from public.cash_movement_review', 'service_role tampoco la borra', '42501');
reset role;
select pg_temp.ok((select count(*) = 2 from public.audit_log where table_name = 'cash_movement_review'),
    'cada revisión queda en la auditoría');

-- ───────────────────────── Qué cuenta como retiro confirmado ─────────────────────────

select pg_temp.ok((select coalesce(sum(m.amount_clp), 0) = 3000 + 7000 + 9000 + 5000
                   from public.cash_movement m
                   join public.operation o on o.id = m.operation_id
                   left join public.cash_movement_review r on r.movement_id = m.id
                   where m.type = 'WITHDRAWAL'
                     and (o.result = 'ACCEPTED' or r.decision = 'APPROVED')),
    'retiros confirmados = aceptados + aprobados; los que siguen en conflicto (100 y 600) no suman');

select format('== %s comprobaciones de la propuesta P17 en verde', current_setting('t.n'));
rollback;
