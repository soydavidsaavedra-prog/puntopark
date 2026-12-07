-- Prueba de la propuesta P15 (../20261027000200_cierre_caja_solo_supervision.sql).
-- No está en supabase/tests porque la propuesta no es migración: la corre
-- supabase/local/validar_propuesta_p15.sh en un PostgreSQL local vacío.
--
-- Comprueba el antes (el servidor acepta el cierre de un empleado) y el después
-- (CONFLICT con incidencia, el arqueo se guarda), y que nada más cambia: cierres
-- de supervisora y dueño, validaciones previas, idempotencia, otras operaciones del
-- empleado y permisos. Datos sintéticos PRUEBA; termina en ROLLBACK.

\set QUIET on
\set ON_ERROR_STOP on
begin;

-- P19 a P22 ya son migraciones (versiones de DEV). Para probar el antes y el después,
-- dentro de esta transacción se revierten las posteriores a lo que prueba este archivo.
\ir ../revertir_p22.sql
\ir ../revertir_p21.sql
\ir ../revertir_p20.sql
\ir ../revertir_p19.sql

-- P15 y P16 ya son migraciones (20261028000100/200, aplicadas en DEV el 27-10).
-- Para seguir probando el antes y el después, dentro de esta transacción se
-- vuelve al estado anterior con la reversión y luego se aplica la propuesta.
\ir ../revertir_p15_p16.sql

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

-- Lote de una operación de turno o caja, enviado por quien tiene la sesión.
create function pg_temp.send(dev uuid, op_id uuid, seq int, typ text, ent_type text, ent uuid, actor uuid, payload jsonb)
    returns jsonb language sql as $$
    select public.ingest_operations(dev, jsonb_build_array(jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', null, 'causationOperationId', null, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', ent, 'authorization', 'NOT_REQUIRED', 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792500000000::bigint))) -> 0
$$;

create function pg_temp.open_shift(dev uuid, op_id uuid, seq int, shift uuid, actor uuid) returns jsonb language sql as $$
    select pg_temp.send(dev, op_id, seq, 'SHIFT_OPENED', 'SHIFT', shift, actor,
        jsonb_build_object('shiftUuid', shift, 'openedAt', 1792500000000::bigint, 'openingFloatClp', 10000))
$$;

-- Arqueo con 500 de diferencia (por eso lleva nota).
create function pg_temp.close_shift(dev uuid, op_id uuid, seq int, shift uuid, actor uuid) returns jsonb language sql as $$
    select pg_temp.send(dev, op_id, seq, 'SHIFT_CLOSED', 'SHIFT', shift, actor,
        jsonb_build_object('shiftUuid', shift, 'closedAt', 1792510000000::bigint, 'expectedCashClp', 15000,
            'declaredCashClp', 14500, 'differenceClp', -500, 'note', 'PRUEBA faltan 500'))
$$;

grant execute on function pg_temp.send(uuid, uuid, int, text, text, uuid, uuid, jsonb),
    pg_temp.open_shift(uuid, uuid, int, uuid, uuid), pg_temp.close_shift(uuid, uuid, int, uuid, uuid) to authenticated;

\set owner  '''b1500000-0000-4000-8000-000000000001'''
\set super  '''b1500000-0000-4000-8000-000000000002'''
\set emp    '''b1500000-0000-4000-8000-000000000003'''
\set superx '''b1500000-0000-4000-8000-000000000004'''
\set devA   '''d1500000-0000-4000-8000-00000000000a'''
\set devB   '''d1500000-0000-4000-8000-00000000000b'''
\set devC   '''d1500000-0000-4000-8000-00000000000c'''
\set devD   '''d1500000-0000-4000-8000-00000000000d'''
\set devE   '''d1500000-0000-4000-8000-00000000000e'''
\set shA    '''5f150000-0000-4000-8000-00000000000a'''
\set shB    '''5f150000-0000-4000-8000-00000000000b'''
\set shC    '''5f150000-0000-4000-8000-00000000000c'''
\set shD    '''5f150000-0000-4000-8000-00000000000d'''
\set shE    '''5f150000-0000-4000-8000-00000000000e'''
\set devF   '''d1500000-0000-4000-8000-00000000000f'''
\set shF    '''5f150000-0000-4000-8000-00000000000f'''
\set shG    '''5f150000-0000-4000-8000-000000000010'''
\set nadie  '''b1500000-0000-4000-8000-000000000006'''
\set closeB '''0e150000-0000-4000-8000-0000000000b2'''

insert into auth.users (id, email) values
    (:owner, 'dueno.p15@estacionamiento.invalid'),
    (:super, 'supervisora.p15@estacionamiento.invalid'),
    (:emp, 'empleado.p15@estacionamiento.invalid'),
    (:superx, 'supervisora.inactiva.p15@estacionamiento.invalid'),
    (:nadie, 'sin.perfil.p15@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:super, 'PRUEBA Supervisora', 'SUPERVISOR', true),
    (:emp, 'PRUEBA Empleado', 'EMPLOYEE', true),
    (:superx, 'PRUEBA Supervisora inactiva', 'SUPERVISOR', false);

-- El empleado abre una caja en cada teléfono.
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(bool_and(public.register_device(d, 'PRUEBA Teléfono P15') ->> 'status' = 'REGISTERED'),
    'el empleado registra seis teléfonos')
  from unnest(array[:devA, :devB, :devC, :devD, :devE, :devF]::uuid[]) d;
select pg_temp.ok(bool_and(pg_temp.open_shift(d, o, 1, s, :emp) ->> 'status' = 'ACCEPTED'), 'el empleado abre una caja en cada uno')
  from (values (:devA::uuid, '0e150000-0000-4000-8000-0000000000a1'::uuid, :shA::uuid),
               (:devB, '0e150000-0000-4000-8000-0000000000b1', :shB),
               (:devC, '0e150000-0000-4000-8000-0000000000c1', :shC),
               (:devD, '0e150000-0000-4000-8000-0000000000d1', :shD),
               (:devF, '0e150000-0000-4000-8000-0000000000f1', :shF)) v(d, o, s);

-- ───────────────────────── Antes: lo que hay hoy ─────────────────────────

select pg_temp.ok(pg_temp.close_shift(:devA, '0e150000-0000-4000-8000-0000000000a2', 2, :shA, :emp) ->> 'status' = 'ACCEPTED',
    'hoy el servidor acepta que el empleado cierre su caja (el hueco que corrige P15)');
reset role;
select pg_temp.ok((select count(*) = 0 from public.incident), 'y no deja ninguna incidencia');

-- ───────────────────────── Se aplica la propuesta (solo en esta transacción) ─────────────────────────

\ir ../20261027000200_cierre_caja_solo_supervision.sql

select pg_temp.ok((select prosecdef and proconfig = array['search_path=""'] from pg_proc
                   where oid = 'app.ingest_one_v2(uuid, uuid, jsonb)'::regprocedure),
    'ingest_one_v2 sigue siendo SECURITY DEFINER con search_path vacío');
select pg_temp.ok(not has_function_privilege(r, 'app.ingest_one_v2(uuid, uuid, jsonb)', 'execute'),
    'ni ' || r || ' puede llamar directo a ingest_one_v2')
  from unnest(array['anon', 'authenticated']) r;
select pg_temp.ok(pg_get_constraintdef(oid) like '%SPECIAL_TICKET_OVERUSED%' and pg_get_constraintdef(oid) like '%SHIFT_OVERLAP%'
                  and pg_get_constraintdef(oid) like '%UNAUTHORIZED_SHIFT_CLOSE%',
    'los tipos de incidencia conservan los anteriores y suman UNAUTHORIZED_SHIFT_CLOSE')
  from pg_constraint where conname = 'incident_type_check';

-- ───────────────────────── Después ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
create temp table t_b as select pg_temp.close_shift(:devB, :closeB, 2, :shB, :emp) r;
select pg_temp.ok((select r ->> 'status' = 'CONFLICT' and r ->> 'note' = 'cierre_de_caja_sin_permiso' from t_b),
    'el empleado cierra su caja: CONFLICT cierre_de_caja_sin_permiso');
select pg_temp.ok(pg_temp.close_shift(:devA, '0e150000-0000-4000-8000-0000000000a2', 2, :shA, :emp) ->> 'status' = 'DUPLICATE',
    'el cierre histórico del empleado (antes de P15) sigue ACCEPTED: reenviarlo da DUPLICATE');
select pg_temp.ok(pg_temp.close_shift(:devB, :closeB, 2, :shB, :emp) ->> 'status' = 'CONFLICT',
    'reenviar el mismo cierre devuelve el mismo CONFLICT (idempotente)');
select pg_temp.ok(pg_temp.close_shift(:devB, '0e150000-0000-4000-8000-0000000000b3', 3, :shB, :emp) ->> 'note' = 'turno_ya_cerrado',
    'un segundo cierre del mismo turno sigue siendo turno_ya_cerrado');
select pg_temp.ok(pg_temp.close_shift(:devB, '0e150000-0000-4000-8000-0000000000b4', 4, '5f150000-0000-4000-8000-0000000000ff', :emp)
                  ->> 'note' = 'turno_desconocido',
    'un turno desconocido sigue siendo REJECTED turno_desconocido');
select pg_temp.ok(pg_temp.close_shift(:devB, '0e150000-0000-4000-8000-0000000000b5', 5, :shC, :emp) ->> 'note' = 'turno_de_otro_telefono',
    'el turno de otro teléfono sigue siendo REJECTED turno_de_otro_telefono');
reset role;

select pg_temp.ok((select o.result = 'ACCEPTED' and sh.status = 'CLOSED' and sh.declared_cash_clp = 14500
                   from public.shift sh join public.operation o on o.id = sh.close_operation_id where sh.id = :shA)
                  and not exists (select 1 from public.incident i where i.operation_id = '0e150000-0000-4000-8000-0000000000a2'),
    'P15 no toca cierres históricos: el de antes sigue ACCEPTED, igual y sin incidencia');

select pg_temp.ok((select status = 'CLOSED' and expected_cash_clp = 15000 and declared_cash_clp = 14500
                          and difference_clp = -500 and close_note = 'PRUEBA faltan 500'
                          and closed_by = :emp and close_submitted_by = :emp and close_operation_id = :closeB
                   from public.shift where id = :shB),
    'el cierre del empleado se guarda completo: arqueo, nota y autor');
select pg_temp.ok((select result = 'CONFLICT' and result_note = 'cierre_de_caja_sin_permiso' and submitted_by = :emp
                   from public.operation where id = :closeB),
    'el envío queda en CONFLICT a nombre del empleado');
select pg_temp.ok((select count(*) = 1 from public.incident
                   where type = 'UNAUTHORIZED_SHIFT_CLOSE' and operation_id = :closeB and status = 'OPEN'
                     and stay_id is null and payment_id is null),
    'una sola incidencia UNAUTHORIZED_SHIFT_CLOSE abierta, ligada al envío');
select pg_temp.ok((select count(*) = 1 from public.incident), 'los reenvíos y los rechazos no crean más incidencias');

-- Supervisora y dueño cierran cajas de empleados como siempre.
set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.close_shift(:devC, '0e150000-0000-4000-8000-0000000000c2', 2, :shC, :super) ->> 'status' = 'ACCEPTED',
    'la supervisora cierra la caja del empleado: ACCEPTED');
select pg_temp.login(:owner);
select pg_temp.ok(pg_temp.close_shift(:devD, '0e150000-0000-4000-8000-0000000000d2', 2, :shD, :owner) ->> 'status' = 'ACCEPTED',
    'el dueño cierra la caja del empleado: ACCEPTED');
select pg_temp.ok(pg_temp.close_shift(:devD, '0e150000-0000-4000-8000-0000000000d3', 3, :shD, null) ->> 'note' = 'turno_ya_cerrado',
    'un cierre repetido del dueño sigue siendo turno_ya_cerrado');
reset role;
select pg_temp.ok((select count(*) = 1 from public.incident), 'esos cierres no crean incidencias');

-- Sin autor declarado decide la sesión que envía: un empleado no se salta la regla omitiendo actorUserRef.
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(pg_temp.open_shift(:devE, '0e150000-0000-4000-8000-0000000000e1', 1, :shE, :emp) ->> 'status' = 'ACCEPTED',
    'el empleado sigue abriendo caja: ACCEPTED');
select pg_temp.ok(pg_temp.send(:devE, '0e150000-0000-4000-8000-0000000000e2', 2, 'CASH_MOVEMENT_REGISTERED', 'CASH_MOVEMENT',
                      '3c150000-0000-4000-8000-0000000000e1', :emp,
                      jsonb_build_object('movementUuid', '3c150000-0000-4000-8000-0000000000e1', 'shiftUuid', :shE,
                          'type', 'DEPOSIT', 'amountClp', 5000, 'reason', 'PRUEBA sencillo', 'at', 1792501000000::bigint))
                  ->> 'status' = 'ACCEPTED',
    'el empleado sigue registrando movimientos de caja: ACCEPTED');
select pg_temp.ok(pg_temp.close_shift(:devE, '0e150000-0000-4000-8000-0000000000e3', 3, :shE, null) ->> 'note' = 'cierre_de_caja_sin_permiso',
    'sin actorUserRef el cierre del empleado también queda en CONFLICT');
select pg_temp.ok(pg_temp.close_shift(:devE, '0e150000-0000-4000-8000-0000000000e4', 4, :shE, :super) ->> 'note' = 'autor_distinto_de_la_sesion',
    'el empleado no puede firmar el cierre a nombre de la supervisora (DEFERRED)');

-- Una supervisora desactivada no envía nada.
select pg_temp.login(:superx);
select pg_temp.throws(format('select pg_temp.close_shift(%L, %L, 9, %L, %L)', :devE, '0e150000-0000-4000-8000-0000000000e9', :shE, :superx),
    'una supervisora desactivada no puede enviar el cierre', '42501');

-- El rol lo decide el servidor (auth.uid() del JWT → public.profile), nunca lo que mande el teléfono.
select pg_temp.login(:emp);
select pg_temp.ok(pg_temp.open_shift(:devE, '0e150000-0000-4000-8000-0000000000e6', 6, :shG, :emp) ->> 'status' = 'ACCEPTED',
    'el empleado abre otra caja');
select pg_temp.ok((select r ->> 'status' = 'CONFLICT' and r ->> 'note' = 'cierre_de_caja_sin_permiso'
                   from (select public.ingest_operations(:devE, jsonb_build_array(jsonb_build_object(
        'operationId', '0e150000-0000-4000-8000-0000000000e7', 'seq', 7, 'type', 'SHIFT_CLOSED', 'entityType', 'SHIFT',
        'entityUuid', :shG, 'stayUuid', null, 'causationOperationId', null, 'deviceId', :devE, 'actorUserRef', :emp,
        'shiftRef', :shG, 'authorization', 'AUTHORIZED', 'schemaVersion', 1, 'role', 'OWNER', 'actorRole', 'SUPERVISOR',
        'payload', jsonb_build_object('shiftUuid', :shG, 'closedAt', 1792510000000::bigint, 'expectedCashClp', 15000,
            'declaredCashClp', 15000, 'differenceClp', 0, 'note', null, 'role', 'OWNER'),
        'createdAt', 1792500000000::bigint))) -> 0 r) x),
    'un cierre que se declara role=OWNER y authorization=AUTHORIZED igual queda en CONFLICT: manda el perfil del servidor');
select pg_temp.login(:nadie);
select pg_temp.throws(format('select pg_temp.close_shift(%L, %L, 9, %L, %L)', :devE, '0e150000-0000-4000-8000-0000000000e8', :shE, :nadie),
    'una cuenta sin perfil no puede enviar el cierre', '42501');
reset role;

-- Atomicidad: si la incidencia no se puede guardar, el cierre tampoco (nada a medias).
create function public.p15_falla() returns trigger language plpgsql as $$
begin raise exception 'PRUEBA falla al guardar la incidencia'; end $$;
create trigger p15_falla before insert on public.incident for each row execute function public.p15_falla();
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((select r ->> 'status' = 'REJECTED' and r ->> 'note' like 'error_de_validacion:%PRUEBA falla%'
                   from (select pg_temp.close_shift(:devF, '0e150000-0000-4000-8000-0000000000f2', 2, :shF, :emp) r) x),
    'si falla la incidencia, el envío queda REJECTED con el error');
reset role;
select pg_temp.ok((select status = 'OPEN' and closed_at is null and declared_cash_clp is null and close_operation_id is null
                   from public.shift where id = :shF),
    'y el turno sigue abierto: no quedó un cierre sin su incidencia');
select pg_temp.ok((select count(*) = 3 from public.incident), 'ni una incidencia nueva');
drop trigger p15_falla on public.incident;
drop function public.p15_falla();
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(pg_temp.close_shift(:devF, '0e150000-0000-4000-8000-0000000000f2', 2, :shF, :emp) ->> 'status' = 'REJECTED',
    'reenviar ese mismo envío devuelve su REJECTED guardado (no se aplica a medias después)');
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.close_shift(:devF, '0e150000-0000-4000-8000-0000000000f3', 3, :shF, :super) ->> 'status' = 'ACCEPTED',
    'ese turno lo puede cerrar después la supervisora: ACCEPTED');
reset role;
select pg_temp.ok((select count(*) = 3 from public.incident), 'sin incidencias de más');
set role authenticated;

-- La incidencia la ven y resuelven supervisora y dueño; el empleado no la resuelve.
select pg_temp.login(:emp);
select pg_temp.throws(format('select public.resolve_incident(%L, %L)',
                             (select id from public.incident where operation_id = :closeB), 'PRUEBA revisado'),
    'el empleado no resuelve la incidencia', '42501');
select pg_temp.login(:super);
select pg_temp.ok((select count(*) = 3 from public.incident where type = 'UNAUTHORIZED_SHIFT_CLOSE'),
    'la supervisora ve las tres incidencias de cierre');
select pg_temp.ok(public.resolve_incident((select id from public.incident where operation_id = :closeB), 'PRUEBA arqueo revisado')
                  ->> 'status' = 'RESOLVED',
    'la supervisora la resuelve');
reset role;

select format('== %s comprobaciones de la propuesta P15 en verde', current_setting('t.n'));
rollback;
