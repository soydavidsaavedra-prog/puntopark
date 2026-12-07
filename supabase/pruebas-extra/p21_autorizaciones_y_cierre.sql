-- Prueba de la propuesta P21 (../20261029000100_autorizaciones_y_reporte_cierre.sql), que va
-- después de P19 y P20. La corre supabase/local/validar_propuesta_p21.sh. Aplica P19 y P20 si
-- faltan. Datos sintéticos PRUEBA; termina en ROLLBACK.
--
--   A. Antes de P21: una anulación AUTHORIZED se acepta con cualquier solicitud autorizada y
--      la misma autorización sirve dos veces (el defecto).
--   B. Reglas: solo el dueño las edita; queda quién y cuándo, y el cambio en audit_log.
--   C. Solicitudes: validan tipo y objetivo, DEFERRED si el registro aún no llega, una sola
--      viva por registro, teléfono activo.
--   D. Decisión: nadie decide lo suyo, la supervisora solo con regla, una sola vez, no se
--      decide una vencida.
--   E. Aplicación: la operación nombra la solicitud exacta y la usa una vez; cada desvío se
--      rechaza con su nota; la aplicada queda APPLIED.
--   F. Reporte de cierre: atribución entre cajas, métodos, conciliación, gastos pendientes no
--      restan, visibilidad por rol.
--   G. Políticas del dueño: salida con saldo solo con el dueño (o su autorización exacta y
--      con tope), anulación de pago solo con la caja abierta, ticket especial solo del dueño,
--      patente duplicada solo con supervisora o dueño y siempre con incidencia.
--   H. Vigencia: una pendiente vence a las 24 h de pedirla y una autorizada a las 24 h de
--      autorizarla (hora del servidor, límite incluido); una vencida no se usa aunque la hora
--      del teléfono sea anterior; vencer no toca la estadía; queda EXPIRED en audit_log y el
--      intento de uso deja incidencia.

\set QUIET on
\set ON_ERROR_STOP on
begin;

-- P19 a P22 ya son migraciones (versiones de DEV). Para probar el antes y el después,
-- dentro de esta transacción se revierten las posteriores a lo que prueba este archivo.
\ir ../revertir_p22.sql
\ir ../revertir_p21.sql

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

-- Envía una operación y devuelve «ESTADO/nota».
create function pg_temp.send(dev uuid, op_id uuid, seq int, typ text, ent_type text, ent uuid, stay uuid,
                             actor uuid, auth text, shift uuid, payload jsonb) returns text language sql as $$
    select r ->> 'status' || coalesce('/' || (r ->> 'note'), '') from (
    select public.ingest_operations(dev, jsonb_build_array(jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', null, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', shift, 'authorization', auth, 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792600000000::bigint))) -> 0 as r) x
$$;

create function pg_temp.oid(n int) returns uuid language sql immutable as $$
    select ('0e210000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid
$$;

create function pg_temp.entry(dev uuid, actor uuid, n int, stay uuid, shift uuid, snapshot text) returns text language sql as $$
    select pg_temp.send(dev, pg_temp.oid(n), n, 'STAY_ENTRY_REGISTERED', 'STAY', stay, stay, actor, 'NOT_REQUIRED', shift,
        jsonb_build_object('stayUuid', stay, 'publicCode', 'PWC' || substr('23456789', n % 8 + 1, 1) || substr('ABCDEFGH', n % 7 + 1, 1) || 'XYZ',
            'plate', 'PW' || n || 'X', 'plateRaw', 'PW' || n || 'X', 'entryAt', 1792600000000::bigint, 'tariffVersion', 1,
            'tariffSnapshot', snapshot, 'duplicateReason', null))
$$;

create function pg_temp.pay(dev uuid, actor uuid, n int, stay uuid, pay uuid, kind text, amount bigint, shift uuid) returns text language sql as $$
    select pg_temp.send(dev, pg_temp.oid(n), n, 'PAYMENT_REGISTERED', 'PAYMENT', pay, stay, actor, 'NOT_REQUIRED', shift,
        jsonb_build_object('paymentUuid', pay, 'stayUuid', stay, 'amountClp', amount,
            'methodName', case kind when 'CASH' then 'PRUEBA Efectivo' else 'PRUEBA Tarjeta' end, 'methodKind', kind,
            'verification', case kind when 'CASH' then 'CASH_RECEIVED' else 'DECLARED_UNVERIFIED' end,
            'reference', null, 'paidAt', 1792601800000::bigint, 'idempotencyKey', 'prueba-p21-' || pay))
$$;

create function pg_temp.close_stay(dev uuid, actor uuid, n int, stay uuid, total bigint, paid bigint, shift uuid) returns text language sql as $$
    select pg_temp.send(dev, pg_temp.oid(n), n, 'STAY_CLOSED', 'STAY', stay, stay, actor, 'NOT_REQUIRED', shift,
        jsonb_build_object('stayUuid', stay, 'exitAt', 1792601800000::bigint, 'totalClp', total, 'paidClp', paid,
            'balanceClp', total - paid, 'chargeBreakdown', 'PRUEBA', 'paymentUuid', null))
$$;

create function pg_temp.void_stay(dev uuid, actor uuid, n int, stay uuid, auth text, req uuid) returns text language sql as $$
    select pg_temp.send(dev, pg_temp.oid(n), n, 'STAY_VOIDED', 'STAY', stay, stay, actor, auth, null,
        jsonb_strip_nulls(jsonb_build_object('stayUuid', stay, 'voidedAt', 1792601000000::bigint, 'reason', 'PRUEBA entró por error',
            'authorizationRequestId', req)))
$$;

create function pg_temp.fix_plate(dev uuid, actor uuid, n int, stay uuid, before text, after text, req uuid) returns text language sql as $$
    select pg_temp.send(dev, pg_temp.oid(n), n, 'STAY_PLATE_CORRECTED', 'STAY', stay, stay, actor, 'AUTHORIZED', null,
        jsonb_build_object('stayUuid', stay, 'plateBefore', before, 'plateAfter', after, 'plateAfterRaw', after,
            'reason', 'PRUEBA error de tecleo', 'authorizationRequestId', req))
$$;

create function pg_temp.void_pay(dev uuid, actor uuid, n int, stay uuid, pay uuid, amount bigint, req uuid, shift uuid) returns text language sql as $$
    select pg_temp.send(dev, pg_temp.oid(n), n, 'PAYMENT_VOIDED', 'PAYMENT', pay, stay, actor, 'AUTHORIZED', shift,
        jsonb_build_object('paymentUuid', pay, 'stayUuid', stay, 'amountClp', amount, 'voidedAt', 1792602000000::bigint,
            'reason', 'PRUEBA cobro duplicado', 'authorizationRequestId', req))
$$;

create function pg_temp.shift_op(dev uuid, actor uuid, n int, typ text, shift uuid, payload jsonb) returns text language sql as $$
    select pg_temp.send(dev, pg_temp.oid(n), n, typ, case when typ = 'CASH_MOVEMENT_REGISTERED' then 'CASH_MOVEMENT' else 'SHIFT' end,
        case when typ = 'CASH_MOVEMENT_REGISTERED' then (payload ->> 'movementUuid')::uuid else shift end, null, actor, 'NOT_REQUIRED', shift, payload)
$$;

-- Lectura sin RLS para comprobar lo que quedó.
create function pg_temp.stay_status(id uuid) returns text language plpgsql security definer as $$
begin return (select s.status || '/' || s.plate from public.stay s where s.id = stay_status.id); end $$;
create function pg_temp.req_status(id uuid) returns text language plpgsql security definer as $$
begin return (select app.authorization_effective_status(r) from public.authorization_request r where r.id = req_status.id); end $$;

create function pg_temp.close_auth(dev uuid, actor uuid, n int, stay uuid, total bigint, paid bigint, req uuid) returns text language sql as $$
    select pg_temp.send(dev, pg_temp.oid(n), n, 'STAY_CLOSED', 'STAY', stay, stay, actor, 'AUTHORIZED', null,
        jsonb_build_object('stayUuid', stay, 'exitAt', 1792604000000::bigint, 'totalClp', total, 'paidClp', paid,
            'balanceClp', total - paid, 'chargeBreakdown', 'PRUEBA', 'paymentUuid', null, 'authorizationRequestId', req))
$$;

create function pg_temp.entry_plate(dev uuid, actor uuid, n int, stay uuid, code text, plate text, reason text) returns text language sql as $$
    select pg_temp.send(dev, pg_temp.oid(n), n, 'STAY_ENTRY_REGISTERED', 'STAY', stay, stay, actor, 'NOT_REQUIRED', null,
        jsonb_build_object('stayUuid', stay, 'publicCode', code, 'plate', plate, 'plateRaw', plate, 'entryAt', 1792600000000::bigint,
            'tariffVersion', 1, 'tariffSnapshot', 'v=1;name=PRUEBA', 'duplicateReason', reason))
$$;

create function pg_temp.incidents(typ text, op int) returns bigint language plpgsql security definer as $$
begin return (select count(*) from public.incident i where i.type = typ and i.operation_id = pg_temp.oid(op)); end $$;
create function pg_temp.pay_status(id uuid) returns text language plpgsql security definer as $$
begin return (select p.status from public.payment p where p.id = pay_status.id); end $$;
create function pg_temp.ticket_status(id uuid) returns text language plpgsql security definer as $$
begin return (select t.status from public.special_ticket_issue t where t.id = ticket_status.id); end $$;

grant execute on all functions in schema pg_temp to authenticated;

\set owner '''b2100000-0000-4000-8000-000000000001'''
\set super '''b2100000-0000-4000-8000-000000000002'''
\set emp   '''b2100000-0000-4000-8000-000000000003'''
\set emp2  '''b2100000-0000-4000-8000-000000000004'''
\set devE  '''d2100000-0000-4000-8000-00000000000e'''
\set devF  '''d2100000-0000-4000-8000-00000000000f'''
\set devX  '''d2100000-0000-4000-8000-0000000000aa'''
\set shA   '''5a210000-0000-4000-8000-00000000000a'''
\set shB   '''5a210000-0000-4000-8000-00000000000b'''
\set st1 '''52100000-0000-4000-8000-000000000001'''
\set st2 '''52100000-0000-4000-8000-000000000002'''
\set st3 '''52100000-0000-4000-8000-000000000003'''
\set st4 '''52100000-0000-4000-8000-000000000004'''
\set st5 '''52100000-0000-4000-8000-000000000005'''
\set st6 '''52100000-0000-4000-8000-000000000006'''
\set stGhost '''52100000-0000-4000-8000-0000000000ff'''
\set pay1 '''72100000-0000-4000-8000-000000000001'''
\set pay2 '''72100000-0000-4000-8000-000000000002'''
\set pay3 '''72100000-0000-4000-8000-000000000003'''
\set payGhost '''72100000-0000-4000-8000-0000000000ff'''
\set r1 '''a2100000-0000-4000-8000-000000000001'''
\set r2 '''a2100000-0000-4000-8000-000000000002'''
\set r3 '''a2100000-0000-4000-8000-000000000003'''
\set r4 '''a2100000-0000-4000-8000-000000000004'''
\set r5 '''a2100000-0000-4000-8000-000000000005'''
\set r6 '''a2100000-0000-4000-8000-000000000006'''
\set r7 '''a2100000-0000-4000-8000-000000000007'''
\set r8 '''a2100000-0000-4000-8000-000000000008'''
\set r9 '''a2100000-0000-4000-8000-000000000009'''
\set snapAuto '''v=1;id=1;ver=1;name=PRUEBA+Auto;mode=PER_BLOCK;price=900;unit=30;vtName=Autom%C3%B3vil'''
\set snapMoto '''v=1;id=2;ver=1;name=PRUEBA+Moto;mode=PER_MINUTE;price=20;unit=1;vtName=Moto;qm=DAILY'''

select to_regclass('public.payment_retry_authorization') is null as falta_p19 \gset
\if :falta_p19
\ir ../../migrations/20261028040000_ejecucion_y_bloqueos.sql
\ir ../../migrations/20261028050000_bloqueo_cobro_recibido.sql
\endif

insert into auth.users (id, email) values
    (:owner, 'dueno.p21@estacionamiento.invalid'), (:super, 'supervisora.p21@estacionamiento.invalid'),
    (:emp, 'empleado.p21@estacionamiento.invalid'), (:emp2, 'empleado2.p21@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño P21', 'OWNER', true), (:super, 'PRUEBA Supervisora P21', 'SUPERVISOR', true),
    (:emp, 'PRUEBA Empleado P21', 'EMPLOYEE', true), (:emp2, 'PRUEBA Empleado 2 P21', 'EMPLOYEE', true);

-- Datos: caja A (empleado, teléfono E) con ingresos 1..4; la supervisora cierra A.
set role authenticated;
select pg_temp.login(:emp);
select public.register_device(:devE, 'PRUEBA Teléfono P21');
select pg_temp.ok(pg_temp.shift_op(:devE, :emp, 1, 'SHIFT_OPENED', :shA,
    jsonb_build_object('shiftUuid', :shA, 'openedAt', 1792599000000::bigint, 'openingFloatClp', 10000)) = 'ACCEPTED',
    'el empleado abre la caja A con fondo 10.000');
select pg_temp.ok(pg_temp.entry(:devE, :emp, 2, :st1, :shA, :snapAuto) = 'ACCEPTED' and pg_temp.entry(:devE, :emp, 3, :st2, :shA, :snapAuto) = 'ACCEPTED'
                  and pg_temp.entry(:devE, :emp, 4, :st3, :shA, :snapMoto) = 'ACCEPTED' and pg_temp.entry(:devE, :emp, 5, :st4, :shA, :snapAuto) = 'ACCEPTED'
                  and pg_temp.entry(:devE, :emp, 6, :st5, :shA, :snapAuto) = 'ACCEPTED' and pg_temp.entry(:devE, :emp, 7, :st6, :shA, :snapAuto) = 'ACCEPTED',
    'registra seis ingresos en la caja A');
select pg_temp.ok(pg_temp.pay(:devE, :emp, 8, :st1, :pay1, 'CASH', 2700, :shA) = 'ACCEPTED'
                  and pg_temp.close_stay(:devE, :emp, 9, :st1, 2700, 2700, :shA) = 'ACCEPTED'
                  and pg_temp.pay(:devE, :emp, 10, :st3, :pay2, 'ELECTRONIC', 1500, :shA) = 'ACCEPTED'
                  and pg_temp.close_stay(:devE, :emp, 11, :st3, 1500, 1500, :shA) = 'ACCEPTED',
    'cobra y despacha 1 (efectivo) y 3 (tarjeta) en la caja A');
select pg_temp.ok(pg_temp.shift_op(:devE, :emp, 12, 'CASH_MOVEMENT_REGISTERED', :shA,
    jsonb_build_object('movementUuid', '6c210000-0000-4000-8000-000000000001', 'shiftUuid', :shA, 'type', 'EXPENSE',
        'amountClp', 3000, 'reason', 'PRUEBA compra de bolsas', 'at', 1792601900000::bigint)) like 'CONFLICT%',
    'el empleado registra un gasto: queda en revisión (P17)');
select pg_temp.login(:emp2);
select public.register_device(:devF, 'PRUEBA Otro teléfono P21');
select pg_temp.login(:super);
select public.register_device(:devX, 'PRUEBA Teléfono desactivado P21');
reset role;
update public.device set active = false where id = :devX;

-- ───────────────────────── A. Antes de P21 (se deshace) ─────────────────────────

savepoint antes;
set role authenticated;
select pg_temp.login(:emp);
select public.request_authorization(:r9, 'STAY_VOID', :st5, null, 'PRUEBA antes');
select pg_temp.login(:owner);
select public.decide_authorization(:r9, 'AUTHORIZED', 'PRUEBA');
select pg_temp.login(:emp);
select pg_temp.ok(pg_temp.void_stay(:devE, :emp, 90, :st5, 'AUTHORIZED', null) = 'ACCEPTED',
    'ANTES: una anulación AUTHORIZED se acepta sin decir qué solicitud la autorizó');
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.send(:devF, pg_temp.oid(91), 1, 'STAY_PLATE_CORRECTED', 'STAY', :st5, :st5, :emp2, 'AUTHORIZED', null,
    jsonb_build_object('stayUuid', :st5, 'plateBefore', 'PW6X', 'plateAfter', 'ZZ9999', 'plateAfterRaw', 'ZZ9999', 'reason', 'PRUEBA'))
    like 'CONFLICT%',
    'ANTES: otra persona en otro teléfono puede invocar «autorizada» sin solicitud propia (solo la frena el estado)');
reset role;
select current_setting('t.n') as n_antes \gset
rollback to savepoint antes;
select set_config('t.n', :'n_antes', false);

-- ───────────────────────── Se aplica P21 ─────────────────────────

select count(*) as ops_antes from public.operation \gset
\ir ../../migrations/20261029000100_autorizaciones_y_reporte_cierre.sql
\ir ../../migrations/20261029000300_vigencia_autorizaciones.sql
select pg_temp.ok((select count(*) from public.operation) = :ops_antes and (select count(*) from public.stay where status = 'ACTIVE') = 4,
    'aplicar P21 no cambia operaciones ni estadías');

-- ───────────────────────── B. Reglas ─────────────────────────

set role authenticated;
select pg_temp.login(:super);
select pg_temp.throws($$select public.set_authorization_rule('STAY_VOID', true)$$, 'la supervisora no edita reglas', '42501');
select pg_temp.login(:emp);
select pg_temp.throws($$select public.set_authorization_rule('STAY_VOID', true)$$, 'el empleado no edita reglas', '42501');
select pg_temp.login(:owner);
select pg_temp.throws($$select public.set_authorization_rule('BORRAR_TODO', true)$$, 'tipo desconocido rechazado', '22023');
select pg_temp.throws($$select public.set_authorization_rule('STAY_VOID', null)$$, 'regla sin valor rechazada', '22023');
select pg_temp.ok(public.set_authorization_rule('STAY_VOID', true) ->> 'supervisorMayDecide' = 'true', 'el dueño habilita a la supervisora para anular estadías');
select pg_temp.ok(public.set_authorization_rule('STAY_VOID', false) ->> 'supervisorMayDecide' = 'false', 'y lo vuelve a quitar (upsert)');
select pg_temp.ok(public.set_authorization_rule('STAY_PLATE_CORRECTION', true) ->> 'updatedBy' = :owner::text, 'la regla queda a nombre del dueño');
reset role;
select pg_temp.ok((select count(*) from public.authorization_rule) = 2 and (select updated_by from public.authorization_rule where request_type = 'STAY_VOID') = :owner,
    'quedan dos reglas con quién las cambió');
select pg_temp.ok((select count(*) >= 3 from public.audit_log where table_name = 'authorization_rule'), 'cada cambio queda en audit_log');

-- ───────────────────────── C. Solicitudes ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(public.request_authorization(:r1, 'STAY_VOID', :stGhost, null, 'PRUEBA aún no llega', '{}', :devE) ->> 'status' = 'DEFERRED',
    'estadía que aún no llega: DEFERRED, sin guardar nada');
select pg_temp.ok(public.request_authorization(:r1, 'PAYMENT_VOID', null, :payGhost, 'PRUEBA aún no llega', '{}', :devE) ->> 'status' = 'DEFERRED',
    'pago que aún no llega: DEFERRED');
select pg_temp.throws(format('select public.request_authorization(%L, %L, null, null, %L)', :r1, 'PAYMENT_VOID', 'PRUEBA sin pago'),
    'anular un pago sin indicar el pago', '22023');
select pg_temp.throws(format('select public.request_authorization(%L, %L, %L, %L, %L)', :r1, 'STAY_VOID', :st2, :pay1, 'PRUEBA con pago'),
    'anular una estadía indicando un pago', '22023');
select pg_temp.throws(format('select public.request_authorization(%L, %L, %L, null, %L)', :r1, 'STAY_VOID', :st2, 'no'),
    'motivo de menos de 3 caracteres', '22023');
select pg_temp.throws(format('select public.request_authorization(%L, %L, %L, null, %L)', :r1, 'STAY_PLATE_CORRECTION', :st2, 'PRUEBA sin patente'),
    'corrección sin la patente nueva', '22023');
select pg_temp.throws(format('select public.request_authorization(%L, %L, %L, null, %L)', :r1, 'STAY_VOID', :st1, 'PRUEBA ya salió'),
    'anular una estadía que ya salió', '23514');
select pg_temp.throws(format('select public.request_authorization(%L, %L, %L, %L, %L)', :r1, 'PAYMENT_VOID', :st2, :pay1, 'PRUEBA otra estadía'),
    'pago que no es de esa estadía', '22023');
select pg_temp.throws(format('select public.request_authorization(%L, %L, %L, null, %L, %L, %L)', :r1, 'STAY_VOID', :st2, 'PRUEBA', '{}', :devX),
    'teléfono desactivado', '42501');
select pg_temp.ok((select count(*) from public.authorization_request) = 0, 'nada de lo anterior quedó guardado');

select pg_temp.ok(public.request_authorization(:r1, 'STAY_VOID', :st2, null, 'PRUEBA entró por error', '{}', :devE) ->> 'status' = 'PENDING_AUTHORIZATION',
    'el empleado pide anular la estadía 2');
select pg_temp.ok(public.request_authorization(:r1, 'STAY_VOID', :st2, null, 'PRUEBA entró por error', '{}', :devE) ->> 'status' = 'PENDING_AUTHORIZATION',
    'repetir el mismo id es idempotente (reintento del teléfono)');
select pg_temp.throws(format('select public.request_authorization(%L, %L, %L, null, %L, %L, %L)', :r2, 'STAY_VOID', :st2, 'PRUEBA otra vez', '{}', :devE),
    'una segunda solicitud viva para lo mismo se rechaza', '23505');
select pg_temp.ok(public.request_authorization(:r2, 'STAY_PLATE_CORRECTION', :st4, null, 'PRUEBA error de tecleo',
    jsonb_build_object('plateBefore', 'PW5X', 'plateAfter', 'AB1234'), :devE) ->> 'status' = 'PENDING_AUTHORIZATION',
    'pide corregir la patente de la estadía 4 a AB1234');
select pg_temp.ok(public.request_authorization(:r3, 'PAYMENT_VOID', null, :pay2, 'PRUEBA cobro repetido', '{}', :devE) ->> 'status' = 'PENDING_AUTHORIZATION',
    'pide anular el pago con tarjeta');
select pg_temp.ok(public.request_authorization(:r4, 'STAY_VOID', :st5, null, 'PRUEBA para rechazar', '{}', :devE) ->> 'status' = 'PENDING_AUTHORIZATION',
    'pide anular la estadía 5');
select pg_temp.ok(public.request_authorization(:r6, 'EXIT_WITH_BALANCE', :st6, null, 'PRUEBA cliente frecuente',
    jsonb_build_object('maxBalanceClp', 500), :devE) ->> 'status' = 'PENDING_AUTHORIZATION',
    'pide una salida con saldo pendiente (hasta 500)');
select pg_temp.ok((select requested_by from public.authorization_request where id = :r3) = :emp
                  and (select stay_id from public.authorization_request where id = :r3) = :st3,
    'la solicitud del pago queda a su nombre y con la estadía del pago');
select pg_temp.login(:emp2);
select pg_temp.throws(format('select public.request_authorization(%L, %L, %L, null, %L)', :r1, 'STAY_VOID', :st2, 'PRUEBA robo de id'),
    'otro no reutiliza el id de una solicitud', '23505');
select pg_temp.ok((select count(*) from public.authorization_requests_view()) = 0, 'otro empleado no ve solicitudes ajenas');
select pg_temp.login(:emp);
select pg_temp.ok((select count(*) from public.authorization_requests_view()) = 5, 'el que pidió ve las suyas');

-- ───────────────────────── D. Decisión ─────────────────────────

select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :r1, 'AUTHORIZED'), 'el empleado no decide', '42501');
select pg_temp.login(:super);
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :r1, 'AUTHORIZED'),
    'la supervisora sin regla para anular estadías no decide', '42501');
select pg_temp.ok(public.decide_authorization(:r2, 'AUTHORIZED', 'PRUEBA ok') ->> 'status' = 'AUTHORIZED',
    'con regla, la supervisora autoriza la corrección');
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :r2, 'REJECTED'), 'no se decide dos veces', '23514');
select pg_temp.login(:owner);
select pg_temp.ok(public.decide_authorization(:r1, 'AUTHORIZED') ->> 'status' = 'AUTHORIZED', 'el dueño autoriza la anulación');
select pg_temp.ok(public.decide_authorization(:r3, 'AUTHORIZED') ->> 'status' = 'AUTHORIZED', 'el dueño autoriza la anulación del pago');
select pg_temp.ok(public.decide_authorization(:r4, 'REJECTED', 'PRUEBA no corresponde') ->> 'status' = 'REJECTED', 'y rechaza la otra');
select pg_temp.ok(public.request_authorization(:r8, 'STAY_VOID', :st6, null, 'PRUEBA del dueño') ->> 'status' = 'PENDING_AUTHORIZATION',
    'el dueño también pide');
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :r8, 'AUTHORIZED'), 'ni el dueño decide lo suyo', '42501');
reset role;
-- Vencimiento: la solicitud del dueño se envejece 25 horas.
alter table public.authorization_request disable trigger authorization_request_guard;
update public.authorization_request set requested_at = now() - interval '25 hours' where id = :r8;
alter table public.authorization_request enable trigger authorization_request_guard;
set role authenticated;
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.req_status(:r8) = 'EXPIRED', 'sin decidir en 24 horas queda vencida');
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :r8, 'AUTHORIZED'), 'una vencida no se decide', '42501');
select pg_temp.login(:owner);
reset role;
insert into auth.users (id, email) values ('b2100000-0000-4000-8000-000000000005', 'dueno2.p21@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values ('b2100000-0000-4000-8000-000000000005', 'PRUEBA Dueño 2 P21', 'OWNER', true);
set role authenticated;
select pg_temp.login('b2100000-0000-4000-8000-000000000005');
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :r8, 'AUTHORIZED'), 'otro dueño tampoco decide una vencida', '23514');
select pg_temp.login(:emp);
select pg_temp.ok(public.request_authorization(:r7, 'STAY_VOID', :st6, null, 'PRUEBA nueva tras vencer', '{}', :devE) ->> 'status' = 'PENDING_AUTHORIZATION',
    'tras vencer la del dueño, se puede pedir de nuevo para la misma estadía');

-- ───────────────────────── E. Aplicación ─────────────────────────

select pg_temp.ok(pg_temp.void_stay(:devE, :emp, 20, :st2, 'AUTHORIZED', null) = 'REJECTED/falta_authorizationRequestId',
    'AUTHORIZED sin decir qué solicitud: rechazada');
select pg_temp.ok(pg_temp.void_stay(:devE, :emp, 21, :st2, 'AUTHORIZED', 'a2100000-0000-4000-8000-0000000000ee') = 'REJECTED/autorizacion_inexistente',
    'solicitud inexistente: rechazada');
select pg_temp.ok(pg_temp.void_stay(:devE, :emp, 22, :st2, 'AUTHORIZED', :r2) = 'REJECTED/autorizacion_de_otro_tipo',
    'con la solicitud de una corrección: rechazada');
select pg_temp.ok(pg_temp.void_stay(:devE, :emp, 23, :st5, 'AUTHORIZED', :r1) = 'REJECTED/autorizacion_de_otro_registro',
    'con la autorización de otra estadía: rechazada');
select pg_temp.ok(pg_temp.void_stay(:devE, :emp, 24, :st5, 'AUTHORIZED', :r4) = 'REJECTED/autorizacion_no_vigente',
    'con una solicitud rechazada: rechazada');
select pg_temp.ok(pg_temp.fix_plate(:devE, :emp, 25, :st4, 'PW5X', 'ZZ9999', :r2) = 'REJECTED/patente_distinta_a_la_autorizada',
    'corrección a otra patente que la autorizada: rechazada');
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.void_stay(:devF, :emp2, 26, :st2, 'AUTHORIZED', :r1) = 'REJECTED/autorizacion_de_otra_persona',
    'otra persona no usa una autorización ajena');
select pg_temp.login(:emp);
select pg_temp.ok(pg_temp.stay_status(:st2) = 'ACTIVE/PW3X' and pg_temp.stay_status(:st4) = 'ACTIVE/PW5X',
    'nada de lo rechazado cambió las estadías');
select pg_temp.ok(pg_temp.void_stay(:devE, :emp, 27, :st2, 'AUTHORIZED', :r1) = 'ACCEPTED', 'con su solicitud autorizada, la anulación se acepta');
select pg_temp.ok(pg_temp.stay_status(:st2) like 'VOIDED/%' and pg_temp.req_status(:r1) = 'APPLIED', 'la estadía queda anulada y la solicitud APLICADA');
select pg_temp.ok(pg_temp.void_stay(:devE, :emp, 27, :st2, 'AUTHORIZED', :r1) = 'DUPLICATE', 'el reintento de la misma operación es DUPLICATE');
select pg_temp.ok(pg_temp.fix_plate(:devE, :emp, 28, :st4, 'PW5X', 'AB1234', :r2) = 'ACCEPTED' and pg_temp.stay_status(:st4) = 'ACTIVE/AB1234',
    'la corrección autorizada se aplica con la patente autorizada');
select pg_temp.ok(pg_temp.fix_plate(:devE, :emp, 29, :st4, 'AB1234', 'AB1234', :r2) = 'REJECTED/autorizacion_ya_usada',
    'la misma autorización no sirve una segunda vez');
select pg_temp.ok(pg_temp.void_pay(:devE, :emp, 30, :st3, :pay2, 1500, :r3, :shA) = 'ACCEPTED', 'la anulación de pago autorizada se acepta');
select pg_temp.ok((select authorization_status from public.payment_void where payment_id = :pay2) = 'AUTHORIZED'
                  and pg_temp.req_status(:r3) = 'APPLIED', 'queda registrada como autorizada y la solicitud aplicada');
select pg_temp.ok((select count(*) from public.authorization_requests_view() where status = 'APPLIED' and applied_operation_id is not null) = 3,
    'el teléfono ve tres solicitudes aplicadas con la operación que las usó');
select pg_temp.throws('select * from public.authorization_requests_page()', 'el empleado no lee la bandeja del panel', '42501');
select pg_temp.login(:owner);
select pg_temp.ok((select count(*) from public.authorization_requests_page(p_limit => 200))
                  = (select count(*) from public.authorization_request), 'el dueño ve la bandeja completa');
select pg_temp.ok((select count(*) from public.authorization_requests_page('APPLIED')) = 3
                  and (select min(total_count) from public.authorization_requests_page('APPLIED')) = 3,
    'el filtro por estado usa el estado efectivo (APLICADA) y el total coincide');
select pg_temp.ok((select count(*) from public.authorization_requests_page(p_type => 'PAYMENT_VOID')) = 1
                  and (select payment_amount_clp = 1500 and stay_plate is not null
                         from public.authorization_requests_page(p_type => 'PAYMENT_VOID')),
    'filtra por tipo y trae el monto del pago y la matrícula de su estadía');
select pg_temp.ok((select requester_name is not null from public.authorization_requests_page() where id = :r1),
    'trae el nombre de quien pidió');
-- Las de esta prueba se crean en now(); las vencidas, antes.
select pg_temp.ok((select count(*) from public.authorization_requests_page(p_from => now())) > 0
                  and (select count(*) from public.authorization_requests_page(p_from => now(), p_to => now() + interval '1 microsecond'))
                      = (select count(*) from public.authorization_requests_page(p_from => now()))
                  and (select count(*) from public.authorization_requests_page(p_to => now(), p_limit => 200))
                      = (select count(*) from public.authorization_request where requested_at < now()),
    'el inicio del periodo se incluye y el fin se excluye (sin perder el último instante)');
select pg_temp.ok((select count(*) from public.authorization_requests_page(p_limit => 2)) = 2
                  and (select count(*) from public.authorization_requests_page(p_limit => 2, p_offset => 2)) = 2
                  and not exists (select id from public.authorization_requests_page(p_limit => 2)
                                  intersect select id from public.authorization_requests_page(p_limit => 2, p_offset => 2)),
    'las páginas no se repiten');
select pg_temp.throws('select * from public.authorization_requests_page(p_limit => 500)', 'una página de más de 200 se rechaza', '22023');
select pg_temp.throws(format('select * from public.authorization_requests_page(p_from => %L, p_to => %L)', now(), now()),
    'un periodo vacío o al revés se rechaza', '22023');
reset role;
select pg_temp.throws($$update public.authorization_application set applied_at = now()$$, 'una aplicación no se modifica');
select pg_temp.throws($$delete from public.authorization_application$$, 'ni se borra');

-- ───────────────────────── F. Reporte de cierre ─────────────────────────

-- La supervisora cierra A (contó 12.000); otro empleado abre B en otro teléfono y ahí sale la estadía 5.
set role authenticated;
select pg_temp.login(:super);
-- El cierre lo envía la supervisora desde el teléfono del empleado (P15): se registra con su sesión.
set role authenticated;
select pg_temp.login(:super);
select public.register_device(:devE, 'PRUEBA Teléfono P21');
select pg_temp.ok(pg_temp.send(:devE, pg_temp.oid(41), 41, 'SHIFT_CLOSED', 'SHIFT', :shA, null, :super, 'NOT_REQUIRED', :shA,
    jsonb_build_object('shiftUuid', :shA, 'closedAt', 1792603000000::bigint, 'expectedCashClp', 12700,
        'declaredCashClp', 12000, 'differenceClp', -700, 'note', 'PRUEBA faltan 700')) = 'ACCEPTED',
    'la supervisora cierra la caja A');
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.shift_op(:devF, :emp2, 42, 'SHIFT_OPENED', :shB,
    jsonb_build_object('shiftUuid', :shB, 'openedAt', 1792603100000::bigint, 'openingFloatClp', 5000)) = 'ACCEPTED',
    'otro empleado abre la caja B en otro teléfono');
select pg_temp.ok(pg_temp.pay(:devF, :emp2, 43, :st5, '72100000-0000-4000-8000-000000000005', 'CASH', 900, :shB) = 'ACCEPTED'
                  and pg_temp.close_stay(:devF, :emp2, 44, :st5, 900, 900, :shB) = 'ACCEPTED',
    'en la caja B sale la estadía 5, que entró en A');

select pg_temp.ok(public.shift_close_report(:shA) is null, 'el empleado de la caja B no ve el reporte de la caja A');
select pg_temp.login(:emp);
select public.shift_close_report(:shA) as rep \gset
select pg_temp.ok(:'rep'::jsonb is not null, 'quien abrió la caja A ve su reporte');
select pg_temp.login(:owner);
select public.shift_close_report(:shA) as rep \gset
select pg_temp.ok((:'rep'::jsonb #>> '{header,closedBy}') = 'PRUEBA Supervisora P21' and (:'rep'::jsonb #>> '{header,openedBy}') = 'PRUEBA Empleado P21'
                  and (:'rep'::jsonb #>> '{header,openingFloatClp}')::bigint = 10000,
    'cabecera: quién abrió, quién cerró y fondo');
select pg_temp.ok((:'rep'::jsonb #>> '{vehicles,entries}')::int = 6 and (:'rep'::jsonb #>> '{vehicles,exits}')::int = 2
                  and (:'rep'::jsonb #>> '{vehicles,enteredStillActive}')::int = 2
                  and (:'rep'::jsonb #>> '{vehicles,enteredExitedInOtherShift}')::int = 1
                  and (:'rep'::jsonb #>> '{vehicles,voided}')::int = 0,
    'vehículos de A: 6 ingresos, 2 salidas, 2 siguen dentro (4 y 6), 1 salió en otra caja; la anulación (sin caja) no se le atribuye');
select pg_temp.ok(jsonb_array_length(:'rep'::jsonb -> 'breakdown') = 2
                  and exists (select 1 from jsonb_array_elements(:'rep'::jsonb -> 'breakdown') b
                              where b ->> 'category' = 'Moto' and b ->> 'modality' = 'DAILY' and (b ->> 'totalClp')::bigint = 1500)
                  and exists (select 1 from jsonb_array_elements(:'rep'::jsonb -> 'breakdown') b
                              where b ->> 'category' = 'Automóvil' and b ->> 'modality' = 'PER_BLOCK' and (b ->> 'exits')::int = 1),
    'desglose por categoría y modalidad, leído de la instantánea de tarifa');
select pg_temp.ok(exists (select 1 from jsonb_array_elements(:'rep'::jsonb -> 'paymentsByMethod') m
                          where m ->> 'methodKind' = 'ELECTRONIC' and (m ->> 'count')::int = 0 and (m ->> 'voidedClp')::bigint = 1500)
                  and exists (select 1 from jsonb_array_elements(:'rep'::jsonb -> 'paymentsByMethod') m
                              where m ->> 'methodKind' = 'CASH' and (m ->> 'amountClp')::bigint = 2700),
    'métodos de pago: efectivo vigente y la tarjeta anulada aparte');
select pg_temp.ok((:'rep'::jsonb #>> '{reconciliation,cashConfirmedClp}')::bigint = 2700
                  and (:'rep'::jsonb #>> '{reconciliation,voidedPaymentsClp}')::bigint = 1500
                  and (:'rep'::jsonb #>> '{reconciliation,pendingReviewClp}')::bigint = 3000
                  and (:'rep'::jsonb #>> '{reconciliation,expectedCashClp}')::bigint = 12700
                  and (:'rep'::jsonb #>> '{reconciliation,declaredCashClp}')::bigint = 12000
                  and (:'rep'::jsonb #>> '{reconciliation,differenceClp}')::bigint = -700,
    'conciliación: esperado = 10.000 + 2.700; el gasto pendiente de 3.000 se muestra aparte y no se resta');
select pg_temp.ok(jsonb_array_length(:'rep'::jsonb -> 'stays') = 6
                  and exists (select 1 from jsonb_array_elements(:'rep'::jsonb -> 'stays') s
                              where s ->> 'stayId' = :st5::text and (s ->> 'enteredHere')::boolean and not (s ->> 'exitedHere')::boolean),
    'detalle por estadía: la 5 figura como ingreso de A, no como salida');
select public.shift_close_report(:shB) as repb \gset
select pg_temp.ok((:'repb'::jsonb #>> '{vehicles,entries}')::int = 0 and (:'repb'::jsonb #>> '{vehicles,exits}')::int = 1
                  and (:'repb'::jsonb #>> '{vehicles,exitsOfEarlierEntries}')::int = 1
                  and (:'repb'::jsonb #>> '{reconciliation,cashConfirmedClp}')::bigint = 900,
    'caja B: la salida y el cobro de la estadía 5 son de B, aunque entró en A');
reset role;

-- ───────────────────────── G. Políticas del dueño ─────────────────────────

\set st7 '''52100000-0000-4000-8000-000000000007'''
\set st8 '''52100000-0000-4000-8000-000000000008'''
\set st9 '''52100000-0000-4000-8000-000000000009'''
\set st10 '''52100000-0000-4000-8000-000000000010'''
\set st11 '''52100000-0000-4000-8000-000000000011'''
\set st12 '''52100000-0000-4000-8000-000000000012'''
\set pay5 '''72100000-0000-4000-8000-000000000005'''
\set pay7 '''72100000-0000-4000-8000-000000000007'''
\set tk1 '''7e210000-0000-4000-8000-000000000001'''
\set r10 '''a2100000-0000-4000-8000-000000000010'''
\set r11 '''a2100000-0000-4000-8000-000000000011'''
\set r12 '''a2100000-0000-4000-8000-000000000012'''
\set r13 '''a2100000-0000-4000-8000-000000000013'''

set role authenticated;
select pg_temp.login(:owner);
select pg_temp.throws($$select public.set_authorization_rule('EXIT_WITH_BALANCE', true)$$,
    'la salida con saldo no se delega a la supervisora', '23514');
select pg_temp.ok(public.set_authorization_rule('EXIT_WITH_BALANCE', false) ->> 'supervisorMayDecide' = 'false',
    'dejarla solo para el dueño sí se guarda');
reset role;
-- Aunque la tabla dijera lo contrario (regla vieja), la supervisora no la decide.
update public.authorization_rule set supervisor_may_decide = true where request_type = 'EXIT_WITH_BALANCE';
set role authenticated;
select pg_temp.login(:super);
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :r6, 'AUTHORIZED'),
    'la supervisora no decide una salida con saldo, ni con una regla antigua', '42501');
select pg_temp.login(:owner);
select pg_temp.ok(public.decide_authorization(:r6, 'AUTHORIZED', 'PRUEBA hasta 500') ->> 'status' = 'AUTHORIZED',
    'el dueño autoriza la salida de la estadía 6 con saldo hasta 500');

-- Datos de la caja B (abierta, teléfono F, segundo empleado).
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.entry(:devF, :emp2, 50, :st7, :shB, :snapAuto) = 'ACCEPTED'
                  and pg_temp.entry(:devF, :emp2, 51, :st8, :shB, :snapAuto) = 'ACCEPTED'
                  and pg_temp.entry(:devF, :emp2, 52, :st9, :shB, :snapAuto) = 'ACCEPTED'
                  and pg_temp.pay(:devF, :emp2, 53, :st7, :pay7, 'CASH', 100, :shB) = 'ACCEPTED',
    'en la caja B entran 7, 8 y 9; la 7 paga 100');
select pg_temp.throws(format('select public.request_authorization(%L, %L, %L, null, %L, %L, %L)', :r10, 'EXIT_WITH_BALANCE', :st7,
    'PRUEBA sin tope', '{}', :devF), 'una salida con saldo sin tope se rechaza', '22023');
select pg_temp.ok(public.request_authorization(:r10, 'EXIT_WITH_BALANCE', :st7, null, 'PRUEBA paga mañana',
    jsonb_build_object('maxBalanceClp', 400), :devF) ->> 'status' = 'PENDING_AUTHORIZATION', 'pide salida con saldo hasta 400 para la 7');
select pg_temp.login(:owner);
select public.decide_authorization(:r10, 'AUTHORIZED', 'PRUEBA ok');

-- Salida con saldo: con la autorización exacta y dentro del tope.
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.close_auth(:devF, :emp2, 54, :st7, 500, 100, :r10) = 'ACCEPTED',
    'con su autorización y saldo 400 (= tope) la salida se acepta');
select pg_temp.ok(pg_temp.req_status(:r10) = 'APPLIED' and pg_temp.stay_status(:st7) like 'CLOSED/%', 'la solicitud queda aplicada y la estadía cerrada');
select pg_temp.ok(pg_temp.close_stay(:devF, :emp2, 55, :st8, 300, 0, :shB) = 'CONFLICT/salida_con_saldo_sin_autorizacion',
    'una salida con saldo sin autorización queda en conflicto');
select pg_temp.ok(pg_temp.stay_status(:st8) like 'CLOSED/%' and pg_temp.incidents('UNAUTHORIZED_EXIT_WITH_BALANCE', 55) = 1,
    'pero se refleja (el vehículo ya salió) y deja la incidencia');
select pg_temp.ok(pg_temp.close_stay(:devF, :emp2, 56, :st9, 900, 900, :shB) = 'ACCEPTED', 'sin saldo no se pide nada');
select pg_temp.login(:emp);
select pg_temp.ok(pg_temp.close_auth(:devE, :emp, 57, :st6, 1400, 500, :r6) = 'CONFLICT/salida_con_saldo_sin_autorizacion: saldo_mayor_al_autorizado',
    'un saldo mayor que el autorizado no usa la autorización: conflicto con el motivo');
select pg_temp.ok(pg_temp.req_status(:r6) = 'AUTHORIZED' and pg_temp.stay_status(:st6) like 'CLOSED/%'
                  and pg_temp.incidents('UNAUTHORIZED_EXIT_WITH_BALANCE', 57) = 1,
    'la autorización no se consume, la salida se refleja y queda la incidencia');
select pg_temp.login(:owner);
select public.register_device(:devF, 'PRUEBA Otro teléfono P21');
select pg_temp.ok(pg_temp.entry_plate(:devF, :owner, 58, :st10, 'QRST2345', 'OW1111', null) = 'ACCEPTED'
                  and pg_temp.close_stay(:devF, :owner, 59, :st10, 800, 0, :shB) = 'ACCEPTED',
    'el dueño despacha con saldo sin pedir autorización (es quien autoriza)');

-- Anular un pago: solo con su caja abierta.
select pg_temp.login(:emp);
select pg_temp.throws(format('select public.request_authorization(%L, %L, null, %L, %L, %L, %L)', :r13, 'PAYMENT_VOID', :pay1,
    'PRUEBA caja cerrada', '{}', :devE), 'no se pide anular un pago de una caja cerrada', '23514');
select pg_temp.login(:emp2);
select pg_temp.ok(public.request_authorization(:r11, 'PAYMENT_VOID', null, :pay5, 'PRUEBA cobro repetido', '{}', :devF) ->> 'status' = 'PENDING_AUTHORIZATION'
                  and public.request_authorization(:r12, 'PAYMENT_VOID', null, :pay7, 'PRUEBA cobro repetido', '{}', :devF) ->> 'status' = 'PENDING_AUTHORIZATION',
    'con la caja B abierta se piden dos anulaciones de pago');
select pg_temp.login(:owner);
select public.decide_authorization(:r11, 'AUTHORIZED', 'PRUEBA ok');
select pg_temp.login(:super);
select public.register_device(:devF, 'PRUEBA Otro teléfono P21');
select pg_temp.ok(pg_temp.send(:devF, pg_temp.oid(60), 60, 'SHIFT_CLOSED', 'SHIFT', :shB, null, :super, 'NOT_REQUIRED', :shB,
    jsonb_build_object('shiftUuid', :shB, 'closedAt', 1792605000000::bigint, 'expectedCashClp', 6000,
        'declaredCashClp', 6000, 'differenceClp', 0, 'note', null)) = 'ACCEPTED', 'la supervisora cierra la caja B');
select pg_temp.login(:owner);
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :r12, 'AUTHORIZED'),
    'con la caja cerrada ya no se autoriza la anulación del pago', '23514');
select pg_temp.ok(public.decide_authorization(:r12, 'REJECTED', 'PRUEBA caja cerrada: ajuste') ->> 'status' = 'REJECTED',
    'rechazarla sí se puede');
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.void_pay(:devF, :emp2, 61, :st5, :pay5, 900, :r11, :shB) = 'CONFLICT/caja_del_pago_cerrada',
    'una anulación autorizada que llega con la caja ya cerrada no se aplica');
select pg_temp.ok(pg_temp.pay_status(:pay5) = 'CONFIRMED' and pg_temp.req_status(:r11) = 'AUTHORIZED'
                  and pg_temp.incidents('PAYMENT_VOID_AFTER_CLOSE', 61) = 1,
    'el pago sigue vigente, la autorización sin usar y queda la incidencia (corresponde un ajuste del dueño)');

-- Ticket especial: solo el dueño lo anula.
select pg_temp.ok(pg_temp.send(:devF, pg_temp.oid(62), 62, 'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET', :tk1, null, :emp2, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', :tk1, 'code', 'TUVW2345', 'name', 'PRUEBA Cortesía P21', 'mode', 'FLAT_PRICE', 'value', 1000,
        'maxDurationMinutes', 120, 'maxUses', 1, 'validFrom', 1792500000000::bigint, 'validTo', null,
        'issuedAt', 1792605100000::bigint)) = 'ACCEPTED', 'se emite un ticket especial en el teléfono F');
select pg_temp.ok(pg_temp.send(:devF, pg_temp.oid(63), 63, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET', :tk1, null, :emp2, 'REQUIRED_NOT_REQUESTED', null,
    jsonb_build_object('issueUuid', :tk1, 'voidedAt', 1792605200000::bigint, 'reason', 'PRUEBA mal emitido'))
    = 'CONFLICT/anulacion_de_ticket_solo_del_dueno', 'la anulación de un empleado queda en conflicto');
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.send(:devF, pg_temp.oid(64), 64, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET', :tk1, null, :super, 'REQUIRED_NOT_REQUESTED', null,
    jsonb_build_object('issueUuid', :tk1, 'voidedAt', 1792605300000::bigint, 'reason', 'PRUEBA mal emitido'))
    = 'CONFLICT/anulacion_de_ticket_solo_del_dueno', 'la de la supervisora también');
select pg_temp.ok(pg_temp.ticket_status(:tk1) <> 'VOIDED' and pg_temp.incidents('UNAUTHORIZED_SPECIAL_TICKET_VOID', 63) = 1
                  and pg_temp.incidents('UNAUTHORIZED_SPECIAL_TICKET_VOID', 64) = 1,
    'ninguna se aplica: el ticket sigue vigente y cada una deja su incidencia');
select pg_temp.login(:owner);
select pg_temp.ok(pg_temp.send(:devF, pg_temp.oid(65), 65, 'SPECIAL_TICKET_VOIDED', 'SPECIAL_TICKET', :tk1, null, :owner, 'NOT_REQUIRED', null,
    jsonb_build_object('issueUuid', :tk1, 'voidedAt', 1792605400000::bigint, 'reason', 'PRUEBA mal emitido')) = 'ACCEPTED'
    and pg_temp.ticket_status(:tk1) = 'VOIDED', 'la del dueño se acepta y el ticket queda anulado');

-- Patente duplicada (AB1234 sigue dentro: estadía 4).
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.entry_plate(:devF, :emp2, 66, :st11, 'WXYZ2345', 'AB1234', 'PRUEBA dos vehículos') = 'CONFLICT/patente_duplicada_sin_autorizacion',
    'un empleado con motivo no basta: queda en conflicto');
select pg_temp.ok(pg_temp.stay_status(:st11) = 'ACTIVE/AB1234' and pg_temp.incidents('DUPLICATE_ACTIVE_PLATE', 66) = 1,
    'la estadía se guarda igual (el vehículo está dentro) y deja la incidencia');
select pg_temp.login(:super);
select pg_temp.ok(pg_temp.entry_plate(:devF, :super, 67, :st12, 'XYZA2345', 'AB1234', null) = 'CONFLICT/patente_ya_activa',
    'sin motivo, ni la supervisora');
select pg_temp.ok(pg_temp.entry_plate(:devF, :super, 68, '52100000-0000-4000-8000-000000000013', 'YZAB2345', 'AB1234', 'PRUEBA remolque autorizado')
                  = 'ACCEPTED/patente_duplicada_autorizada', 'la supervisora con motivo autoriza la excepción');
select pg_temp.ok(pg_temp.incidents('AUTHORIZED_DUPLICATE_PLATE', 68) = 1, 'y queda la incidencia para auditoría');

-- ───────────────────────── H. Vigencia de 24 horas ─────────────────────────

\set shC  '''5a210000-0000-4000-8000-00000000000c'''
\set st13 '''52100000-0000-4000-8000-000000000023'''
\set st14 '''52100000-0000-4000-8000-000000000024'''
\set st15 '''52100000-0000-4000-8000-000000000025'''
\set st16 '''52100000-0000-4000-8000-000000000026'''
\set r14 '''a2100000-0000-4000-8000-000000000014'''
\set r15 '''a2100000-0000-4000-8000-000000000015'''
\set r16 '''a2100000-0000-4000-8000-000000000016'''
\set r17 '''a2100000-0000-4000-8000-000000000017'''
\set r18 '''a2100000-0000-4000-8000-000000000018'''
\set r19 '''a2100000-0000-4000-8000-000000000019'''

-- Las funciones de comprobación son del superusuario (ven sin RLS).
reset role;
create function pg_temp.stored_status(id uuid) returns text language plpgsql security definer as $$
begin return (select r.status from public.authorization_request r where r.id = stored_status.id); end $$;
create function pg_temp.expired_audits(p_req uuid) returns bigint language sql security definer as $$
    select count(*) from public.audit_log l where l.table_name = 'authorization_request' and l.row_id = p_req::text
       and l.action = 'UPDATE' and l.new_row ->> 'status' = 'EXPIRED' and l.old_row ->> 'status' <> 'EXPIRED'
$$;
create function pg_temp.age_decision(id uuid, ago interval) returns void language plpgsql as $$
begin
    alter table public.authorization_request disable trigger authorization_request_guard;
    update public.authorization_request set decided_at = now() - ago where authorization_request.id = age_decision.id;
    alter table public.authorization_request enable trigger authorization_request_guard;
end $$;
create function pg_temp.age_request(id uuid, ago interval) returns void language plpgsql as $$
begin
    alter table public.authorization_request disable trigger authorization_request_guard;
    update public.authorization_request set requested_at = now() - ago where authorization_request.id = age_request.id;
    alter table public.authorization_request enable trigger authorization_request_guard;
end $$;
grant execute on function pg_temp.stored_status(uuid), pg_temp.expired_audits(uuid) to authenticated;

set role authenticated;
select pg_temp.login(:emp2);
select public.register_device(:devF, 'PRUEBA Otro teléfono P21');
select pg_temp.ok(pg_temp.shift_op(:devF, :emp2, 70, 'SHIFT_OPENED', :shC,
    jsonb_build_object('shiftUuid', :shC, 'openedAt', 1792606000000::bigint, 'openingFloatClp', 5000)) = 'ACCEPTED'
                  and pg_temp.entry(:devF, :emp2, 71, :st13, :shC, :snapAuto) = 'ACCEPTED'
                  and pg_temp.entry(:devF, :emp2, 72, :st14, :shC, :snapAuto) = 'ACCEPTED'
                  and pg_temp.entry(:devF, :emp2, 73, :st15, :shC, :snapAuto) = 'ACCEPTED'
                  and pg_temp.entry(:devF, :emp2, 74, :st16, :shC, :snapAuto) = 'ACCEPTED',
    'caja C abierta con cuatro estadías');
select pg_temp.ok(public.request_authorization(:r14, 'EXIT_WITH_BALANCE', :st13, null, 'PRUEBA paga mañana', jsonb_build_object('maxBalanceClp', 1000), :devF) ->> 'status' = 'PENDING_AUTHORIZATION'
                  and public.request_authorization(:r15, 'EXIT_WITH_BALANCE', :st14, null, 'PRUEBA paga mañana', jsonb_build_object('maxBalanceClp', 1000), :devF) ->> 'status' = 'PENDING_AUTHORIZATION'
                  and public.request_authorization(:r16, 'STAY_VOID', :st15, null, 'PRUEBA entró por error', '{}', :devF) ->> 'status' = 'PENDING_AUTHORIZATION',
    'se piden dos salidas con saldo y una anulación');
select pg_temp.login(:owner);
select pg_temp.ok(public.decide_authorization(:r14, 'AUTHORIZED') ->> 'status' = 'AUTHORIZED'
                  and public.decide_authorization(:r15, 'AUTHORIZED') ->> 'status' = 'AUTHORIZED'
                  and public.decide_authorization(:r16, 'AUTHORIZED') ->> 'status' = 'AUTHORIZED', 'el dueño autoriza las tres');
select pg_temp.login(:emp2);
select pg_temp.ok((select v.expires_at = v.decided_at + interval '24 hours' and v.server_now is not null and v.status = 'AUTHORIZED'
                   from public.authorization_requests_view(array[:r14]::uuid[]) v),
    'la vista informa que una autorizada vence 24 h después de autorizarla, con la hora del servidor');

reset role;
select pg_temp.age_decision(:r14, interval '23 hours 59 minutes 59 seconds');
select pg_temp.age_decision(:r15, interval '24 hours');
select pg_temp.age_decision(:r16, interval '25 hours');
set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.req_status(:r14) = 'AUTHORIZED', 'a 1 segundo de las 24 h sigue vigente');
select pg_temp.ok(pg_temp.req_status(:r15) = 'EXPIRED' and pg_temp.req_status(:r16) = 'EXPIRED', 'a las 24 h exactas ya venció');
select pg_temp.ok((select v.status = 'EXPIRED' from public.authorization_requests_view(array[:r15]::uuid[]) v),
    'la vista del teléfono la informa vencida');
select pg_temp.ok(pg_temp.stay_status(:st14) like 'ACTIVE/%' and pg_temp.stay_status(:st15) like 'ACTIVE/%',
    'vencer no cierra ni anula la estadía');

select pg_temp.ok(pg_temp.close_auth(:devF, :emp2, 75, :st13, 1500, 500, :r14) = 'ACCEPTED' and pg_temp.req_status(:r14) = 'APPLIED',
    'dentro del plazo la salida con saldo se acepta y la autorización queda usada');
select pg_temp.ok(pg_temp.close_auth(:devF, :emp2, 76, :st14, 1500, 500, :r15) = 'CONFLICT/salida_con_saldo_sin_autorizacion: autorizacion_vencida',
    'vencida no autoriza la salida, aunque la hora de salida del teléfono sea anterior al vencimiento');
select pg_temp.ok(pg_temp.incidents('UNAUTHORIZED_EXIT_WITH_BALANCE', 76) = 1 and pg_temp.stored_status(:r15) = 'EXPIRED'
                  and pg_temp.expired_audits(:r15) = 1,
    'el intento deja incidencia, y la solicitud queda guardada EXPIRED con su registro en audit_log');
select pg_temp.ok(pg_temp.void_stay(:devF, :emp2, 77, :st15, 'AUTHORIZED', :r16) = 'REJECTED/autorizacion_vencida'
                  and pg_temp.stay_status(:st15) like 'ACTIVE/%' and pg_temp.incidents('EXPIRED_AUTHORIZATION_USE', 77) = 1,
    'una anulación con autorización vencida se rechaza, la estadía sigue activa y queda la incidencia');
select pg_temp.ok(pg_temp.void_stay(:devF, :emp2, 78, :st15, 'AUTHORIZED', :r16) = 'REJECTED/autorizacion_vencida'
                  and pg_temp.expired_audits(:r16) = 1, 'repetir el intento no vuelve a marcarla: un solo registro de vencimiento');

-- Decisión del dueño (29-10, 22:23): la salida hecha sin red antes de vencer que llega después
-- queda en conflicto con incidencia; reenviarla no duplica nada y no se cierra ni cobra dos veces.
reset role;
create function pg_temp.closes(stay uuid) returns bigint language plpgsql security definer as $$
begin return (select count(*) from public.operation o where o.stay_id = closes.stay and o.type = 'STAY_CLOSED'); end $$;
create function pg_temp.payments(stay uuid) returns bigint language plpgsql security definer as $$
begin return (select count(*) from public.payment p where p.stay_id = payments.stay); end $$;
grant execute on function pg_temp.closes(uuid), pg_temp.payments(uuid) to authenticated;
set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.close_auth(:devF, :emp2, 76, :st14, 1500, 500, :r15) like 'CONFLICT/salida_con_saldo_sin_autorizacion%'
                  and pg_temp.incidents('UNAUTHORIZED_EXIT_WITH_BALANCE', 76) = 1 and pg_temp.closes(:st14) = 1,
    'reenviar la misma salida (reintento tras la red) no crea otra salida ni otra incidencia');
select pg_temp.ok(pg_temp.close_auth(:devF, :emp2, 79, :st14, 1500, 500, :r15) = 'CONFLICT/estancia_ya_cerrada'
                  and pg_temp.payments(:st14) = 0 and pg_temp.req_status(:r15) = 'EXPIRED',
    'una segunda salida de la misma estadía no la cierra de nuevo ni cobra, y la autorización sigue vencida');

-- Todos los tipos vencen a las 24 h de aprobados: también corregir matrícula y anular un pago.
\set pay8 '''72100000-0000-4000-8000-000000000008'''
\set r20 '''a2100000-0000-4000-8000-000000000020'''
\set r21 '''a2100000-0000-4000-8000-000000000021'''
select pg_temp.ok(pg_temp.pay(:devF, :emp2, 80, :st16, :pay8, 'CASH', 500, :shC) = 'ACCEPTED'
                  and public.request_authorization(:r20, 'STAY_PLATE_CORRECTION', :st16, null, 'PRUEBA error de tecleo',
                      jsonb_build_object('plateBefore', 'PW74X', 'plateAfter', 'PW74Y', 'plateAfterRaw', 'PW74Y'), :devF) ->> 'status' = 'PENDING_AUTHORIZATION'
                  and public.request_authorization(:r21, 'PAYMENT_VOID', null, :pay8, 'PRUEBA cobro repetido', '{}', :devF) ->> 'status' = 'PENDING_AUTHORIZATION',
    'se pide corregir la matrícula y anular un pago de la caja C');
select pg_temp.login(:owner);
select pg_temp.ok(public.decide_authorization(:r20, 'AUTHORIZED') ->> 'status' = 'AUTHORIZED'
                  and public.decide_authorization(:r21, 'AUTHORIZED') ->> 'status' = 'AUTHORIZED', 'el dueño autoriza las dos');
reset role;
select pg_temp.age_decision(:r20, interval '24 hours');
select pg_temp.age_decision(:r21, interval '24 hours');
set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.fix_plate(:devF, :emp2, 81, :st16, 'PW74X', 'PW74Y', :r20) = 'REJECTED/autorizacion_vencida'
                  and pg_temp.stay_status(:st16) = 'ACTIVE/PW74X' and pg_temp.incidents('EXPIRED_AUTHORIZATION_USE', 81) = 1
                  and pg_temp.expired_audits(:r20) = 1,
    'corrección con autorización vencida: no se aplica, queda la incidencia y el vencimiento en auditoría');
select pg_temp.ok(pg_temp.void_pay(:devF, :emp2, 82, :st16, :pay8, 500, :r21, :shC) = 'REJECTED/autorizacion_vencida'
                  and pg_temp.pay_status(:pay8) = 'CONFIRMED' and pg_temp.incidents('EXPIRED_AUTHORIZATION_USE', 82) = 1
                  and pg_temp.expired_audits(:r21) = 1,
    'anulación de pago con autorización vencida: el pago sigue vigente, queda la incidencia y el vencimiento en auditoría');

-- Pendiente: 24 h desde que se pidió; la próxima solicitud de cualquiera la deja guardada.
select pg_temp.ok(public.request_authorization(:r17, 'STAY_VOID', :st16, null, 'PRUEBA nadie la decide', '{}', :devF) ->> 'status' = 'PENDING_AUTHORIZATION',
    'se pide anular la 16');
reset role;
select pg_temp.age_request(:r17, interval '24 hours');
set role authenticated;
select pg_temp.login(:emp2);
select pg_temp.ok(pg_temp.req_status(:r17) = 'EXPIRED' and pg_temp.stored_status(:r17) = 'PENDING_AUTHORIZATION',
    'a las 24 h de pedirla vence (aún sin guardar)');
select pg_temp.ok(public.request_authorization(:r18, 'STAY_VOID', :st16, null, 'PRUEBA de nuevo', '{}', :devF) ->> 'status' = 'PENDING_AUTHORIZATION'
                  and pg_temp.stored_status(:r17) = 'EXPIRED' and pg_temp.expired_audits(:r17) = 1,
    'al pedir de nuevo, la vencida queda guardada EXPIRED con su registro en audit_log');
select pg_temp.login(:owner);
select pg_temp.throws(format('select public.decide_authorization(%L, %L)', :r17, 'AUTHORIZED'), 'una pendiente vencida no se autoriza', '23514');

-- Nadie adelanta el vencimiento: pasar a EXPIRED una autorizada vigente se rechaza.
select pg_temp.ok(public.decide_authorization(:r18, 'AUTHORIZED') ->> 'status' = 'AUTHORIZED', 'el dueño autoriza la nueva');
reset role;
select pg_temp.throws(format('update public.authorization_request set status = %L where id = %L', 'EXPIRED', :r18),
    'una autorizada vigente no se puede marcar vencida', '23514');
select pg_temp.ok(app.expire_overdue_authorizations() = 0 and pg_temp.stored_status(:r18) = 'AUTHORIZED',
    'el barrido no toca las vigentes');
select pg_temp.throws(format('update public.authorization_request set status = %L where id = %L', 'AUTHORIZED', :r15),
    'una vencida no vuelve a autorizarse', '23514');
set role authenticated;
reset role;

select current_setting('t.n') as total \gset
\echo == P21: :total comprobaciones en verde
rollback;
