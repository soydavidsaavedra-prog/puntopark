-- Pruebas de las migraciones de la fase 4: RLS por rol, unicidad,
-- inmutabilidad, auditoría e idempotencia de la ingesta.
--
-- Se ejecuta con psql como `postgres` (dueño de las tablas). Todo ocurre en
-- una transacción que termina en ROLLBACK: no deja datos. Los usuarios son
-- de prueba (dominio .invalid) y se crean y desaparecen aquí mismo.
--
--   psql "$DB_URL" -v ON_ERROR_STOP=1 -f supabase/tests/01_seguridad_y_sincronizacion.sql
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

-- Espera que la sentencia falle (opcionalmente con un SQLSTATE concreto).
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

-- Operación con la forma de SyncOperationEntity (Room).
create function pg_temp.op(op_id uuid, seq int, typ text, ent_type text, ent uuid, stay uuid, cause uuid,
                           dev uuid, actor text, auth text, payload jsonb) returns jsonb language sql as $$
    select jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', cause, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', null, 'authorization', auth, 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792500000000::bigint)
$$;

create function pg_temp.entry(stay uuid, code text, plate text, reason text default null) returns jsonb language sql as $$
    select jsonb_build_object('stayUuid', stay, 'publicCode', code, 'plate', plate, 'plateRaw', plate,
        'entryAt', 1792500000000::bigint, 'tariffVersion', 1,
        'tariffSnapshot', 'v=1;id=1;ver=1;name=PRUEBA;mode=PER_MINUTE;price=30', 'duplicateReason', reason)
$$;

create function pg_temp.pay(pay uuid, stay uuid, amount int, kind text, verif text, ikey text) returns jsonb language sql as $$
    select jsonb_build_object('paymentUuid', pay, 'stayUuid', stay, 'amountClp', amount,
        'methodName', case kind when 'CASH' then 'Efectivo' else 'Transferencia' end, 'methodKind', kind,
        'verification', verif, 'reference', null, 'paidAt', 1792503600000::bigint, 'idempotencyKey', ikey)
$$;

create function pg_temp.close(stay uuid, total int, paid int, pay uuid) returns jsonb language sql as $$
    select jsonb_build_object('stayUuid', stay, 'exitAt', 1792503600000::bigint, 'totalClp', total,
        'paidClp', paid, 'balanceClp', total - paid, 'chargeBreakdown', '60 min x $30', 'paymentUuid', pay)
$$;

create function pg_temp.status_of(res jsonb) returns text language sql as $$ select res -> 0 ->> 'status' $$;

-- ───────────────────────── Datos de prueba ─────────────────────────

-- Identificadores fijos para leer las pruebas con facilidad.
\set owner      '''a0000000-0000-4000-8000-000000000001'''
\set super      '''a0000000-0000-4000-8000-000000000002'''
\set emp1       '''a0000000-0000-4000-8000-000000000003'''
\set emp2       '''a0000000-0000-4000-8000-000000000004'''
\set inactive   '''a0000000-0000-4000-8000-000000000005'''
\set noprofile  '''a0000000-0000-4000-8000-000000000006'''
\set dev1       '''d0000000-0000-4000-8000-000000000001'''
\set dev2       '''d0000000-0000-4000-8000-000000000002'''
\set stayA      '''50000000-0000-4000-8000-00000000000a'''
\set stayB      '''50000000-0000-4000-8000-00000000000b'''
\set stayC      '''50000000-0000-4000-8000-00000000000c'''
\set payA       '''70000000-0000-4000-8000-00000000000a'''
\set payA2      '''70000000-0000-4000-8000-0000000000a2'''

insert into auth.users (id, email) values
    (:owner, 'dueno.prueba@estacionamiento.invalid'),
    (:super, 'supervisora.prueba@estacionamiento.invalid'),
    (:emp1, 'empleado1.prueba@estacionamiento.invalid'),
    (:emp2, 'empleado2.prueba@estacionamiento.invalid'),
    (:inactive, 'inactivo.prueba@estacionamiento.invalid'),
    (:noprofile, 'sinperfil.prueba@estacionamiento.invalid');

-- Alta inicial del primer dueño: se hace como postgres (SQL Editor), igual que en producción.
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:super, 'PRUEBA Supervisora', 'SUPERVISOR', true),
    (:emp1, 'PRUEBA Empleado 1', 'EMPLOYEE', true),
    (:emp2, 'PRUEBA Empleado 2', 'EMPLOYEE', true),
    (:inactive, 'PRUEBA Inactivo', 'EMPLOYEE', false);

-- ───────────────────────── 1. Acceso anónimo: denegado ─────────────────────────

set role anon;
select set_config('request.jwt.claims', '{"role":"anon"}', false);
select pg_temp.throws('select 1 from public.' || t, 'anon no puede leer ' || t, '42501')
  from unnest(array['profile', 'device', 'tariff', 'tariff_version', 'payment_method', 'operation', 'stay',
                    'payment', 'authorization_rule', 'authorization_request', 'incident', 'audit_log']) t;
select pg_temp.throws($$select public.ingest_operations('d0000000-0000-4000-8000-000000000001', '[]')$$,
                      'anon no puede llamar ingest_operations', '42501');
select pg_temp.throws($$select public.register_device('d0000000-0000-4000-8000-000000000009', 'x')$$,
                      'anon no puede registrar dispositivos', '42501');
reset role;

-- ───────────────────────── 2. Cuenta sin perfil o inactiva ─────────────────────────

set role authenticated;
select pg_temp.login(:noprofile);
select pg_temp.ok((select count(*) from public.profile) = 0, 'sin perfil no ve perfiles');
select pg_temp.ok((select count(*) from public.tariff) = 0, 'sin perfil no ve tarifas');
select pg_temp.throws($$select public.register_device('d0000000-0000-4000-8000-000000000009', 'x')$$,
                      'sin perfil no registra dispositivos', '42501');

select pg_temp.login(:inactive);
select pg_temp.ok((select count(*) from public.payment_method) = 0, 'inactivo no ve configuración');
select pg_temp.throws($$select public.ingest_operations('d0000000-0000-4000-8000-000000000001', '[]')$$,
                      'inactivo no puede sincronizar', '42501');
reset role;

-- ───────────────────────── 3. Configuración: solo el dueño ─────────────────────────

set role authenticated;
select pg_temp.login(:owner);
insert into public.tariff (id, name) values ('7a000000-0000-4000-8000-000000000001', 'PRUEBA Por minuto');
insert into public.tariff_version (tariff_id, version, mode, unit_price_clp, unit_minutes, fraction_minutes,
    grace_minutes, grace_mode, rounding_step, rounding, valid_from, created_by)
values ('7a000000-0000-4000-8000-000000000001', 1, 'PER_MINUTE', 30, 1, 1, 5, 'FREE_WITHIN_THEN_FULL', 10, 'UP',
        now(), :owner);
insert into public.payment_method (name, kind) values ('PRUEBA-T Efectivo', 'CASH'), ('PRUEBA-T Transferencia', 'ELECTRONIC');
select pg_temp.ok((select count(*) from public.tariff_version) = 1, 'el dueño crea tarifas y versiones');
select pg_temp.throws($$insert into public.tariff_version (tariff_id, version, mode, unit_price_clp, unit_minutes,
    fraction_minutes, grace_minutes, grace_mode, rounding_step, rounding, valid_from, created_by)
    values ('7a000000-0000-4000-8000-000000000001', 1, 'FLAT', 1000, 1, 1, 0, 'ALWAYS_DEDUCTED', 1, 'UP', now(),
            'a0000000-0000-4000-8000-000000000001')$$,
    'no se repite una versión de tarifa', '23505');
select pg_temp.throws($$update public.tariff_version set unit_price_clp = 1$$,
    'una versión de tarifa no se edita (ni el dueño)', '42501');
select pg_temp.throws($$insert into public.tariff_version (tariff_id, version, mode, unit_price_clp, unit_minutes,
    fraction_minutes, grace_minutes, grace_mode, rounding_step, rounding, valid_from, created_by)
    values ('7a000000-0000-4000-8000-000000000001', 2, 'FLAT', 1000, 1, 1, 0, 'ALWAYS_DEDUCTED', 1, 'UP', now(),
            'a0000000-0000-4000-8000-000000000003')$$,
    'el dueño no puede firmar una versión a nombre de otro', '42501');

select pg_temp.login(:emp1);
select pg_temp.ok((select count(*) from public.tariff_version) = 1, 'el empleado lee las tarifas');
select pg_temp.throws($$insert into public.tariff (name) values ('PRUEBA pirata')$$,
    'el empleado no crea tarifas', '42501');
select pg_temp.throws($$insert into public.profile (id, display_name, role)
    values ('a0000000-0000-4000-8000-000000000006', 'x', 'OWNER')$$, 'el empleado no crea perfiles', '42501');
update public.profile set role = 'OWNER' where id = :emp1;
select pg_temp.ok((select role from public.profile where id = :emp1) = 'EMPLOYEE',
    'el empleado no puede subir su propio rol');
select pg_temp.ok((select count(*) from public.profile) = 1, 'el empleado solo ve su perfil');

select pg_temp.login(:super);
select pg_temp.ok((select count(*) from public.profile) = 5, 'la supervisora ve todos los perfiles');
update public.payment_method set kind = 'CASH' where name like 'PRUEBA-T%';
select pg_temp.ok((select count(*) from public.payment_method where name like 'PRUEBA-T%' and kind = 'CASH') = 1,
    'la supervisora no modifica la configuración');
reset role;

-- ───────────────────────── 4. Dispositivos ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(public.register_device(:dev1, 'PRUEBA Teléfono 1') ->> 'status' = 'REGISTERED', 'empleado 1 registra su teléfono');
select pg_temp.ok(public.register_device(:dev1, 'PRUEBA Teléfono 1') ->> 'status' = 'ALREADY_REGISTERED', 'registrar dos veces es idempotente');
select pg_temp.ok((select registered_by from public.device where id = :dev1) = :emp1, 'el registro queda a nombre de la sesión');
select pg_temp.login(:emp2);
select pg_temp.ok(public.register_device(:dev2, 'PRUEBA Teléfono 2') ->> 'status' = 'REGISTERED', 'empleado 2 registra otro teléfono');
select pg_temp.throws($$select public.ingest_operations('d0000000-0000-4000-8000-000000000099', '[]')$$,
    'no se sincroniza desde un teléfono no registrado', '42501');
reset role;

-- ───────────────────────── 5. Escritura directa prohibida ─────────────────────────

set role authenticated;
select pg_temp.login(:owner);
select pg_temp.throws($$insert into public.stay (id, public_code, plate, plate_raw, entry_at, tariff_version,
    tariff_snapshot, entry_device_id, entry_operation_id) values (gen_random_uuid(), 'ABCDEFGH', 'X', 'X', now(), 1,
    'v=1', 'd0000000-0000-4000-8000-000000000001', gen_random_uuid())$$,
    'ni el dueño inserta estancias directamente', '42501');
select pg_temp.throws($$insert into public.operation (id) values (gen_random_uuid())$$,
    'nadie inserta operaciones directamente', '42501');
select pg_temp.throws($$delete from public.payment_method$$, 'nadie borra por la API', '42501');
reset role;

-- ───────────────────────── 6. Ingesta: entrada, cobro y salida ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select set_config('t.r', public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000001', 1, 'STAY_ENTRY_REGISTERED', 'STAY', :stayA, :stayA, null,
               :dev1, :emp1, 'NOT_REQUIRED', pg_temp.entry(:stayA, 'ABCD2345', 'BBCL12')),
    pg_temp.op('0e000000-0000-4000-8000-000000000002', 2, 'PAYMENT_REGISTERED', 'PAYMENT', :payA, :stayA,
               '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'NOT_REQUIRED',
               pg_temp.pay(:payA, :stayA, 1800, 'CASH', 'CASH_RECEIVED', 'k-a')),
    pg_temp.op('0e000000-0000-4000-8000-000000000003', 3, 'STAY_CLOSED', 'STAY', :stayA, :stayA,
               '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'NOT_REQUIRED',
               pg_temp.close(:stayA, 1800, 1800, :payA))))::text, false);
select pg_temp.ok((select bool_and(e ->> 'status' = 'ACCEPTED') from jsonb_array_elements(current_setting('t.r')::jsonb) e),
    'entrada, cobro y salida aceptados');
select pg_temp.ok((select status = 'CLOSED' and total_clp = 1800 and paid_clp = 1800 and entry_user_id = :emp1
                     and exit_user_id = :emp1 from public.stay where id = :stayA), 'la estancia queda cerrada con sus importes');
select pg_temp.ok((select verification = 'CASH_RECEIVED' and user_id = :emp1 from public.payment where id = :payA),
    'el cobro en efectivo queda como efectivo recibido, a nombre de quien sincroniza');

-- Reintento del lote completo (p. ej. se cortó la red antes de la respuesta).
select pg_temp.ok((select bool_and(e ->> 'status' = 'DUPLICATE') from jsonb_array_elements(public.ingest_operations(:dev1,
    jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000001', 1, 'STAY_ENTRY_REGISTERED', 'STAY', :stayA, :stayA, null,
               :dev1, :emp1, 'NOT_REQUIRED', pg_temp.entry(:stayA, 'ABCD2345', 'BBCL12')),
    pg_temp.op('0e000000-0000-4000-8000-000000000002', 2, 'PAYMENT_REGISTERED', 'PAYMENT', :payA, :stayA,
               '0e000000-0000-4000-8000-000000000001', :dev1, :emp1, 'NOT_REQUIRED',
               pg_temp.pay(:payA, :stayA, 1800, 'CASH', 'CASH_RECEIVED', 'k-a'))))) e),
    'un reenvío responde DUPLICATE');
reset role;
select pg_temp.ok((select count(*) from public.payment where stay_id = :stayA) = 1
              and (select count(*) from public.operation) = 3, 'el reenvío no duplica cobros ni operaciones');

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000001', 1, 'STAY_ENTRY_REGISTERED', 'STAY', :stayA, :stayA, null,
               :dev1, :emp1, 'NOT_REQUIRED', pg_temp.entry(:stayA, 'ABCD2345', 'OTRA99'))))) = 'REJECTED',
    'el mismo operationId con otro contenido se rechaza');

-- El payload también puede llegar como el texto JSON guardado en Room.
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000004', 4, 'STAY_ENTRY_REGISTERED', 'STAY', :stayB, :stayB, null,
               :dev1, null, 'NOT_REQUIRED', to_jsonb(pg_temp.entry(:stayB, 'BCDE3456', 'CCDF34')::text))))) = 'ACCEPTED',
    'acepta payload como texto JSON (formato de Room)');
reset role;
select pg_temp.ok((select actor_user_id is null and submitted_by = :emp1 from public.operation
                   where id = '0e000000-0000-4000-8000-000000000004'),
    'autor pendiente (null) queda desconocido; quien envió queda registrado');

-- ───────────────────────── 7. Lo que el teléfono no puede afirmar ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000005', 5, 'STAY_ENTRY_REGISTERED', 'STAY', :stayC, :stayC, null,
               :dev1, :emp2, 'NOT_REQUIRED', pg_temp.entry(:stayC, 'CDEF4567', 'DDGH56'))))) = 'DEFERRED',
    'una operación a nombre de otro usuario no se acepta (queda para cuando él sincronice)');
select pg_temp.ok(not exists (select 1 from public.stay where id = :stayC), 'y no se guarda nada');

select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000006', 6, 'PAYMENT_REGISTERED', 'PAYMENT', '70000000-0000-4000-8000-0000000000b1',
               :stayB, null, :dev1, :emp1, 'NOT_REQUIRED',
               pg_temp.pay('70000000-0000-4000-8000-0000000000b1', :stayB, 900, 'ELECTRONIC', 'VERIFIED', 'k-b'))))) = 'REJECTED',
    'el teléfono no puede declarar un pago electrónico como verificado');
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000007', 7, 'PAYMENT_REGISTERED', 'PAYMENT', '70000000-0000-4000-8000-0000000000b2',
               :stayB, null, :dev1, :emp1, 'NOT_REQUIRED',
               pg_temp.pay('70000000-0000-4000-8000-0000000000b2', :stayB, 900, 'ELECTRONIC', 'DECLARED_UNVERIFIED', 'k-b2'))))) = 'ACCEPTED',
    'un pago electrónico declarado se acepta como no verificado');

select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000008', 8, 'STAY_VOIDED', 'STAY', :stayB, :stayB, null,
               :dev1, :emp1, 'AUTHORIZED', jsonb_build_object('stayUuid', :stayB, 'voidedAt', 1792503600000, 'reason', 'prueba'))))) = 'REJECTED',
    'una anulación que dice estar autorizada sin solicitud en el servidor se rechaza');
reset role;
select pg_temp.ok((select status from public.stay where id = :stayB) = 'ACTIVE', 'y la estancia sigue activa');

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000009', 9, 'STAY_ENTRY_REGISTERED', 'STAY', '50000000-0000-4000-8000-0000000000dd',
               '50000000-0000-4000-8000-0000000000dd', null, :dev2, :emp1, 'NOT_REQUIRED',
               pg_temp.entry('50000000-0000-4000-8000-0000000000dd', 'DEFG5678', 'EEJK78'))))) = 'REJECTED',
    'una operación de otro teléfono dentro del lote se rechaza');

select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000010', 10, 'PAYMENT_REGISTERED', 'PAYMENT', '70000000-0000-4000-8000-0000000000c1',
               '50000000-0000-4000-8000-0000000000ee', null, :dev1, :emp1, 'NOT_REQUIRED',
               pg_temp.pay('70000000-0000-4000-8000-0000000000c1', '50000000-0000-4000-8000-0000000000ee', 500, 'CASH', 'CASH_RECEIVED', 'k-c'))))) = 'DEFERRED',
    'un cobro de una estancia que aún no llegó queda para reintentar');
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, '[{"operationId":"no-es-uuid"}]'::jsonb)) = 'REJECTED',
    'una operación mal formada se rechaza sin detener el lote');
reset role;

-- ───────────────────────── 8. Conflictos entre teléfonos ─────────────────────────

set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev2, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000020', 1, 'PAYMENT_REGISTERED', 'PAYMENT', :payA2, :stayA, null,
               :dev2, :emp2, 'NOT_REQUIRED', pg_temp.pay(:payA2, :stayA, 1800, 'CASH', 'CASH_RECEIVED', 'k-a2'))))) = 'CONFLICT',
    'el mismo ticket cobrado en otro teléfono queda en conflicto');
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev2, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000021', 2, 'STAY_CLOSED', 'STAY', :stayA, :stayA, null,
               :dev2, :emp2, 'NOT_REQUIRED', pg_temp.close(:stayA, 2100, 2100, :payA2))))) = 'CONFLICT',
    'un segundo cierre de la misma estancia queda en conflicto');
reset role;
select pg_temp.ok((select count(*) from public.payment where stay_id = :stayA) = 2,
    'el segundo cobro se conserva (es dinero real), no se borra');
select pg_temp.ok((select total_clp from public.stay where id = :stayA) = 1800,
    'el segundo cierre no cambia los importes del primero');
select pg_temp.ok((select count(*) from public.incident where stay_id = :stayA and type in ('POSSIBLE_DOUBLE_CHARGE', 'DOUBLE_CLOSE')) = 2,
    'cada conflicto genera una incidencia');

set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev2, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000022', 3, 'STAY_ENTRY_REGISTERED', 'STAY', '50000000-0000-4000-8000-0000000000f1',
               '50000000-0000-4000-8000-0000000000f1', null, :dev2, :emp2, 'NOT_REQUIRED',
               pg_temp.entry('50000000-0000-4000-8000-0000000000f1', 'BCDE3456', 'FFKL90'))))) = 'CONFLICT',
    'un código de ticket repetido en otro teléfono se acepta con incidencia');
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev2, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000023', 4, 'STAY_ENTRY_REGISTERED', 'STAY', '50000000-0000-4000-8000-0000000000f2',
               '50000000-0000-4000-8000-0000000000f2', null, :dev2, :emp2, 'NOT_REQUIRED',
               pg_temp.entry('50000000-0000-4000-8000-0000000000f2', 'BCDE3456', 'GGMN12'))))) = 'REJECTED',
    'un código repetido en el mismo teléfono se rechaza (unicidad por dispositivo)');
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev2, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000024', 5, 'PAYMENT_REGISTERED', 'PAYMENT', '70000000-0000-4000-8000-0000000000f3',
               '50000000-0000-4000-8000-0000000000f1', null, :dev2, :emp2, 'NOT_REQUIRED',
               pg_temp.pay('70000000-0000-4000-8000-0000000000f3', '50000000-0000-4000-8000-0000000000f1', 700, 'CASH', 'CASH_RECEIVED', 'k-a'))))) = 'REJECTED',
    'una clave de idempotencia de cobro repetida se rechaza');
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev2, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000025', 1, 'STAY_ENTRY_REGISTERED', 'STAY', '50000000-0000-4000-8000-0000000000f4',
               '50000000-0000-4000-8000-0000000000f4', null, :dev2, :emp2, 'NOT_REQUIRED',
               pg_temp.entry('50000000-0000-4000-8000-0000000000f4', 'HJKM2345', 'HHPQ34'))))) = 'REJECTED',
    'un número de secuencia repetido del mismo teléfono se rechaza');
reset role;

-- ───────────────────────── 9. Acciones sensibles y autorizaciones ─────────────────────────

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000030', 11, 'STAY_PLATE_CORRECTED', 'STAY', :stayB, :stayB, null,
               :dev1, :emp1, 'REQUIRED_NOT_REQUESTED',
               jsonb_build_object('stayUuid', :stayB, 'plateBefore', 'CCDF34', 'plateAfter', 'CCDF35',
                                  'plateAfterRaw', 'CC DF 35', 'reason', 'error de tecleo'))))) = 'CONFLICT',
    'una corrección hecha sin flujo de autorización (fase 3) se registra en conflicto');
reset role;
select pg_temp.ok((select plate from public.stay where id = :stayB) = 'CCDF35'
              and exists (select 1 from public.incident where stay_id = :stayB and type = 'UNAUTHORIZED_PLATE_CORRECTION'),
    'refleja lo ocurrido en el teléfono y abre una incidencia');

set role authenticated;
select pg_temp.login(:emp1);
select pg_temp.ok(public.request_authorization('aa000000-0000-4000-8000-000000000001', 'STAY_VOID', :stayB, null,
    'cliente se fue sin estacionar', '{}', :dev1) ->> 'status' = 'PENDING_AUTHORIZATION', 'el empleado pide una anulación');
select pg_temp.ok((select requested_by from public.authorization_request where id = 'aa000000-0000-4000-8000-000000000001') = :emp1,
    'la solicitud queda a nombre de la sesión');
select pg_temp.throws($$select public.decide_authorization('aa000000-0000-4000-8000-000000000001', 'AUTHORIZED')$$,
    'el empleado no decide solicitudes', '42501');
select pg_temp.throws($$update public.authorization_request set status = 'AUTHORIZED'$$,
    'nadie cambia una solicitud directamente', '42501');

select pg_temp.login(:super);
select pg_temp.throws($$select public.decide_authorization('aa000000-0000-4000-8000-000000000001', 'AUTHORIZED')$$,
    'la supervisora no decide mientras el dueño no lo habilite (P7)', '42501');
select pg_temp.login(:owner);
insert into public.authorization_rule (request_type, supervisor_may_decide, updated_by) values ('STAY_VOID', true, :owner);
select pg_temp.login(:super);
select pg_temp.ok(public.decide_authorization('aa000000-0000-4000-8000-000000000001', 'AUTHORIZED', 'ok') ->> 'status' = 'AUTHORIZED',
    'con la regla habilitada, la supervisora autoriza');
select pg_temp.ok((select decided_by from public.authorization_request where id = 'aa000000-0000-4000-8000-000000000001') = :super,
    'la autorización queda a nombre de quien la otorgó');
select pg_temp.throws($$select public.decide_authorization('aa000000-0000-4000-8000-000000000001', 'REJECTED')$$,
    'una solicitud decidida no se vuelve a decidir', '23514');
select pg_temp.ok(public.request_authorization('aa000000-0000-4000-8000-000000000002', 'EXIT_WITH_BALANCE', :stayB, null,
    'prueba de autoaprobación', '{"maxBalanceClp": 1000}') ->> 'status' = 'PENDING_AUTHORIZATION', 'la supervisora también puede pedir');
select pg_temp.throws($$select public.decide_authorization('aa000000-0000-4000-8000-000000000002', 'AUTHORIZED')$$,
    'nadie aprueba su propia solicitud', '42501');

select pg_temp.login(:emp1);
select pg_temp.ok(pg_temp.status_of(public.ingest_operations(:dev1, jsonb_build_array(
    pg_temp.op('0e000000-0000-4000-8000-000000000031', 12, 'STAY_VOIDED', 'STAY', :stayB, :stayB, null,
               :dev1, :emp1, 'AUTHORIZED', jsonb_build_object('stayUuid', :stayB, 'voidedAt', 1792503600000, 'reason', 'autorizada',
               'authorizationRequestId', 'aa000000-0000-4000-8000-000000000001'))))) = 'ACCEPTED',
    'con la autorización en el servidor, la anulación se acepta');
reset role;
select pg_temp.ok((select status from public.stay where id = :stayB) = 'VOIDED', 'la estancia queda anulada');

-- ───────────────────────── 10. Qué ve cada rol ─────────────────────────

set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.ok(not exists (select 1 from public.payment where user_id = :emp1), 'empleado 2 no ve cobros de empleado 1');
select pg_temp.ok(not exists (select 1 from public.stay where id = :stayB), 'empleado 2 no ve estancias cerradas o anuladas ajenas');
select pg_temp.ok(exists (select 1 from public.stay where status = 'ACTIVE'), 'empleado 2 ve las estancias activas (para dar salida)');
select pg_temp.ok(not exists (select 1 from public.operation where submitted_by <> :emp2), 'empleado 2 solo ve sus operaciones');
select pg_temp.ok((select count(*) from public.incident) = 0, 'empleado 2 no ve incidencias generadas por el servidor');
select pg_temp.ok((select count(*) from public.audit_log) = 0, 'empleado 2 no ve la auditoría');

select pg_temp.login(:super);
select pg_temp.ok((select count(*) from public.incident) >= 4, 'la supervisora ve las incidencias');
select pg_temp.ok((select count(*) from public.audit_log) = 0, 'la supervisora no ve la auditoría');
select pg_temp.ok(public.resolve_incident((select id from public.incident where type = 'DOUBLE_CLOSE'), 'revisado con caja')
                  ->> 'status' = 'RESOLVED', 'la supervisora resuelve una incidencia');
select pg_temp.ok((select resolved_by from public.incident where type = 'DOUBLE_CLOSE') = :super, 'a su nombre');

select pg_temp.login(:emp1);
select pg_temp.throws($$select public.resolve_incident((select id from public.incident limit 1), 'x x x')$$,
    'el empleado no resuelve incidencias', '42501');

select pg_temp.login(:owner);
select pg_temp.ok((select count(*) from public.payment) = 3, 'el dueño ve todos los cobros');
select pg_temp.ok((select count(*) from public.audit_log where table_name = 'stay' and actor_id = :emp1) >= 2,
    'la auditoría registra quién hizo cada cambio');
select pg_temp.throws($$update public.profile set role = 'EMPLOYEE' where id = 'a0000000-0000-4000-8000-000000000001'$$,
    'el único dueño no puede quitarse el rol', '23514');
reset role;

-- ───────────────────────── 11. Inmutabilidad, también para service_role ─────────────────────────

set role service_role;
select pg_temp.throws($$update public.payment set amount_clp = 1 where id = 'a0000000-0000-4000-8000-000000000000'
                        or true$$, 'el monto de un cobro no se modifica', '42501');
select pg_temp.throws($$update public.stay set total_clp = 1 where id = '50000000-0000-4000-8000-00000000000a'$$,
    'el total de una estancia cerrada no se modifica', '42501');
select pg_temp.throws($$delete from public.payment$$, 'service_role no borra cobros', '42501');
select pg_temp.throws($$delete from public.operation$$, 'service_role no borra operaciones', '42501');
select pg_temp.throws($$truncate public.audit_log$$, 'service_role no vacía la auditoría', '42501');
select pg_temp.throws($$update public.audit_log set actor_id = null$$, 'la auditoría no se modifica', '42501');
select pg_temp.throws($$update public.payment set verification = 'VERIFIED' where id = '70000000-0000-4000-8000-00000000000a'$$,
    'un pago en efectivo no pasa a verificado', '23514');
update public.payment set verification = 'VERIFIED' where id = '70000000-0000-4000-8000-0000000000b2';
select pg_temp.ok((select verification from public.payment where id = '70000000-0000-4000-8000-0000000000b2') = 'VERIFIED',
    'un pago electrónico declarado sí puede pasar a verificado (fase 6)');
reset role;

select pg_temp.throws($$delete from public.stay$$, 'ni postgres borra estancias', '42501');

-- ───────────────────────── 12. Denegar por defecto también en tablas futuras ─────────────────────────

create table public.zz_tabla_futura (x int);
set role authenticated;
select pg_temp.login(:owner);
select pg_temp.throws($$select * from public.zz_tabla_futura$$,
    'una tabla nueva no queda expuesta a la API sin permisos explícitos', '42501');
reset role;

select format('%s pruebas pasaron', current_setting('t.n')) as resultado;
rollback;
