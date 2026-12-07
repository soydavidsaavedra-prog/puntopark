-- Datos PRUEBA para la prueba de punta a punta del panel. Para el Supabase LOCAL del
-- runner de CI (o uno local en Docker). Contra un proyecto remoto, solo un staging
-- aislado, vacío y con autorización del dueño; nunca dev ni producción.
-- Espera las cuentas ya creadas en auth.users con los correos de abajo.
--
--   psql "$DB_URL" -v ON_ERROR_STOP=1 -f web/e2e/seed.sql

\set ON_ERROR_STOP on
begin;

insert into public.profile (id, display_name, role)
select id,
       case email when 'dueno.panel@example.com' then 'PRUEBA Dueño'
                  when 'supervisora.panel@example.com' then 'PRUEBA Supervisora' else 'PRUEBA Empleado' end,
       case email when 'dueno.panel@example.com' then 'OWNER'
                  when 'supervisora.panel@example.com' then 'SUPERVISOR' else 'EMPLOYEE' end
from auth.users where email like '%.panel@example.com';

-- El empleado envía desde su teléfono, igual que la app: entrada, cobro y salida.
select set_config('t.emp', (select id::text from auth.users where email = 'empleado.panel@example.com'), false);
select set_config('t.now', ((extract(epoch from now()) * 1000)::bigint)::text, false);
select set_config('request.jwt.claims', json_build_object('sub', current_setting('t.emp'), 'role', 'authenticated')::text, false);
set local role authenticated;

select public.register_device('de000000-0000-4000-8000-0000000000e2', 'PRUEBA Teléfono E2E');

with ops(ord, op) as (values
  (1, jsonb_build_object('operationId', 'e2000000-0000-4000-8000-000000000001', 'seq', 1, 'type', 'STAY_ENTRY_REGISTERED',
     'entityType', 'STAY', 'entityUuid', 'e2500000-0000-4000-8000-00000000000a', 'stayUuid', 'e2500000-0000-4000-8000-00000000000a',
     'causationOperationId', null, 'deviceId', 'de000000-0000-4000-8000-0000000000e2', 'actorUserRef', current_setting('t.emp'),
     'shiftRef', null, 'authorization', 'NOT_REQUIRED', 'schemaVersion', 1, 'createdAt', current_setting('t.now')::bigint,
     'payload', jsonb_build_object('stayUuid', 'e2500000-0000-4000-8000-00000000000a', 'publicCode', 'EEEA2345', 'plate', 'PRBE2E',
        'plateRaw', 'PRBE2E', 'entryAt', current_setting('t.now')::bigint - 600000, 'tariffVersion', 1,
        'tariffSnapshot', 'v=1;name=PRUEBA+Camiones;mode=PER_BLOCK;price=1500;unit=30;grace=0;qm=TRUCK', 'duplicateReason', null))),
  (2, jsonb_build_object('operationId', 'e2000000-0000-4000-8000-000000000002', 'seq', 2, 'type', 'STAY_ENTRY_REGISTERED',
     'entityType', 'STAY', 'entityUuid', 'e2500000-0000-4000-8000-00000000000b', 'stayUuid', 'e2500000-0000-4000-8000-00000000000b',
     'causationOperationId', null, 'deviceId', 'de000000-0000-4000-8000-0000000000e2', 'actorUserRef', current_setting('t.emp'),
     'shiftRef', null, 'authorization', 'NOT_REQUIRED', 'schemaVersion', 1, 'createdAt', current_setting('t.now')::bigint,
     'payload', jsonb_build_object('stayUuid', 'e2500000-0000-4000-8000-00000000000b', 'publicCode', 'EEEB3456', 'plate', 'PRBF2E',
        'plateRaw', 'PRBF2E', 'entryAt', current_setting('t.now')::bigint - 1200000, 'tariffVersion', 1,
        'tariffSnapshot', 'v=1;name=PRUEBA+General;mode=PER_BLOCK;price=900;unit=30;grace=0;qm=GENERAL', 'duplicateReason', null))),
  (3, jsonb_build_object('operationId', 'e2000000-0000-4000-8000-000000000003', 'seq', 3, 'type', 'PAYMENT_REGISTERED',
     'entityType', 'PAYMENT', 'entityUuid', 'e2700000-0000-4000-8000-00000000000b', 'stayUuid', 'e2500000-0000-4000-8000-00000000000b',
     'causationOperationId', 'e2000000-0000-4000-8000-000000000002', 'deviceId', 'de000000-0000-4000-8000-0000000000e2',
     'actorUserRef', current_setting('t.emp'), 'shiftRef', null, 'authorization', 'NOT_REQUIRED', 'schemaVersion', 1,
     'createdAt', current_setting('t.now')::bigint,
     'payload', jsonb_build_object('paymentUuid', 'e2700000-0000-4000-8000-00000000000b', 'stayUuid', 'e2500000-0000-4000-8000-00000000000b',
        'amountClp', 900, 'methodName', 'Efectivo', 'methodKind', 'CASH', 'verification', 'CASH_RECEIVED', 'reference', null,
        'paidAt', current_setting('t.now')::bigint - 60000, 'idempotencyKey', 'prueba-e2e-k'))),
  (4, jsonb_build_object('operationId', 'e2000000-0000-4000-8000-000000000004', 'seq', 4, 'type', 'STAY_CLOSED',
     'entityType', 'STAY', 'entityUuid', 'e2500000-0000-4000-8000-00000000000b', 'stayUuid', 'e2500000-0000-4000-8000-00000000000b',
     'causationOperationId', 'e2000000-0000-4000-8000-000000000002', 'deviceId', 'de000000-0000-4000-8000-0000000000e2',
     'actorUserRef', current_setting('t.emp'), 'shiftRef', null, 'authorization', 'NOT_REQUIRED', 'schemaVersion', 1,
     'createdAt', current_setting('t.now')::bigint,
     'payload', jsonb_build_object('stayUuid', 'e2500000-0000-4000-8000-00000000000b', 'exitAt', current_setting('t.now')::bigint - 60000,
        'totalClp', 900, 'paidClp', 900, 'balanceClp', 0, 'chargeBreakdown', '1 bloque', 'paymentUuid', 'e2700000-0000-4000-8000-00000000000b')))
)
-- Un solo lote, en orden, como lo manda la app.
select public.ingest_operations('de000000-0000-4000-8000-0000000000e2', (select jsonb_agg(op order by ord) from ops));

select public.request_authorization('e2a00000-0000-4000-8000-000000000001', 'STAY_VOID', 'e2500000-0000-4000-8000-00000000000a', null,
                                    'PRUEBA entró por error');
reset role;

insert into public.incident (type, stay_id, description)
values ('MANUAL', 'e2500000-0000-4000-8000-00000000000a', 'PRUEBA incidencia para el panel');

-- Si algo no quedó como se espera, la prueba no sirve: se corta aquí.
do $$
begin
    if (select count(*) from public.stay where plate in ('PRBE2E', 'PRBF2E')) <> 2
       or (select count(*) from public.payment where idempotency_key = 'prueba-e2e-k') <> 1
       or (select count(*) from public.operation where id::text like 'e2000000-%' and result = 'ACCEPTED') <> 4
       or (select count(*) from public.profile where display_name like 'PRUEBA %') <> 3 then
        raise exception 'Semilla E2E incompleta';
    end if;
end $$;
commit;
