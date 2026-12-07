-- Prueba de la propuesta P20 (../20261028000700_bloqueo_cobro_recibido.sql), que va después
-- de P19. La corren supabase/local/validar_propuesta_p20.sh y la CI «Supabase base de datos».
-- Sirve sobre una base sin P19 (la aplica aquí) o con P19 ya aplicada.
--
-- Comprueba el antes (con P19 sola, un débito conciliado directo como recibido deja cobrar
-- de nuevo: desde el mismo teléfono se acepta, desde otro el cobro se crea igual) y el
-- después, con cada caso pedido para P20:
--    1. recibido y nuevo cobro desde el mismo teléfono: rechazado;
--    2. recibido y nuevo cobro desde otro teléfono (y de cualquier rol): rechazado;
--    3. no recibido sin habilitación: rechazado;
--    4. resolver la incidencia sin habilitación: sigue rechazado;
--    5. una habilitación autorizada y con motivo permite un solo nuevo intento;
--    6. repetir la habilitación: idempotente con el mismo id, rechazada con otro;
--    7. repetir el mismo id de operación no duplica;
--    9. el empleado no habilita ni se salta el bloqueo;
--   10. una estadía independiente se cobra normal.
-- El caso 8 (envíos simultáneos) necesita dos sesiones con datos confirmados: está en
-- p20_concurrencia.sh. Datos sintéticos PRUEBA; termina en ROLLBACK y comprueba que no quedó nada.

\set QUIET on
\set ON_ERROR_STOP on
begin;

-- P19 a P22 ya son migraciones (versiones de DEV). Para probar el antes y el después,
-- dentro de esta transacción se revierten las posteriores a lo que prueba este archivo.
\ir ../revertir_p22.sql
\ir ../revertir_p21.sql
\ir ../revertir_p20.sql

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

create function pg_temp.send(dev uuid, op_id uuid, seq int, typ text, ent_type text, ent uuid, stay uuid,
                             actor uuid, auth text, payload jsonb) returns jsonb language sql as $$
    select public.ingest_operations(dev, jsonb_build_array(jsonb_build_object(
        'operationId', op_id, 'seq', seq, 'type', typ, 'entityType', ent_type, 'entityUuid', ent,
        'stayUuid', stay, 'causationOperationId', null, 'deviceId', dev, 'actorUserRef', actor,
        'shiftRef', null, 'authorization', auth, 'schemaVersion', 1, 'payload', payload,
        'createdAt', 1792600000000::bigint))) -> 0
$$;

create function pg_temp.entry(dev uuid, actor uuid, n int, stay uuid) returns text language sql as $$
    select pg_temp.send(dev, ('0e200000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid, n, 'STAY_ENTRY_REGISTERED', 'STAY',
        stay, stay, actor, 'NOT_REQUIRED',
        jsonb_build_object('stayUuid', stay, 'publicCode', 'PVC' || substr('23456789', n % 8 + 1, 1) || substr('ABCDEFGH', n % 7 + 1, 1) || 'XYZ',
            'plate', 'PVC' || n || '2', 'plateRaw', 'PVC' || n || '2', 'entryAt', 1792600000000::bigint, 'tariffVersion', 1,
            'tariffSnapshot', 'v=1;name=PRUEBA;mode=PER_BLOCK;price=900;unit=30', 'duplicateReason', null)) ->> 'status'
$$;

-- Cobro de una estadía; kind = CASH o ELECTRONIC; auth = lo que declara el teléfono.
create function pg_temp.pay(dev uuid, actor uuid, op_id uuid, seq int, stay uuid, pay uuid, kind text, amount bigint,
                            auth text default 'NOT_REQUIRED') returns jsonb language sql as $$
    select pg_temp.send(dev, op_id, seq, 'PAYMENT_REGISTERED', 'PAYMENT', pay, stay, actor, auth,
        jsonb_build_object('paymentUuid', pay, 'stayUuid', stay, 'amountClp', amount,
            'methodName', case kind when 'CASH' then 'Efectivo' else 'Débito' end, 'methodKind', kind,
            'verification', case kind when 'CASH' then 'CASH_RECEIVED' else 'DECLARED_UNVERIFIED' end,
            'reference', null, 'paidAt', 1792601800000::bigint, 'idempotencyKey', 'prueba-p20-' || pay))
$$;

-- Cobros de la estadía según la base, sin RLS (cada teléfono solo ve los suyos). plpgsql y
-- dentro de un CASE después del envío: así se evalúa después y ve lo que el envío escribió.
create function pg_temp.pagos(stay uuid) returns bigint language plpgsql security definer as $$
begin
    return (select count(*) from public.payment where stay_id = stay);
end $$;

grant execute on function pg_temp.send(uuid, uuid, int, text, text, uuid, uuid, uuid, text, jsonb),
    pg_temp.entry(uuid, uuid, int, uuid), pg_temp.pay(uuid, uuid, uuid, int, uuid, uuid, text, bigint, text),
    pg_temp.pagos(uuid) to authenticated;

\set owner '''b2000000-0000-4000-8000-000000000001'''
\set super '''b2000000-0000-4000-8000-000000000002'''
\set emp   '''b2000000-0000-4000-8000-000000000003'''
\set emp2  '''b2000000-0000-4000-8000-000000000004'''
\set devE  '''d2000000-0000-4000-8000-00000000000e'''
\set devF  '''d2000000-0000-4000-8000-00000000000f'''
\set devS  '''d2000000-0000-4000-8000-000000000010'''
\set devO  '''d2000000-0000-4000-8000-000000000011'''
-- Estadías: R recibido directo, L no recibido y luego recibido, N no recibido, I y J independientes.
\set stR '''52000000-0000-4000-8000-000000000001'''
\set stL '''52000000-0000-4000-8000-000000000002'''
\set stN '''52000000-0000-4000-8000-000000000003'''
\set stI '''52000000-0000-4000-8000-000000000004'''
\set stJ '''52000000-0000-4000-8000-000000000005'''
\set payR '''72000000-0000-4000-8000-000000000001'''
\set payL '''72000000-0000-4000-8000-000000000002'''
\set payN '''72000000-0000-4000-8000-000000000003'''
\set payN2 '''72000000-0000-4000-8000-000000000004'''
\set payN3 '''72000000-0000-4000-8000-000000000005'''
\set payI '''72000000-0000-4000-8000-000000000006'''
\set payJ '''72000000-0000-4000-8000-000000000007'''
\set payX1 '''72000000-0000-4000-8000-000000000011'''
\set payX2 '''72000000-0000-4000-8000-000000000012'''
\set payX3 '''72000000-0000-4000-8000-000000000013'''
\set payX4 '''72000000-0000-4000-8000-000000000014'''
\set payX5 '''72000000-0000-4000-8000-000000000015'''
\set payX6 '''72000000-0000-4000-8000-000000000016'''
\set payX7 '''72000000-0000-4000-8000-000000000017'''
\set oX1 '''0b200000-0000-4000-8000-000000000011'''
\set oN2 '''0b200000-0000-4000-8000-000000000004'''
\set ra1 '''a2000000-0000-4000-8000-000000000001'''
\set ra2 '''a2000000-0000-4000-8000-000000000002'''

-- P19 puede venir ya aplicada (como en dev) o no (base con las migraciones hasta P18).
select to_regclass('public.payment_retry_authorization') is null as falta_p19 \gset
\if :falta_p19
\ir ../../migrations/20261028040000_ejecucion_y_bloqueos.sql
\endif

insert into auth.users (id, email) values
    (:owner, 'dueno.p20@estacionamiento.invalid'),
    (:super, 'supervisora.p20@estacionamiento.invalid'),
    (:emp, 'empleado.p20@estacionamiento.invalid'),
    (:emp2, 'empleado2.p20@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño P20', 'OWNER', true),
    (:super, 'PRUEBA Supervisora P20', 'SUPERVISOR', true),
    (:emp, 'PRUEBA Empleado P20', 'EMPLOYEE', true),
    (:emp2, 'PRUEBA Empleado 2 P20', 'EMPLOYEE', true);

-- ───────────────────────── Datos (con P19) ─────────────────────────

set role authenticated;
select pg_temp.login(:emp);
select public.register_device(:devE, 'PRUEBA Teléfono P20');
select pg_temp.ok(pg_temp.entry(:devE, :emp, 1, :stR) = 'ACCEPTED' and pg_temp.entry(:devE, :emp, 2, :stL) = 'ACCEPTED'
                  and pg_temp.entry(:devE, :emp, 3, :stN) = 'ACCEPTED' and pg_temp.entry(:devE, :emp, 4, :stI) = 'ACCEPTED'
                  and pg_temp.entry(:devE, :emp, 5, :stJ) = 'ACCEPTED',
    'el empleado registra cinco ingresos');
select pg_temp.ok((pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000001', 6, :stR, :payR, 'ELECTRONIC', 2700) ->> 'status') = 'ACCEPTED'
                  and (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000002', 7, :stL, :payL, 'ELECTRONIC', 1800) ->> 'status') = 'ACCEPTED'
                  and (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000003', 8, :stN, :payN, 'ELECTRONIC', 900) ->> 'status') = 'ACCEPTED',
    'cobra tres débitos desde su teléfono');

select pg_temp.login(:emp2);
select public.register_device(:devF, 'PRUEBA Otro teléfono P20');
select pg_temp.login(:super);
select public.register_device(:devS, 'PRUEBA Teléfono supervisora P20');
select pg_temp.login(:owner);
select public.register_device(:devO, 'PRUEBA Teléfono dueño P20');

-- El dueño concilia: R recibido directo; L no recibido y después recibido; N no recibido.
select public.reconcile_payment('4c200000-0000-4000-8000-000000000001', :payR, 'RECEIVED', 'PRUEBA abono en cartola');
select public.reconcile_payment('4c200000-0000-4000-8000-000000000002', :payL, 'NOT_RECEIVED', 'PRUEBA sin abono');
select public.reconcile_payment('4c200000-0000-4000-8000-000000000003', :payL, 'RECEIVED', 'PRUEBA llegó tarde');
select public.reconcile_payment('4c200000-0000-4000-8000-000000000004', :payN, 'NOT_RECEIVED', 'PRUEBA sin abono');
reset role;
select id as inc_n from public.incident where payment_id = :payN and type = 'ELECTRONIC_PAYMENT_NOT_RECEIVED' \gset

-- ───────────────────────── Antes de P20, con P19 sola (se deshace) ─────────────────────────

savepoint antes;
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, :oX1, 20, :stR, :payX1, 'CASH', 2700) ->> 'status') = 'ACCEPTED'
                  then pg_temp.pagos(:stR) = 2 else false end,
    'ANTES: con el débito conciliado directo como recibido, otro cobro desde el mismo teléfono se acepta (el defecto)');
select pg_temp.login(:emp2);
select pg_temp.ok(case when (pg_temp.pay(:devF, :emp2, '0b200000-0000-4000-8000-000000000012', 1, :stR, :payX2, 'CASH', 2700) ->> 'note') = 'posible_cobro_doble'
                  then pg_temp.pagos(:stR) = 3 else false end,
    'ANTES: desde otro teléfono queda en conflicto, pero el cobro se crea igual');
reset role;
select current_setting('t.n') as n_antes \gset
rollback to savepoint antes;
select set_config('t.n', :'n_antes', false);

-- ───────────────────────── Se aplica P20 (solo en esta transacción) ─────────────────────────

select count(*) as pagos_antes from public.payment \gset
select count(*) as incidencias_antes from public.incident \gset
select count(*) as operaciones_antes from public.operation \gset
\ir ../../migrations/20261028050000_bloqueo_cobro_recibido.sql

select pg_temp.ok((select count(*) from public.payment) = :pagos_antes
                  and (select count(*) from public.incident) = :incidencias_antes
                  and (select count(*) from public.operation) = :operaciones_antes,
    'aplicar P20 no cambia pagos, incidencias ni operaciones');
select pg_temp.ok(
    (select p.prosecdef and p.proconfig = array['search_path=""'] and p.provolatile = 'v'
            and pg_get_function_result(p.oid) = 'TABLE(payment_id uuid, note text)'
     from pg_proc p join pg_namespace n on n.oid = p.pronamespace
     where n.nspname = 'app' and p.proname = 'charge_block'),
    'app.charge_block sigue SECURITY DEFINER, search_path vacío y misma firma; ahora VOLATILE (bloquea la estadía)');
select pg_temp.ok(not has_function_privilege('authenticated', 'app.charge_block(uuid)', 'execute')
                  and not has_function_privilege('anon', 'app.charge_block(uuid)', 'execute'),
    'nadie de la API puede llamar a app.charge_block');

set role authenticated;

-- 1. Recibido y nuevo cobro desde el mismo teléfono.
select pg_temp.login(:emp);
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, :oX1, 20, :stR, :payX1, 'CASH', 2700)
                   @> '{"status": "CONFLICT", "note": "cobro_con_pago_recibido"}')
                  then pg_temp.pagos(:stR) = 1 else false end,
    '1. pago recibido directo: otro cobro desde el mismo teléfono se rechaza (cobro_con_pago_recibido) y no se crea');
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000013', 21, :stR, :payX3, 'ELECTRONIC', 100)
                   ->> 'note') = 'cobro_con_pago_recibido'
                  then pg_temp.pagos(:stR) = 1 else false end,
    '1. tampoco con otro medio ni otro importe');
reset role;
select pg_temp.ok((select count(*) from public.incident i
                   where i.type = 'POSSIBLE_DOUBLE_CHARGE' and i.payment_id = :payR
                     and i.operation_id = :oX1) = 1,
    '1. queda una incidencia de posible cobro doble ligada al pago recibido');
set role authenticated;

-- 2. Recibido y nuevo cobro desde otro teléfono, de cualquier rol.
select pg_temp.login(:emp2);
select pg_temp.ok(case when (pg_temp.pay(:devF, :emp2, '0b200000-0000-4000-8000-000000000014', 1, :stR, :payX4, 'CASH', 2700)
                   ->> 'note') = 'cobro_con_pago_recibido'
                  then pg_temp.pagos(:stR) = 1 else false end,
    '2. desde otro teléfono también se rechaza y el cobro no se crea');
select pg_temp.login(:super);
select pg_temp.ok((pg_temp.pay(:devS, :super, '0b200000-0000-4000-8000-000000000015', 1, :stR, :payX5, 'CASH', 2700)
                   ->> 'note') = 'cobro_con_pago_recibido',
    '2. desde el teléfono de la supervisora, igual');
select pg_temp.login(:owner);
select pg_temp.ok(case when (pg_temp.pay(:devO, :owner, '0b200000-0000-4000-8000-000000000016', 1, :stR, :payX6, 'CASH', 2700)
                   ->> 'note') = 'cobro_con_pago_recibido'
                  then pg_temp.pagos(:stR) = 1 else false end,
    '2. desde el teléfono del dueño, igual: la regla no depende del rol');
select pg_temp.login(:emp);
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000017', 22, :stL, :payX7, 'CASH', 1800)
                   ->> 'note') = 'cobro_con_pago_recibido'
                  then pg_temp.pagos(:stL) = 1 else false end,
    'no recibido y después recibido: sigue rechazado (regla de P19)');

-- 3. No recibido sin habilitación.
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000021', 23, :stN, '72000000-0000-4000-8000-000000000021', 'CASH', 900)
                   ->> 'note') = 'cobro_con_pago_en_investigacion'
                  then pg_temp.pagos(:stN) = 1 else false end,
    '3. no recibido sin habilitación: rechazado (cobro_con_pago_en_investigacion)');
select pg_temp.login(:emp2);
select pg_temp.ok(case when (pg_temp.pay(:devF, :emp2, '0b200000-0000-4000-8000-000000000022', 2, :stN, '72000000-0000-4000-8000-000000000022', 'CASH', 900)
                   ->> 'note') = 'cobro_con_pago_en_investigacion'
                  then pg_temp.pagos(:stN) = 1 else false end,
    '3. también desde otro teléfono');

-- 4. Resolver la incidencia no habilita.
select pg_temp.login(:super);
select pg_temp.ok((public.resolve_incident(:'inc_n', 'PRUEBA revisado con el banco') ->> 'status') = 'RESOLVED',
    '4. la supervisora resuelve la incidencia del pago no recibido');
select pg_temp.login(:emp);
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000023', 24, :stN, '72000000-0000-4000-8000-000000000023', 'CASH', 900)
                   ->> 'note') = 'cobro_con_pago_en_investigacion'
                  then pg_temp.pagos(:stN) = 1 else false end,
    '4. resuelta y sin habilitación: sigue rechazado');

-- 9. El empleado no habilita ni se salta el bloqueo.
select pg_temp.throws(format('select public.authorize_payment_retry(%L, %L, %L)', :ra2, :payN, 'PRUEBA me habilito'),
    '9. el empleado no puede habilitar un nuevo cobro', '42501');
select pg_temp.throws(format('select * from app.charge_block(%L)', :stN),
    '9. el empleado no puede consultar ni llamar al bloqueo directamente', '42501');
select pg_temp.throws(format('insert into public.payment_retry_authorization (id, payment_id, note, authorized_by) values (%L, %L, %L, %L)',
                             :ra2, :payN, 'PRUEBA directo', :emp),
    '9. el empleado no puede escribir una habilitación directamente', '42501');
select pg_temp.throws(format('select public.reconcile_payment(%L, %L, %L, %L)', '4c200000-0000-4000-8000-000000000009', :payR,
                             'NOT_RECEIVED', 'PRUEBA cambio la conciliación'),
    '9. el empleado no puede conciliar para cambiar el bloqueo', '42501');
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000024', 25, :stR, '72000000-0000-4000-8000-000000000024', 'CASH', 2700,
                               'AUTHORIZED') ->> 'note') = 'cobro_con_pago_recibido'
                  and (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000025', 26, :stN, '72000000-0000-4000-8000-000000000025', 'CASH', 900,
                               'AUTHORIZED') ->> 'note') = 'cobro_con_pago_en_investigacion'
                  then pg_temp.pagos(:stR) = 1 and pg_temp.pagos(:stN) = 1 else false end,
    '9. declarar el envío como AUTHORIZED no salta el bloqueo');
select pg_temp.login(:super);
select pg_temp.throws(format('select public.authorize_payment_retry(%L, %L, %L)', :ra2, :payR, 'PRUEBA reintento'),
    '9. ni la supervisora habilita un nuevo cobro de un pago recibido', '23514');

-- 5. Habilitación autorizada y con motivo: un solo nuevo intento.
select pg_temp.throws(format('select public.authorize_payment_retry(%L, %L, %L)', :ra1, :payN, '  '),
    '5. sin motivo no se habilita', '22023');
select pg_temp.ok((public.authorize_payment_retry(:ra1, :payN, 'PRUEBA el banco confirma que no hubo cargo') ->> 'duplicate') = 'false',
    '5. la supervisora habilita un nuevo intento con motivo');
reset role;
select pg_temp.ok(exists (select 1 from public.payment_retry_authorization a
                          where a.id = :ra1 and a.authorized_by = :super and a.note like 'PRUEBA el banco%')
                  and exists (select 1 from public.audit_log l where l.table_name = 'payment_retry_authorization'
                                and l.row_id = (:ra1)::text),
    '5. queda registrada con quién y por qué, y auditada');
set role authenticated;
select pg_temp.login(:emp);
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, :oN2, 27, :stN, :payN2, 'CASH', 900) ->> 'status') = 'ACCEPTED'
                  then pg_temp.pagos(:stN) = 2 else false end,
    '5. el nuevo intento se acepta');
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000005', 28, :stN, :payN3, 'CASH', 900)
                   ->> 'note') = 'reintento_ya_usado'
                  then pg_temp.pagos(:stN) = 2 else false end,
    '5. un segundo intento se rechaza (reintento_ya_usado)');
select pg_temp.login(:emp2);
select pg_temp.ok(case when (pg_temp.pay(:devF, :emp2, '0b200000-0000-4000-8000-000000000026', 3, :stN, '72000000-0000-4000-8000-000000000026', 'CASH', 900)
                   ->> 'note') = 'reintento_ya_usado'
                  then pg_temp.pagos(:stN) = 2 else false end,
    '5. también desde otro teléfono');

-- 6. Repetir la habilitación.
select pg_temp.login(:super);
select pg_temp.ok((public.authorize_payment_retry(:ra1, :payN, 'PRUEBA el banco confirma que no hubo cargo') ->> 'duplicate') = 'true',
    '6. repetir la misma habilitación (mismo id) devuelve lo guardado');
select pg_temp.login(:owner);
select pg_temp.throws(format('select public.authorize_payment_retry(%L, %L, %L)', :ra2, :payN, 'PRUEBA otra vez'),
    '6. una segunda habilitación del mismo pago se rechaza, también para el dueño', '23514');
reset role;
select pg_temp.ok((select count(*) from public.payment_retry_authorization where payment_id = :payN) = 1,
    '6. sigue habiendo una sola habilitación');
set role authenticated;

-- 7. Repetir el mismo id de operación.
select pg_temp.login(:emp);
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, :oN2, 27, :stN, :payN2, 'CASH', 900) ->> 'status') = 'DUPLICATE'
                  then pg_temp.pagos(:stN) = 2 else false end,
    '7. reenviar el nuevo intento (mismo id) da DUPLICATE y no crea otro cobro');
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, :oX1, 20, :stR, :payX1, 'CASH', 2700) ->> 'status') = 'CONFLICT'
                  then pg_temp.pagos(:stR) = 1 else false end,
    '7. reenviar un cobro bloqueado devuelve lo guardado (CONFLICT) y no crea nada');
reset role;
select pg_temp.ok((select count(*) from public.incident where operation_id = :oX1) = 1,
    '7. ni otra incidencia');
set role authenticated;
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000027', 29, :stN, :payN2, 'CASH', 900) ->> 'note') = 'cobro_ya_existe'
                  then pg_temp.pagos(:stN) = 2 else false end,
    '7. el mismo cobro con otro id de operación se rechaza (cobro_ya_existe)');

-- 10. Estadías independientes.
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000006', 30, :stI, :payI, 'CASH', 900) ->> 'status') = 'ACCEPTED'
                  then pg_temp.pagos(:stI) = 1 else false end,
    '10. una estadía sin pagos conciliados se cobra normal');
select pg_temp.login(:emp2);
select pg_temp.ok(case when (pg_temp.pay(:devF, :emp2, '0b200000-0000-4000-8000-000000000007', 4, :stJ, :payJ, 'ELECTRONIC', 900) ->> 'status') = 'ACCEPTED'
                  then pg_temp.pagos(:stJ) = 1 else false end,
    '10. también desde otro teléfono');
select pg_temp.login(:emp);
select pg_temp.ok(case when (pg_temp.pay(:devE, :emp, '0b200000-0000-4000-8000-000000000028', 31, :stJ, '72000000-0000-4000-8000-000000000028', 'CASH', 900)
                   ->> 'note') = 'posible_cobro_doble'
                  then pg_temp.pagos(:stJ) = 2 else false end,
    '10. sin conciliar, un segundo cobro desde otro teléfono sigue como antes (posible_cobro_doble, el cobro se crea)');
reset role;

select current_setting('t.n') as n_total \gset
rollback;

-- Fuera de la transacción: no quedó nada de la prueba.
do $$
begin
    if exists (select 1 from auth.users where email like '%.p20@estacionamiento.invalid')
       or exists (select 1 from public.payment where id::text like '72000000-%')
       or exists (select 1 from public.stay where id::text like '52000000-%')
       or exists (select 1 from public.operation where id::text like '0b200000-%' or id::text like '0e200000-%')
       or exists (select 1 from public.device where id::text like 'd2000000-%') then
        raise exception 'FALLA: quedaron datos de la prueba P20';
    end if;
end $$;
\echo 'ok - tras el ROLLBACK no queda ningún dato de la prueba'
\echo 'P20:' :n_total 'comprobaciones'
