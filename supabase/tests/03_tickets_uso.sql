-- Pruebas de la migración 20261022000200_tickets_uso: SPECIAL_TICKET_USED, su
-- idempotencia, la validación del payload, el orden de llegada, los conflictos
-- con incidencia, RLS e inmutabilidad, y que lo v1/v2 sigue igual.
--
-- Igual que 01 y 02: todo dentro de una transacción que termina en ROLLBACK, con
-- datos sintéticos marcados PRUEBA.
--
--   psql "$DB_URL" -v ON_ERROR_STOP=1 -f supabase/tests/03_tickets_uso.sql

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
\set emp1    '''a0000000-0000-4000-8000-000000000003'''
\set emp2    '''a0000000-0000-4000-8000-000000000004'''
\set dev1    '''d0000000-0000-4000-8000-000000000001'''
\set dev2    '''d0000000-0000-4000-8000-000000000002'''
\set stayA   '''50000000-0000-4000-8000-00000000000a'''
\set stayB   '''50000000-0000-4000-8000-00000000000b'''
\set stayC   '''50000000-0000-4000-8000-00000000000c'''
\set tick1   '''7e000000-0000-4000-8000-000000000001'''
\set tick2   '''7e000000-0000-4000-8000-000000000002'''
\set use1    '''9a000000-0000-4000-8000-000000000001'''
\set use2    '''9a000000-0000-4000-8000-000000000002'''
\set use3    '''9a000000-0000-4000-8000-000000000003'''
\set use4    '''9a000000-0000-4000-8000-000000000004'''
\set use9    '''9a000000-0000-4000-8000-000000000009'''

insert into auth.users (id, email) values
    (:owner, 'dueno.prueba@estacionamiento.invalid'),
    (:emp1, 'empleado1.prueba@estacionamiento.invalid'),
    (:emp2, 'empleado2.prueba@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:emp1, 'PRUEBA Empleado 1', 'EMPLOYEE', true),
    (:emp2, 'PRUEBA Empleado 2', 'EMPLOYEE', true);

-- ───────────────────────── 1. Tabla nueva cerrada a la API ─────────────────────────

set role anon;
select set_config('request.jwt.claims', '{"role":"anon"}', false);
select pg_temp.throws('select 1 from public.special_ticket_use', 'anon no puede leer los usos de tickets', '42501');
reset role;
set role authenticated;
select pg_temp.login(:owner);
select pg_temp.throws($$insert into public.special_ticket_use (id) values (gen_random_uuid())$$,
    'ni el dueño registra usos directamente', '42501');
reset role;

-- ───────────────────────── 2. Preparación: teléfonos, estancias y tickets ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(public.register_device(:dev1, 'PRUEBA Teléfono 1') ->> 'status' = 'REGISTERED', 'empleado 1 registra su teléfono');
select pg_temp.login(:emp2);
select pg_temp.ok(public.register_device(:dev2, 'PRUEBA Teléfono 2') ->> 'status' = 'REGISTERED', 'empleado 2 registra su teléfono');

select pg_temp.login(:emp1);
select pg_temp.mk('entA', '0e000000-0000-4000-8000-000000000001', 1, 'STAY_ENTRY_REGISTERED', 'STAY', :stayA, :stayA, null,
    :dev1, :emp1, 'NOT_REQUIRED', null,
    jsonb_build_object('stayUuid', :stayA, 'publicCode', 'ABCD2345', 'plate', 'PRBA11', 'plateRaw', 'PRBA11',
        'entryAt', 1792500000000::bigint, 'tariffVersion', 1, 'tariffSnapshot', 'v=1;name=PRUEBA', 'duplicateReason', null));
select pg_temp.mk('entB', '0e000000-0000-4000-8000-000000000002', 2, 'STAY_ENTRY_REGISTERED', 'STAY', :stayB, :stayB, null,
    :dev1, :emp1, 'NOT_REQUIRED', null,
    jsonb_build_object('stayUuid', :stayB, 'publicCode', 'ABCD2346', 'plate', 'PRBA12', 'plateRaw', 'PRBA12',
        'entryAt', 1792500000000::bigint, 'tariffVersion', 1, 'tariffSnapshot', 'v=1;name=PRUEBA', 'duplicateReason', null));
select pg_temp.mk('entC', '0e000000-0000-4000-8000-000000000003', 3, 'STAY_ENTRY_REGISTERED', 'STAY', :stayC, :stayC, null,
    :dev1, :emp1, 'NOT_REQUIRED', null,
    jsonb_build_object('stayUuid', :stayC, 'publicCode', 'ABCD2347', 'plate', 'PRBA13', 'plateRaw', 'PRBA13',
        'entryAt', 1792500000000::bigint, 'tariffVersion', 1, 'tariffSnapshot', 'v=1;name=PRUEBA', 'duplicateReason', null));
select pg_temp.mk('tick1', '0e000000-0000-4000-8000-000000000010', 10, 'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET', :tick1, null, null,
    :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', :tick1, 'code', 'BCDE3456', 'name', 'PRUEBA Cortesía', 'mode', 'FLAT_PRICE', 'value', 1000,
        'maxDurationMinutes', 120, 'maxUses', 1, 'validFrom', 1792500000000::bigint, 'validTo', null,
        'issuedAt', 1792500000000::bigint));
select pg_temp.mk('tick2', '0e000000-0000-4000-8000-000000000011', 11, 'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET', :tick2, null, null,
    :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', :tick2, 'code', 'BCDE3457', 'name', 'PRUEBA Evento', 'mode', 'FREE', 'value', 0,
        'maxDurationMinutes', null, 'maxUses', null, 'validFrom', 1792500000000::bigint, 'validTo', null,
        'issuedAt', 1792500000000::bigint));
select pg_temp.ok(pg_temp.st(:dev1, k) = 'ACCEPTED', 'preparación aceptada: ' || k)
  from unnest(array['entA', 'entB', 'entC', 'tick1', 'tick2']) k;

-- Uso con la forma de OperationPayloads.specialTicketUsed.
create function pg_temp.use(k text, op_id uuid, seq int, use_id uuid, ticket uuid, stay uuid, dev uuid, actor text,
                            used_at bigint) returns void language sql as $$
    select pg_temp.mk(k, op_id, seq, 'SPECIAL_TICKET_USED', 'SPECIAL_TICKET', use_id, stay, null, dev, actor,
        'NOT_REQUIRED', null,
        jsonb_build_object('useUuid', use_id, 'issueUuid', ticket, 'stayUuid', stay, 'usedAt', used_at))
$$;

-- ───────────────────────── 3. Uso válido, idempotencia y autor ─────────────────────────

select pg_temp.use('u1', '0e000000-0000-4000-8000-000000000101', 101, :use1, :tick1, :stayA, :dev1, :emp1, 1792503600000);
select pg_temp.ok(pg_temp.sn(:dev1, 'u1') = 'ACCEPTED/', 'SPECIAL_TICKET_USED aceptado');
select pg_temp.ok(pg_temp.st(:dev1, 'u1') = 'DUPLICATE', 'su reenvío responde DUPLICATE y no cuenta otro uso');
reset role;
select pg_temp.ok((select count(*) from public.special_ticket_use) = 1, 'queda exactamente un uso');
select pg_temp.ok((select ticket_id = :tick1 and stay_id = :stayA and user_id = :emp1 and submitted_by = :emp1
                     and device_id = :dev1 from public.special_ticket_use where id = :use1),
    'el uso guarda ticket, estancia, trabajador, quien envió y teléfono');
select pg_temp.ok((select actor_user_id = :emp1 and stay_id = :stayA from public.operation
                   where id = '0e000000-0000-4000-8000-000000000101'),
    'la operación queda asociada al trabajador y a la estancia');
set role authenticated;
select pg_temp.login(:emp1);

-- Mismo operationId con otro contenido.
update t_ops set op = jsonb_set(op, '{payload,usedAt}', '1792503700000') where k = 'u1';
select pg_temp.ok(pg_temp.sn(:dev1, 'u1') = 'REJECTED/operation_id_reutilizado', 'un operationId reutilizado con otro contenido se rechaza');

-- Autor distinto de la sesión: se reintenta más tarde con la sesión correcta.
select pg_temp.use('uOther', '0e000000-0000-4000-8000-000000000102', 102, :use9, :tick2, :stayB, :dev1, :emp2, 1792503600000);
select pg_temp.ok(pg_temp.sn(:dev1, 'uOther') = 'DEFERRED/autor_distinto_de_la_sesion', 'un uso a nombre de otro trabajador queda diferido');

-- ───────────────────────── 4. Forma del payload ─────────────────────────

select pg_temp.mk('uBad1', '0e000000-0000-4000-8000-000000000111', 111, 'SPECIAL_TICKET_USED', 'SPECIAL_TICKET', :use2, :stayB, null,
    :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('useUuid', :use3, 'issueUuid', :tick2, 'stayUuid', :stayB, 'usedAt', 1792503600000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'uBad1') = 'REJECTED/useUuid_invalido', 'useUuid distinto de entityUuid se rechaza');
select pg_temp.mk('uBad2', '0e000000-0000-4000-8000-000000000112', 112, 'SPECIAL_TICKET_USED', 'SPECIAL_TICKET', :use2, :stayB, null,
    :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('useUuid', :use2, 'issueUuid', 'no-es-uuid', 'stayUuid', :stayB, 'usedAt', 1792503600000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'uBad2') = 'REJECTED/issueUuid_invalido', 'un issueUuid mal formado se rechaza sin error');
select pg_temp.mk('uBad3', '0e000000-0000-4000-8000-000000000113', 113, 'SPECIAL_TICKET_USED', 'SPECIAL_TICKET', :use2, :stayA, null,
    :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('useUuid', :use2, 'issueUuid', :tick2, 'stayUuid', :stayB, 'usedAt', 1792503600000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'uBad3') = 'REJECTED/stayUuid_invalido', 'stayUuid distinto del de la envoltura se rechaza');
select pg_temp.mk('uBad4', '0e000000-0000-4000-8000-000000000114', 114, 'SPECIAL_TICKET_USED', 'SPECIAL_TICKET', :use2, :stayB, null,
    :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('useUuid', :use2, 'issueUuid', :tick2, 'stayUuid', :stayB, 'usedAt', 'ayer'));
select pg_temp.ok(pg_temp.sn(:dev1, 'uBad4') = 'REJECTED/usedAt_invalido', 'una fecha de uso que no es un instante se rechaza');
select pg_temp.mk('uBad5', '0e000000-0000-4000-8000-000000000115', 115, 'SPECIAL_TICKET_USED', 'STAY', :use2, :stayB, null,
    :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('useUuid', :use2, 'issueUuid', :tick2, 'stayUuid', :stayB, 'usedAt', 1792503600000::bigint));
select pg_temp.ok(pg_temp.sn(:dev1, 'uBad5') = 'REJECTED/entityType_invalido', 'un entityType distinto de SPECIAL_TICKET se rechaza');

-- ───────────────────────── 5. Orden de llegada ─────────────────────────

select pg_temp.use('uEarly', '0e000000-0000-4000-8000-000000000121', 121, :use2, '7e000000-0000-4000-8000-0000000000ee',
    :stayB, :dev1, null, 1792503600000);
select pg_temp.ok(pg_temp.sn(:dev1, 'uEarly') = 'DEFERRED/ticket_aun_no_recibido', 'el uso de un ticket que aún no llegó se difiere');
select pg_temp.use('uNoStay', '0e000000-0000-4000-8000-000000000122', 122, :use3, :tick2,
    '50000000-0000-4000-8000-0000000000ee', :dev1, null, 1792503600000);
select pg_temp.ok(pg_temp.sn(:dev1, 'uNoStay') = 'DEFERRED/estancia_aun_no_recibida', 'el uso en una estancia que aún no llegó se difiere');
reset role;
select pg_temp.ok(not exists (select 1 from public.operation where id in ('0e000000-0000-4000-8000-000000000121',
                                                                         '0e000000-0000-4000-8000-000000000122')),
    'lo diferido no se guarda: se reintenta con el mismo operationId');
set role authenticated;
select pg_temp.login(:emp1);

-- ───────────────────────── 6. Conflictos que se guardan para revisión ─────────────────────────

-- Segundo uso de un ticket de un solo uso (en otra estancia): ya ocurrió, se cuenta y se revisa.
select pg_temp.use('u2', '0e000000-0000-4000-8000-000000000131', 131, :use2, :tick1, :stayB, :dev1, null, 1792504000000);
select pg_temp.ok(pg_temp.sn(:dev1, 'u2') = 'CONFLICT/usos_por_encima_del_maximo', 'un uso por encima del máximo queda en conflicto');
-- Mismo ticket en la misma estancia otra vez.
select pg_temp.use('uSame', '0e000000-0000-4000-8000-000000000132', 132, :use3, :tick1, :stayA, :dev1, null, 1792504000000);
select pg_temp.ok(pg_temp.sn(:dev1, 'uSame') = 'REJECTED/ticket_ya_usado_en_esta_estancia', 'el mismo ticket dos veces en una estancia se rechaza');

-- Anulación del ticket ilimitado y un uso posterior.
select pg_temp.login(:owner);
select pg_temp.mk('tv2', '0e000000-0000-4000-8000-000000000141', 141, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET', :tick2, null, null,
    :dev1, null, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', :tick2, 'voidedAt', 1792505000000::bigint, 'reason', 'PRUEBA mal emitido'));
select pg_temp.ok(pg_temp.st(:dev1, 'tv2') = 'ACCEPTED', 'la anulación del ticket por el dueño se acepta');
select pg_temp.login(:emp1);
select pg_temp.use('u3', '0e000000-0000-4000-8000-000000000142', 142, :use3, :tick2, :stayA, :dev1, null, 1792504500000);
select pg_temp.ok(pg_temp.sn(:dev1, 'u3') = 'ACCEPTED/', 'un uso anterior a la anulación se acepta');
select pg_temp.use('u4', '0e000000-0000-4000-8000-000000000143', 143, :use4, :tick2, :stayC, :dev1, null, 1792506000000);
select pg_temp.ok(pg_temp.sn(:dev1, 'u4') = 'CONFLICT/uso_de_ticket_anulado', 'un uso posterior a la anulación queda en conflicto');
reset role;
select pg_temp.ok((select count(*) from public.special_ticket_use) = 4, 'los usos en conflicto también se cuentan');
select pg_temp.ok((select count(*) from public.incident where type = 'SPECIAL_TICKET_OVERUSED'
                     and operation_id = '0e000000-0000-4000-8000-000000000131') = 1
              and (select count(*) from public.incident where type = 'SPECIAL_TICKET_USED_AFTER_VOID'
                     and operation_id = '0e000000-0000-4000-8000-000000000143') = 1,
    'cada conflicto deja su incidencia');

-- ───────────────────────── 7. RLS ─────────────────────────

set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.ok((select count(*) from public.special_ticket_use) = 0, 'otro trabajador no ve los usos que no envió');
select pg_temp.login(:emp1);
select pg_temp.ok((select count(*) from public.special_ticket_use) = 4, 'quien los envió los ve');
select pg_temp.login(:owner);
select pg_temp.ok((select count(*) from public.special_ticket_use) = 4, 'el dueño ve todos');
reset role;

-- ───────────────────────── 8. Lo anterior sigue igual ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(pg_temp.st(:dev1, 'entA') = 'DUPLICATE', 'un ingreso v1 reenviado sigue respondiendo DUPLICATE');
select pg_temp.ok(pg_temp.st(:dev1, 'tick1') = 'DUPLICATE', 'una emisión v2 reenviada sigue respondiendo DUPLICATE');
reset role;

-- ───────────────────────── 9. Inmutabilidad, también para service_role ─────────────────────────

set role service_role;
select pg_temp.throws($$update public.special_ticket_use set used_at = now()$$, 'un uso no se modifica', '42501');
select pg_temp.throws($$delete from public.special_ticket_use$$, 'service_role no borra usos', '42501');
select pg_temp.throws($$truncate public.special_ticket_use cascade$$, 'service_role no vacía los usos', '42501');
reset role;

select format('%s pruebas pasaron', current_setting('t.n')) as resultado;
rollback;
