-- Pruebas de lo que el panel web (web/) da por hecho sobre RLS y las funciones del
-- servidor. El panel no tiene permisos propios: consulta con la sesión de quien
-- navega. Si una de estas reglas cambia, hay que revisar web/lib/modules.ts
-- (alcance por rol) y las pantallas que muestran cifras.
--
-- Igual que 01-04: psql como `postgres`, todo en una transacción con ROLLBACK y
-- datos sintéticos PRUEBA. No toca ninguna base remota.
--
--   psql "$DB_URL" -v ON_ERROR_STOP=1 -f supabase/tests/05_panel_web.sql

\set QUIET on
\set ON_ERROR_STOP on
begin;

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
                           actor uuid, payload jsonb) returns jsonb language sql as $$
    select jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', cause, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', null, 'authorization', 'NOT_REQUIRED', 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792500000000::bigint)
$$;

\set owner  '''a5000000-0000-4000-8000-000000000001'''
\set super  '''a5000000-0000-4000-8000-000000000002'''
\set emp    '''a5000000-0000-4000-8000-000000000003'''
\set dev    '''d5000000-0000-4000-8000-000000000001'''
\set active '''55000000-0000-4000-8000-00000000000a'''
\set closed '''55000000-0000-4000-8000-00000000000b'''
\set pay    '''75000000-0000-4000-8000-00000000000b'''
\set req    '''a7000000-0000-4000-8000-000000000001'''
\set req2   '''a7000000-0000-4000-8000-000000000002'''

insert into auth.users (id, email) values
    (:owner, 'dueno.panel@estacionamiento.invalid'),
    (:super, 'supervisora.panel@estacionamiento.invalid'),
    (:emp, 'empleado.panel@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:super, 'PRUEBA Supervisora', 'SUPERVISOR', true),
    (:emp, 'PRUEBA Empleado', 'EMPLOYEE', true);

-- ───────────────────────── Datos: una estadía dentro y otra cerrada con cobro ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(public.register_device(:dev, 'PRUEBA Teléfono panel') ->> 'status' = 'REGISTERED', 'empleado registra su teléfono');
select pg_temp.ok((select bool_and(r ->> 'status' = 'ACCEPTED') from jsonb_array_elements(public.ingest_operations(:dev, jsonb_build_array(
    pg_temp.op('05000000-0000-4000-8000-000000000001', 1, 'STAY_ENTRY_REGISTERED', 'STAY', :active, :active, null, :dev, :emp,
        jsonb_build_object('stayUuid', :active, 'publicCode', 'PANE2345', 'plate', 'PNLA11', 'plateRaw', 'PNLA11',
            'entryAt', 1792500000000::bigint, 'tariffVersion', 1,
            'tariffSnapshot', 'v=1;name=PRUEBA+Camion;mode=PER_BLOCK;price=1500;unit=30;qm=TRUCK', 'duplicateReason', null)),
    pg_temp.op('05000000-0000-4000-8000-000000000002', 2, 'STAY_ENTRY_REGISTERED', 'STAY', :closed, :closed, null, :dev, :emp,
        jsonb_build_object('stayUuid', :closed, 'publicCode', 'PANF3456', 'plate', 'PNLB22', 'plateRaw', 'PNLB22',
            'entryAt', 1792500000000::bigint, 'tariffVersion', 1,
            'tariffSnapshot', 'v=1;name=PRUEBA;mode=PER_BLOCK;price=900;unit=30', 'duplicateReason', null)),
    pg_temp.op('05000000-0000-4000-8000-000000000003', 3, 'PAYMENT_REGISTERED', 'PAYMENT', :pay, :closed,
        '05000000-0000-4000-8000-000000000002', :dev, :emp,
        jsonb_build_object('paymentUuid', :pay, 'stayUuid', :closed, 'amountClp', 900, 'methodName', 'Efectivo',
            'methodKind', 'CASH', 'verification', 'CASH_RECEIVED', 'reference', null, 'paidAt', 1792501800000::bigint,
            'idempotencyKey', 'prueba-panel-k')),
    pg_temp.op('05000000-0000-4000-8000-000000000004', 4, 'STAY_CLOSED', 'STAY', :closed, :closed,
        '05000000-0000-4000-8000-000000000002', :dev, :emp,
        jsonb_build_object('stayUuid', :closed, 'exitAt', 1792501800000::bigint, 'totalClp', 900, 'paidClp', 900,
            'balanceClp', 0, 'chargeBreakdown', '1 bloque', 'paymentUuid', :pay))))) r),
    'entrada, cobro y salida del empleado aceptados');
reset role;
insert into public.incident (type, stay_id, description) values ('MANUAL', :active, 'PRUEBA incidencia del servidor');

-- ───────────────────────── Login: el panel lee el perfil propio ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok((select role = 'EMPLOYEE' from public.profile where id = :emp), 'el empleado lee su perfil (el panel lo rechaza por rol)');
select pg_temp.ok((select count(*) = 1 from public.profile), 'el empleado no ve otros perfiles');
select pg_temp.ok((select count(*) = 0 from public.incident), 'el empleado no ve incidencias que no reportó');

-- ───────────────────────── Supervisora: lectura global desde P14 ─────────────────────────

select pg_temp.login(:super);
select pg_temp.ok((select role = 'SUPERVISOR' from public.profile where id = :super), 'la supervisora lee su perfil');
select pg_temp.ok((select count(*) = 3 from public.profile), 'la supervisora ve el equipo (Configuración)');
select pg_temp.ok((select count(*) = 1 from public.stay where status = 'ACTIVE'), 'la supervisora ve los vehículos dentro (Resumen)');
select pg_temp.ok((select count(*) = 1 from public.stay where status = 'ACTIVE' and tariff_snapshot like '%;qm=TRUCK%'),
    'filtro de modalidad por la marca qm de la instantánea');
select pg_temp.ok((select count(*) = 1 from public.stay where id = :closed), 'la supervisora ve estadías cerradas ajenas (P14)');
select pg_temp.ok((select count(*) = 1 from public.payment where id = :pay), 'la supervisora ve cobros ajenos: el panel le muestra sumas (P14)');
select pg_temp.ok((select count(*) = 0 from public.operation),
    'la supervisora sigue sin ver envíos ajenos (P14 no toca operation)');
select pg_temp.ok((select count(*) = 0 from public.audit_log), 'la supervisora no lee la auditoría (sin error: RLS filtra)');
select pg_temp.ok((select count(*) = 1 from public.incident where status = 'OPEN'), 'la supervisora ve todas las incidencias abiertas');
select pg_temp.ok((select count(*) >= 1 from public.device) and (select count(*) >= 0 from public.payment_method),
    'teléfonos y métodos de pago legibles por el personal');

-- Resolver: la función exige resolución y supervisora o dueño.
select pg_temp.throws($$select public.resolve_incident((select id from public.incident limit 1), ' x ')$$,
    'resolver sin texto suficiente falla', '22023');
select pg_temp.ok(public.resolve_incident((select id from public.incident limit 1), 'PRUEBA revisado') ->> 'status' = 'RESOLVED',
    'la supervisora resuelve una incidencia');
select pg_temp.ok((select resolved_by = :super from public.incident limit 1), 'la resolución queda a su nombre');
select pg_temp.throws($$select public.resolve_incident((select id from public.incident limit 1), 'PRUEBA otra vez')$$,
    'una incidencia resuelta no se vuelve a resolver', '23514');

-- ───────────────────────── Solicitudes: decide el servidor ─────────────────────────

select pg_temp.login(:emp);
select pg_temp.ok(public.request_authorization(:req, 'STAY_VOID', :active, null, 'PRUEBA entró por error') ->> 'status'
    = 'PENDING_AUTHORIZATION', 'el empleado pide anular una estadía');
select pg_temp.login(:super);
select pg_temp.ok((select count(*) = 1 from public.authorization_request where status = 'PENDING_AUTHORIZATION'),
    'la supervisora ve la solicitud pendiente');
select pg_temp.ok((select count(*) = 0 from public.authorization_rule), 'sin reglas: el panel muestra «Solo el dueño»');
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :req, 'AUTHORIZED'),
    'sin regla la supervisora no decide', '42501');
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :req, 'BORRAR'),
    'decisión desconocida rechazada', '22023');
select pg_temp.login(:owner);
select pg_temp.ok(public.request_authorization(:req2, 'EXIT_WITH_BALANCE', :active, null, 'PRUEBA propia', '{"maxBalanceClp": 1000}') ->> 'status'
    = 'PENDING_AUTHORIZATION', 'el dueño también puede pedir');
select pg_temp.ok(public.decide_authorization(:req2, 'AUTHORIZED', 'PRUEBA propia ok') ->> 'status' = 'AUTHORIZED',
    'el dueño decide su propia solicitud (acceso total, 15-12-2026)');
select pg_temp.ok((select decided_by = :owner and requested_by = :owner from public.authorization_request where id = :req2),
    'la autoaprobación del dueño queda a su nombre');
select pg_temp.ok(public.decide_authorization(:req, 'REJECTED', 'PRUEBA no corresponde') ->> 'status' = 'REJECTED',
    'el dueño decide desde el panel');
select pg_temp.ok((select decided_by = :owner and decision_note = 'PRUEBA no corresponde' from public.authorization_request where id = :req),
    'la decisión queda a nombre del dueño con su nota');
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :req, 'AUTHORIZED'),
    'una solicitud ya decidida no se vuelve a decidir (doble envío desde el panel)', '23514');
select pg_temp.ok((select status = 'ACTIVE' from public.stay where id = :active),
    'decidir no cambia la estadía: la app tiene que aplicar la anulación');

-- ───────────────────────── Dueño: vista completa ─────────────────────────

select pg_temp.ok((select count(*) = 2 from public.stay), 'el dueño ve todas las estadías');
select pg_temp.ok((select sum(amount_clp) = 900 from public.payment where status = 'CONFIRMED'), 'el dueño suma los cobros vigentes');
select pg_temp.ok((select count(*) > 0 from public.audit_log), 'el dueño lee la auditoría');
select pg_temp.ok((select count(*) = 4 from public.operation), 'el dueño ve los envíos de los teléfonos');
select pg_temp.throws($$update public.stay set total_clp = 1$$, 'ni el dueño edita estadías desde la API', '42501');
reset role;

-- ───────────────────────── Dueño: concilia su propio cobro ─────────────────────────

-- El cobro de prueba pasa a ser un débito del dueño (directo, sin triggers: solo para la prueba).
set session_replication_role = replica;
update public.payment set user_id = :owner, method_kind = 'ELECTRONIC', method_name = 'Débito',
       verification = 'DECLARED_UNVERIFIED' where id = :pay;
set session_replication_role = origin;
set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok(public.reconcile_payment('a8000000-0000-4000-8000-000000000001', :pay, 'RECEIVED', 'PRUEBA visto') ->> 'result' = 'RECEIVED',
    'la supervisora concilia el cobro del dueño');
reset role;
set session_replication_role = replica;
delete from public.payment_reconciliation where payment_id = :pay;
update public.payment set user_id = :super where id = :pay;
set session_replication_role = origin;
set role authenticated;
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', 'a8000000-0000-4000-8000-000000000002', :pay, 'RECEIVED', 'PRUEBA mío'),
    'la supervisora no concilia su propio cobro', '42501');
reset role;
set session_replication_role = replica;
update public.payment set user_id = :owner where id = :pay;
set session_replication_role = origin;
set role authenticated;
select pg_temp.login(:owner);
select pg_temp.ok(public.reconcile_payment('a8000000-0000-4000-8000-000000000003', :pay, 'RECEIVED', 'PRUEBA mío') ->> 'result' = 'RECEIVED',
    'el dueño concilia su propio cobro (acceso total, 15-12-2026)');
reset role;

-- ───────────────────────── Sin sesión ─────────────────────────

set role anon;
select set_config('request.jwt.claims', '{"role":"anon"}', false);
select pg_temp.throws('select 1 from public.' || t, 'anon no lee ' || t, '42501')
  from unnest(array['profile', 'stay', 'payment', 'incident', 'authorization_request', 'audit_log']) t;
select pg_temp.throws($$select public.resolve_incident(gen_random_uuid(), 'PRUEBA')$$, 'anon no resuelve incidencias', '42501');
reset role;

select format('== %s comprobaciones del panel web en verde', current_setting('t.n'));
rollback;
