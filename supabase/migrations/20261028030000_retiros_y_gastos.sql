-- P17: retiros y gastos de quien no es supervisora ni dueño quedan en revisión;
-- tipo de movimiento EXPENSE (gasto). Aplicada en estacionamiento-dev por el dueño
-- desde el SQL Editor el 28-10-2026 (apply_migration no pudo confirmarse);
-- registrada en el historial como 20261028030000 `retiros_y_gastos`. Copia literal
-- de supabase/propuestas/20261028000400_retiros_y_gastos.sql desde la línea
-- «-- Problema». Reversión (junto con P18): supabase/propuestas/revertir_p17_p18.sql.
--
-- Problema: un empleado registra retiros de efectivo y el servidor los acepta;
-- nadie los revisa. Tampoco existe el gasto como movimiento propio, así que se
-- anota como retiro o ajuste y el cierre no lo separa.
--
-- Qué cambia:
--   1. Gasto: tipo nuevo EXPENSE en cash_movement (positivo, como un retiro).
--      Resta del efectivo esperado en el teléfono, pero se suma aparte.
--   2. Retiros y gastos (decisión del dueño del 27-10-2026: los gastos, igual que
--      los retiros): si la sesión que envía CASH_MOVEMENT_REGISTERED de tipo
--      WITHDRAWAL o EXPENSE no es un perfil SUPERVISOR u OWNER activo, la operación
--      queda en CONFLICT ('retiro_sin_permiso' / 'gasto_sin_permiso') con una
--      incidencia UNAUTHORIZED_CASH_WITHDRAWAL / UNAUTHORIZED_CASH_EXPENSE. El
--      movimiento se guarda igual: el dinero ya salió del cajón y el arqueo lo usa.
--   3. Revisión: un movimiento en CONFLICT no es un retiro confirmado. Lo confirma
--      (APPROVED) o no (REJECTED) una supervisora o el dueño con
--      public.review_cash_movement, en la tabla cash_movement_review, que solo
--      admite inserciones. Retiro confirmado = operación ACCEPTED, o CONFLICT con
--      revisión APPROVED. Resolver la incidencia NO aprueba el movimiento, y
--      aprobarlo NO resuelve la incidencia: son dos hechos distintos.
--   4. Estado de revisión para el teléfono: public.my_operation_reviews devuelve,
--      solo para operaciones enviadas por la misma cuenta, el resultado, la
--      incidencia (tipo y si está resuelta) y la revisión del movimiento.
--
-- De dónde sale el rol: de public.profile para p_uid = auth.uid() (JWT de Supabase
-- Auth), igual que P15. Nada del lote decide el rol.
--
-- Qué NO cambia:
--   - Ingresos de caja (DEPOSIT) y ajustes (ADJUSTMENT): mismas reglas que hoy.
--   - Qué pasa con la caja si un retiro queda «no aprobado»: no está definido; la
--     revisión solo lo registra, no mueve dinero ni cambia el cierre.
--   - Ningún otro tipo de operación, tabla, permiso ni política.
--
-- Atomicidad: mismo bloque begin … exception de ingest_one_v2. Movimiento,
-- operación e incidencia se guardan juntos o la operación queda REJECTED sin nada.
-- Idempotencia: un reenvío con el mismo operationId devuelve el resultado guardado.
-- review_cash_movement es idempotente por su id.
--
-- app.ingest_one_v2 y app.payload_v2_error se reemplazan con el cuerpo vigente
-- (20261028000100 y 20261022000100) más las líneas marcadas «P17».
--
-- Pruebas: supabase/propuestas/pruebas/p17_retiros_y_gastos.sql con
-- supabase/local/validar_propuesta_p17.sh.

-- ───────────────────────── 1. Gasto ─────────────────────────

alter table public.cash_movement drop constraint cash_movement_type_check;
alter table public.cash_movement add constraint cash_movement_type_check
    check (type in ('DEPOSIT', 'WITHDRAWAL', 'ADJUSTMENT', 'EXPENSE'));

alter table public.incident drop constraint incident_type_check;
alter table public.incident add constraint incident_type_check check (type in (
    'DUPLICATE_PUBLIC_CODE', 'DUPLICATE_ACTIVE_PLATE', 'POSSIBLE_DOUBLE_CHARGE',
    'DOUBLE_CLOSE', 'CLOSE_AFTER_VOID', 'UNAUTHORIZED_VOID',
    'UNAUTHORIZED_PLATE_CORRECTION', 'PLATE_CORRECTION_MISMATCH', 'PAYMENT_ON_VOIDED_STAY',
    'MANUAL',
    'UNAUTHORIZED_PAYMENT_VOID', 'UNAUTHORIZED_SPECIAL_TICKET_VOID', 'SHIFT_OVERLAP',
    'SPECIAL_TICKET_USED_AFTER_VOID', 'SPECIAL_TICKET_OVERUSED',
    'UNAUTHORIZED_SHIFT_CLOSE',
    -- P17
    'UNAUTHORIZED_CASH_WITHDRAWAL', 'UNAUTHORIZED_CASH_EXPENSE'));

-- Primer problema de forma de una operación v2, como nota '<campo>_invalido', o null si está bien.
-- Solo mira el payload y el sobre; las reglas que dependen de la base van en ingest_one.
-- Reglas de rango iguales a las del teléfono (ShiftCalculator, PaymentVoidRules,
-- SpecialTicketTerms, SpecialTicketRules, Validity).
create or replace function app.payload_v2_error(p_type text, p_op jsonb, p jsonb) returns text
    language plpgsql immutable set search_path = '' as $$
declare
    c_max constant bigint := 999999999999999;
    v_entity text := lower(p_op ->> 'entityUuid');
    v_mode text;
    v_value bigint;
    v_diff bigint;
begin
    case p_type
    when 'PAYMENT_VOIDED' then
        if p_op ->> 'entityType' is distinct from 'PAYMENT' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'paymentUuid') or lower(p ->> 'paymentUuid') is distinct from v_entity then
            return 'paymentUuid_invalido'; end if;
        if not app.j_uuid(p, 'stayUuid') then return 'stayUuid_invalido'; end if;
        if not app.j_between(p, 'amountClp', 1, c_max) then return 'amountClp_invalido'; end if;
        if not app.j_millis(p, 'voidedAt') then return 'voidedAt_invalido'; end if;
        if not app.j_text(p, 'reason', 5, 500) then return 'reason_invalido'; end if;

    when 'SHIFT_OPENED' then
        if p_op ->> 'entityType' is distinct from 'SHIFT' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'shiftUuid') or lower(p ->> 'shiftUuid') is distinct from v_entity then
            return 'shiftUuid_invalido'; end if;
        if not app.j_millis(p, 'openedAt') then return 'openedAt_invalido'; end if;
        if not app.j_between(p, 'openingFloatClp', 0, c_max) then return 'openingFloatClp_invalido'; end if;

    when 'SHIFT_CLOSED' then
        if p_op ->> 'entityType' is distinct from 'SHIFT' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'shiftUuid') or lower(p ->> 'shiftUuid') is distinct from v_entity then
            return 'shiftUuid_invalido'; end if;
        if not app.j_millis(p, 'closedAt') then return 'closedAt_invalido'; end if;
        if app.j_bigint(p, 'expectedCashClp') is null then return 'expectedCashClp_invalido'; end if;
        if not app.j_between(p, 'declaredCashClp', 0, c_max) then return 'declaredCashClp_invalido'; end if;
        -- diferencia = contado − esperado (ShiftCalculator.difference).
        v_diff := app.j_bigint(p, 'differenceClp');
        if v_diff is null
           or v_diff <> app.j_bigint(p, 'declaredCashClp') - app.j_bigint(p, 'expectedCashClp') then
            return 'differenceClp_invalido'; end if;
        -- Como ShiftCalculator.closeError: con diferencia de caja, la nota es obligatoria.
        if not (app.j_null(p, 'note') or app.j_text(p, 'note', 0, 500))
           or (v_diff <> 0 and not app.j_text(p, 'note', 1, 500)) then
            return 'note_invalido'; end if;

    when 'CASH_MOVEMENT_REGISTERED' then
        if p_op ->> 'entityType' is distinct from 'CASH_MOVEMENT' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'movementUuid') or lower(p ->> 'movementUuid') is distinct from v_entity then
            return 'movementUuid_invalido'; end if;
        if not app.j_uuid(p, 'shiftUuid') then return 'shiftUuid_invalido'; end if;
        if jsonb_typeof(p -> 'type') is distinct from 'string'
           or p ->> 'type' not in ('DEPOSIT', 'WITHDRAWAL', 'ADJUSTMENT', 'EXPENSE') then return 'type_invalido'; end if; -- P17: EXPENSE
        -- Nunca 0; solo un ajuste puede ser negativo (ShiftCalculator.movementError).
        v_value := app.j_bigint(p, 'amountClp');
        if v_value is null or v_value = 0 or (p ->> 'type' <> 'ADJUSTMENT' and v_value < 0) then
            return 'amountClp_invalido'; end if;
        if not app.j_text(p, 'reason', 1, 500) then return 'reason_invalido'; end if;
        if not app.j_millis(p, 'at') then return 'at_invalido'; end if;

    when 'SPECIAL_TICKET_ISSUED' then
        if p_op ->> 'entityType' is distinct from 'SPECIAL_TICKET' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'issueUuid') or lower(p ->> 'issueUuid') is distinct from v_entity then
            return 'issueUuid_invalido'; end if;
        if jsonb_typeof(p -> 'code') is distinct from 'string' or (p ->> 'code') !~ '^[A-HJ-NP-Z2-9]{8}$' then
            return 'code_invalido'; end if;
        if not app.j_text(p, 'name', 1, 80) then return 'name_invalido'; end if;
        v_mode := case when jsonb_typeof(p -> 'mode') = 'string' then p ->> 'mode' end;
        if v_mode is null or v_mode not in ('FLAT_PRICE', 'FREE', 'PERCENT_DISCOUNT') then return 'mode_invalido'; end if;
        v_value := app.j_bigint(p, 'value');
        if v_value is null
           or (v_mode = 'FLAT_PRICE' and v_value < 0)
           or (v_mode = 'FREE' and v_value <> 0)
           or (v_mode = 'PERCENT_DISCOUNT' and v_value not between 1 and 10000) then
            return 'value_invalido'; end if;
        if not (app.j_null(p, 'maxDurationMinutes')
                or (v_mode <> 'PERCENT_DISCOUNT' and app.j_between(p, 'maxDurationMinutes', 1, 2147483647))) then
            return 'maxDurationMinutes_invalido'; end if;
        if not (app.j_null(p, 'maxUses') or app.j_between(p, 'maxUses', 1, 2147483647)) then
            return 'maxUses_invalido'; end if;
        if not app.j_millis(p, 'validFrom') then return 'validFrom_invalido'; end if;
        if not (app.j_null(p, 'validTo') or app.j_between(p, 'validTo', app.j_bigint(p, 'validFrom'), c_max)) then
            return 'validTo_invalido'; end if;
        if not app.j_millis(p, 'issuedAt') then return 'issuedAt_invalido'; end if;

    when 'SPECIAL_TICKET_VOIDED' then
        if p_op ->> 'entityType' is distinct from 'SPECIAL_TICKET' then return 'entityType_invalido'; end if;
        if not app.j_uuid(p, 'issueUuid') or lower(p ->> 'issueUuid') is distinct from v_entity then
            return 'issueUuid_invalido'; end if;
        if not app.j_millis(p, 'voidedAt') then return 'voidedAt_invalido'; end if;
        if not app.j_text(p, 'reason', 5, 500) then return 'reason_invalido'; end if;

    else
        return null;
    end case;
    return null;
end $$;
revoke all on function app.payload_v2_error(text, jsonb, jsonb) from public;

-- ───────────────────────── 2. Ingesta ─────────────────────────

create or replace function app.ingest_one_v2(p_uid uuid, p_device uuid, p_op jsonb) returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_id uuid := (p_op ->> 'operationId')::uuid;
    v_type text := p_op ->> 'type';
    v_payload jsonb;
    v_hash text;
    v_prev public.operation;
    v_cause public.operation;
    v_actor uuid;
    v_claimed text := nullif(p_op ->> 'actorUserRef', '');
    v_auth text := coalesce(p_op ->> 'authorization', 'NOT_REQUIRED');
    v_stay_id uuid;
    v_stay public.stay;
    v_result text := 'ACCEPTED';
    v_note text;
    v_incident text;
    v_incident_text text;
    v_payment_id uuid;
    v_kind text;
    v_verif text;
    -- v2
    v_is_stay_op boolean;
    v_apply boolean := true;
    v_pay public.payment;
    v_shift public.shift;
    v_ticket public.special_ticket_issue;
    v_shift_id uuid;
    v_ticket_id uuid;
begin
    -- El payload llega como objeto o como el texto JSON guardado en Room.
    v_payload := case jsonb_typeof(p_op -> 'payload')
                     when 'string' then (p_op ->> 'payload')::jsonb
                     else p_op -> 'payload' end;
    if v_payload is null or jsonb_typeof(v_payload) <> 'object' then
        return jsonb_build_object('operationId', v_id, 'status', 'REJECTED', 'note', 'payload_invalido');
    end if;
    v_hash := md5((p_op - 'payload' || jsonb_build_object('payload', v_payload))::text);

    -- 1. Idempotencia: el mismo operationId nunca se aplica dos veces.
    select * into v_prev from public.operation where id = v_id;
    if found then
        if v_prev.payload_hash = v_hash and v_prev.device_id = p_device then
            return jsonb_build_object('operationId', v_id,
                'status', case v_prev.result when 'ACCEPTED' then 'DUPLICATE' else v_prev.result end,
                'note', v_prev.result_note);
        end if;
        return jsonb_build_object('operationId', v_id, 'status', 'REJECTED', 'note', 'operation_id_reutilizado');
    end if;

    -- 2. Autor: solo se acepta el usuario autenticado que envía.
    if v_claimed is null then
        v_actor := null;
    elsif v_claimed = p_uid::text then
        v_actor := p_uid;
    else
        return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'autor_distinto_de_la_sesion');
    end if;

    -- 3. Orden causal: la operación previa debe haber llegado y no estar rechazada.
    if p_op ->> 'causationOperationId' is not null then
        select * into v_cause from public.operation where id = (p_op ->> 'causationOperationId')::uuid;
        if not found then
            return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'falta_operacion_previa');
        end if;
        if v_cause.result = 'REJECTED' then
            v_result := 'REJECTED'; v_note := 'operacion_previa_rechazada';
        end if;
    end if;

    if (p_op ->> 'schemaVersion')::int <> 1 then
        v_result := 'REJECTED'; v_note := 'version_de_esquema_no_soportada';
    end if;

    -- Turnos, caja y tickets especiales no pertenecen a una estancia (no traen stayUuid).
    v_is_stay_op := v_type not in ('SHIFT_OPENED', 'SHIFT_CLOSED', 'CASH_MOVEMENT_REGISTERED',
                                   'SPECIAL_TICKET_ISSUED', 'SPECIAL_TICKET_VOIDED');

    -- Forma del payload de los tipos v2 (antes de convertir nada).
    if v_result = 'ACCEPTED' then
        v_note := app.payload_v2_error(v_type, p_op, v_payload);
        if v_note is not null then
            v_result := 'REJECTED';
        end if;
    end if;

    if v_is_stay_op then
        -- v1 (en PAYMENT_VOIDED un stayUuid mal formado ya quedó REJECTED arriba: no se convierte).
        v_stay_id := case when v_type = 'PAYMENT_VOIDED' and not app.j_uuid(v_payload, 'stayUuid') then null
                          else (v_payload ->> 'stayUuid')::uuid end;
        if v_stay_id is null then
            v_result := 'REJECTED'; v_note := coalesce(v_note, 'falta_stayUuid');
        end if;
        select * into v_stay from public.stay where id = v_stay_id;
    end if;

    -- 4. Decidir el resultado antes de escribir (operation es inmutable).
    if v_result = 'ACCEPTED' then
        case v_type
        -- v1 ───────────────────────────────────────────────
        when 'STAY_ENTRY_REGISTERED' then
            if v_stay.id is not null then
                v_result := 'REJECTED'; v_note := 'estancia_ya_existe';
            elsif exists (select 1 from public.stay s
                          where s.public_code = v_payload ->> 'publicCode' and s.entry_device_id <> p_device) then
                v_result := 'CONFLICT'; v_note := 'codigo_publico_repetido_en_otro_telefono';
                v_incident := 'DUPLICATE_PUBLIC_CODE';
            elsif nullif(v_payload ->> 'duplicateReason', '') is null and exists (
                    select 1 from public.stay s where s.plate = v_payload ->> 'plate' and s.status = 'ACTIVE') then
                v_result := 'CONFLICT'; v_note := 'patente_ya_activa';
                v_incident := 'DUPLICATE_ACTIVE_PLATE';
            end if;

        when 'PAYMENT_REGISTERED' then
            v_payment_id := (v_payload ->> 'paymentUuid')::uuid;
            v_kind := v_payload ->> 'methodKind';
            v_verif := case v_kind when 'CASH' then 'CASH_RECEIVED'
                                   when 'ELECTRONIC' then 'DECLARED_UNVERIFIED'
                                   else 'UNCLASSIFIED' end;
            if v_stay.id is null then
                return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'estancia_aun_no_recibida');
            elsif v_payment_id is null or v_payment_id <> (p_op ->> 'entityUuid')::uuid then
                v_result := 'REJECTED'; v_note := 'paymentUuid_invalido';
            elsif exists (select 1 from public.payment where id = v_payment_id) then
                v_result := 'REJECTED'; v_note := 'cobro_ya_existe';
            elsif v_payload ->> 'verification' is distinct from v_verif then
                v_result := 'REJECTED'; v_note := 'verificacion_no_permitida';
            elsif v_stay.status = 'VOIDED' then
                v_result := 'CONFLICT'; v_note := 'cobro_de_estancia_anulada';
                v_incident := 'PAYMENT_ON_VOIDED_STAY';
            elsif exists (select 1 from public.payment p
                          where p.stay_id = v_stay.id and p.status = 'CONFIRMED' and p.device_id <> p_device) then
                v_result := 'CONFLICT'; v_note := 'posible_cobro_doble';
                v_incident := 'POSSIBLE_DOUBLE_CHARGE';
            end if;

        when 'STAY_CLOSED' then
            if v_stay.id is null then
                return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'estancia_aun_no_recibida');
            elsif v_stay.status = 'CLOSED' then
                v_result := 'CONFLICT'; v_note := 'estancia_ya_cerrada'; v_incident := 'DOUBLE_CLOSE';
            elsif v_stay.status = 'VOIDED' then
                v_result := 'CONFLICT'; v_note := 'cierre_de_estancia_anulada'; v_incident := 'CLOSE_AFTER_VOID';
            end if;

        when 'STAY_VOIDED', 'STAY_PLATE_CORRECTED' then
            if v_stay.id is null then
                return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'estancia_aun_no_recibida');
            elsif v_stay.status = 'VOIDED' then
                v_result := 'CONFLICT'; v_note := 'estancia_ya_anulada';
            elsif v_type = 'STAY_PLATE_CORRECTED' and v_stay.plate <> v_payload ->> 'plateBefore' then
                v_result := 'CONFLICT'; v_note := 'patente_anterior_no_coincide';
                v_incident := 'PLATE_CORRECTION_MISMATCH';
            elsif v_auth = 'AUTHORIZED' then
                if not exists (select 1 from public.authorization_request r
                               where r.stay_id = v_stay.id and r.status = 'AUTHORIZED'
                                 and r.request_type = case v_type when 'STAY_VOIDED' then 'STAY_VOID'
                                                                  else 'STAY_PLATE_CORRECTION' end) then
                    v_result := 'REJECTED'; v_note := 'autorizacion_inexistente';
                end if;
            elsif v_auth = 'REQUIRED_NOT_REQUESTED' then
                v_result := 'CONFLICT'; v_note := 'accion_sensible_sin_autorizacion';
                v_incident := case v_type when 'STAY_VOIDED' then 'UNAUTHORIZED_VOID'
                                          else 'UNAUTHORIZED_PLATE_CORRECTION' end;
            else
                v_result := 'REJECTED'; v_note := 'accion_sensible_no_autorizada';
            end if;

        -- v2 ───────────────────────────────────────────────
        when 'PAYMENT_VOIDED' then
            -- Acción sensible: mismas reglas de autorización que STAY_VOIDED.
            v_payment_id := (v_payload ->> 'paymentUuid')::uuid;
            select * into v_pay from public.payment where id = v_payment_id;
            if v_pay.id is null then
                if exists (select 1 from public.operation o
                           where o.entity_id = v_payment_id and o.type = 'PAYMENT_REGISTERED' and o.result = 'REJECTED') then
                    v_result := 'REJECTED'; v_note := 'cobro_rechazado';
                else
                    -- El cobro llegará después (p. ej. quedó diferido): reintentar.
                    return jsonb_build_object('operationId', v_id, 'status', 'DEFERRED', 'note', 'cobro_aun_no_recibido');
                end if;
            elsif v_pay.stay_id <> v_stay_id then
                v_result := 'REJECTED'; v_note := 'stayUuid_invalido';
            elsif v_pay.amount_clp <> (v_payload ->> 'amountClp')::bigint then
                v_result := 'REJECTED'; v_note := 'amountClp_invalido';
            elsif v_pay.status = 'VOIDED' or exists (select 1 from public.payment_void w where w.payment_id = v_pay.id) then
                v_result := 'CONFLICT'; v_note := 'cobro_ya_anulado'; v_apply := false;
            elsif v_auth = 'AUTHORIZED' then
                if not exists (select 1 from public.authorization_request r
                               where r.payment_id = v_pay.id and r.status = 'AUTHORIZED'
                                 and r.request_type = 'PAYMENT_VOID') then
                    v_result := 'REJECTED'; v_note := 'autorizacion_inexistente';
                end if;
            elsif v_auth = 'REQUIRED_NOT_REQUESTED' then
                -- Ya ocurrió en el teléfono: se refleja, en conflicto y con incidencia.
                v_result := 'CONFLICT'; v_note := 'accion_sensible_sin_autorizacion';
                v_incident := 'UNAUTHORIZED_PAYMENT_VOID';
            else
                v_result := 'REJECTED'; v_note := 'accion_sensible_no_autorizada';
            end if;

        when 'SHIFT_OPENED' then
            v_shift_id := (v_payload ->> 'shiftUuid')::uuid;
            if exists (select 1 from public.shift s where s.id = v_shift_id) then
                v_result := 'REJECTED'; v_note := 'turno_ya_existe';
            elsif exists (select 1 from public.shift s where s.device_id = p_device and s.status = 'OPEN') then
                -- El teléfono no abre dos turnos; si pasa, se guarda (ya ocurrió) y se revisa.
                v_result := 'CONFLICT'; v_note := 'turno_anterior_abierto'; v_incident := 'SHIFT_OVERLAP';
            end if;

        when 'SHIFT_CLOSED' then
            v_shift_id := (v_payload ->> 'shiftUuid')::uuid;
            select * into v_shift from public.shift where id = v_shift_id;
            if v_shift.id is null then
                v_result := 'REJECTED'; v_note := 'turno_desconocido';
            elsif v_shift.device_id <> p_device then
                v_result := 'REJECTED'; v_note := 'turno_de_otro_telefono';
            elsif v_shift.status = 'CLOSED' then
                v_result := 'CONFLICT'; v_note := 'turno_ya_cerrado'; v_apply := false;
            elsif to_timestamp((v_payload ->> 'closedAt')::bigint / 1000.0) < v_shift.opened_at then
                v_result := 'REJECTED'; v_note := 'closedAt_invalido';
            -- P15: solo supervisora o dueño cierran caja. Ya ocurrió en el teléfono: se guarda y se revisa.
            elsif not exists (select 1 from public.profile pr
                              where pr.id = p_uid and pr.active and pr.role in ('SUPERVISOR', 'OWNER')) then
                v_result := 'CONFLICT'; v_note := 'cierre_de_caja_sin_permiso';
                v_incident := 'UNAUTHORIZED_SHIFT_CLOSE';
            end if;

        when 'CASH_MOVEMENT_REGISTERED' then
            v_shift_id := (v_payload ->> 'shiftUuid')::uuid;
            select * into v_shift from public.shift where id = v_shift_id;
            if exists (select 1 from public.cash_movement m where m.id = (v_payload ->> 'movementUuid')::uuid) then
                v_result := 'REJECTED'; v_note := 'movimiento_ya_existe';
            elsif v_shift.id is null then
                v_result := 'REJECTED'; v_note := 'turno_desconocido';
            elsif v_shift.device_id <> p_device then
                v_result := 'REJECTED'; v_note := 'turno_de_otro_telefono';
            elsif v_shift.status <> 'OPEN' then
                v_result := 'REJECTED'; v_note := 'turno_cerrado';
            -- P17: retiros y gastos solo de supervisora o dueño. Ya ocurrió en el teléfono:
            -- el movimiento se guarda, queda en CONFLICT con incidencia y alguien lo revisa.
            elsif v_payload ->> 'type' in ('WITHDRAWAL', 'EXPENSE')
                  and not exists (select 1 from public.profile pr
                                  where pr.id = p_uid and pr.active and pr.role in ('SUPERVISOR', 'OWNER')) then
                v_result := 'CONFLICT';
                if v_payload ->> 'type' = 'WITHDRAWAL' then
                    v_note := 'retiro_sin_permiso'; v_incident := 'UNAUTHORIZED_CASH_WITHDRAWAL';
                else
                    v_note := 'gasto_sin_permiso'; v_incident := 'UNAUTHORIZED_CASH_EXPENSE';
                end if;
            end if;

        when 'SPECIAL_TICKET_ISSUED' then
            v_ticket_id := (v_payload ->> 'issueUuid')::uuid;
            if exists (select 1 from public.special_ticket_issue t where t.id = v_ticket_id) then
                v_result := 'REJECTED'; v_note := 'ticket_ya_existe';
            elsif exists (select 1 from public.special_ticket_issue t
                          where t.code = v_payload ->> 'code' and t.issue_device_id = p_device) then
                v_result := 'REJECTED'; v_note := 'codigo_de_ticket_repetido';
            elsif exists (select 1 from public.special_ticket_issue t
                          where t.code = v_payload ->> 'code' and t.issue_device_id <> p_device)
               or exists (select 1 from public.stay s where s.public_code = v_payload ->> 'code') then
                -- Un código no puede significar dos cosas: se guarda y se revisa.
                v_result := 'CONFLICT'; v_note := 'codigo_de_ticket_repetido_en_otro_registro';
                v_incident := 'DUPLICATE_PUBLIC_CODE';
            end if;

        when 'SPECIAL_TICKET_VOIDED' then
            v_ticket_id := (v_payload ->> 'issueUuid')::uuid;
            select * into v_ticket from public.special_ticket_issue where id = v_ticket_id;
            if v_ticket.id is null then
                v_result := 'REJECTED'; v_note := 'ticket_desconocido';
            elsif v_ticket.issue_device_id <> p_device then
                v_result := 'REJECTED'; v_note := 'ticket_de_otro_telefono';
            elsif v_ticket.status = 'VOIDED' then
                v_result := 'CONFLICT'; v_note := 'ticket_ya_anulado'; v_apply := false;
            elsif v_auth = 'REQUIRED_NOT_REQUESTED' then
                v_result := 'CONFLICT'; v_note := 'accion_sensible_sin_autorizacion';
                v_incident := 'UNAUTHORIZED_SPECIAL_TICKET_VOID';
            elsif v_auth = 'AUTHORIZED' then
                -- Aún no hay solicitudes de autorización para tickets en el servidor.
                v_result := 'REJECTED'; v_note := 'autorizacion_inexistente';
            else
                v_result := 'REJECTED'; v_note := 'accion_sensible_no_autorizada';
            end if;

        else
            v_result := 'REJECTED'; v_note := 'tipo_desconocido';
        end case;
    end if;

    -- 5. Registrar la operación con su resultado y aplicar el efecto, todo o nada.
    begin
        insert into public.operation (
            id, device_id, client_seq, type, entity_type, entity_id, stay_id, causation_operation_id,
            submitted_by, actor_user_id, client_actor_ref, client_shift_ref, authorization_status,
            schema_version, payload, payload_hash, occurred_at, result, result_note)
        values (
            v_id, p_device, (p_op ->> 'seq')::bigint, v_type, p_op ->> 'entityType', (p_op ->> 'entityUuid')::uuid,
            coalesce(v_stay.id, case when v_type = 'STAY_ENTRY_REGISTERED' and v_result <> 'REJECTED' then v_stay_id end),
            (p_op ->> 'causationOperationId')::uuid,
            p_uid, v_actor, v_claimed, nullif(p_op ->> 'shiftRef', ''), v_auth,
            (p_op ->> 'schemaVersion')::int, v_payload, v_hash,
            to_timestamp((p_op ->> 'createdAt')::bigint / 1000.0), v_result, v_note);

        if v_result <> 'REJECTED' and v_apply then
            case v_type
            -- v1 ───────────────────────────────────────────────
            when 'STAY_ENTRY_REGISTERED' then
                insert into public.stay (
                    id, public_code, plate, plate_raw, entry_at, tariff_version, tariff_snapshot, duplicate_reason,
                    entry_device_id, entry_user_id, entry_shift_ref, entry_operation_id)
                values (
                    v_stay_id, v_payload ->> 'publicCode', v_payload ->> 'plate', v_payload ->> 'plateRaw',
                    to_timestamp((v_payload ->> 'entryAt')::bigint / 1000.0),
                    (v_payload ->> 'tariffVersion')::int, v_payload ->> 'tariffSnapshot',
                    nullif(v_payload ->> 'duplicateReason', ''),
                    p_device, v_actor, nullif(p_op ->> 'shiftRef', ''), v_id);

            when 'PAYMENT_REGISTERED' then
                insert into public.payment (
                    id, stay_id, amount_clp, method_name, method_kind, verification, reference, paid_at,
                    idempotency_key, device_id, user_id, shift_ref, operation_id)
                values (
                    v_payment_id, v_stay.id, (v_payload ->> 'amountClp')::bigint, v_payload ->> 'methodName',
                    v_kind, v_verif, nullif(v_payload ->> 'reference', ''),
                    to_timestamp((v_payload ->> 'paidAt')::bigint / 1000.0),
                    v_payload ->> 'idempotencyKey', p_device, v_actor, nullif(p_op ->> 'shiftRef', ''), v_id);

            when 'STAY_CLOSED' then
                if v_result = 'ACCEPTED' then
                    update public.stay set
                        status = 'CLOSED',
                        exit_at = to_timestamp((v_payload ->> 'exitAt')::bigint / 1000.0),
                        total_clp = (v_payload ->> 'totalClp')::bigint,
                        paid_clp = (v_payload ->> 'paidClp')::bigint,
                        balance_clp = (v_payload ->> 'balanceClp')::bigint,
                        charge_breakdown = v_payload ->> 'chargeBreakdown',
                        exit_device_id = p_device, exit_user_id = v_actor,
                        exit_shift_ref = nullif(p_op ->> 'shiftRef', ''), close_operation_id = v_id
                    where id = v_stay.id;
                end if;

            when 'STAY_VOIDED' then
                if v_stay.status <> 'VOIDED' then
                    update public.stay set
                        status = 'VOIDED',
                        voided_at = to_timestamp((v_payload ->> 'voidedAt')::bigint / 1000.0),
                        void_reason = v_payload ->> 'reason'
                    where id = v_stay.id;
                end if;

            when 'STAY_PLATE_CORRECTED' then
                if v_incident is distinct from 'PLATE_CORRECTION_MISMATCH' and v_stay.status <> 'VOIDED' then
                    update public.stay set plate = v_payload ->> 'plateAfter', plate_raw = v_payload ->> 'plateAfterRaw'
                    where id = v_stay.id;
                end if;

            -- v2 ───────────────────────────────────────────────
            when 'PAYMENT_VOIDED' then
                insert into public.payment_void (
                    id, payment_id, stay_id, amount_clp, reason, voided_at, authorization_status,
                    device_id, user_id, submitted_by, shift_ref, operation_id)
                values (
                    v_id, v_pay.id, v_pay.stay_id, v_pay.amount_clp, btrim(v_payload ->> 'reason'),
                    to_timestamp((v_payload ->> 'voidedAt')::bigint / 1000.0), v_auth,
                    p_device, v_actor, p_uid, nullif(p_op ->> 'shiftRef', ''), v_id);
                update public.payment set status = 'VOIDED' where id = v_pay.id;

            when 'SHIFT_OPENED' then
                insert into public.shift (
                    id, device_id, opened_at, opening_float_clp, opened_by, open_submitted_by, open_operation_id)
                values (
                    v_shift_id, p_device, to_timestamp((v_payload ->> 'openedAt')::bigint / 1000.0),
                    (v_payload ->> 'openingFloatClp')::bigint, v_actor, p_uid, v_id);

            when 'SHIFT_CLOSED' then
                update public.shift set
                    status = 'CLOSED',
                    closed_at = to_timestamp((v_payload ->> 'closedAt')::bigint / 1000.0),
                    expected_cash_clp = (v_payload ->> 'expectedCashClp')::bigint,
                    declared_cash_clp = (v_payload ->> 'declaredCashClp')::bigint,
                    difference_clp = (v_payload ->> 'differenceClp')::bigint,
                    close_note = nullif(btrim(v_payload ->> 'note'), ''),
                    closed_by = v_actor, close_submitted_by = p_uid, close_operation_id = v_id
                where id = v_shift.id;

            when 'CASH_MOVEMENT_REGISTERED' then
                insert into public.cash_movement (
                    id, shift_id, type, amount_clp, reason, moved_at, device_id, user_id, submitted_by, operation_id)
                values (
                    (v_payload ->> 'movementUuid')::uuid, v_shift.id, v_payload ->> 'type',
                    (v_payload ->> 'amountClp')::bigint, btrim(v_payload ->> 'reason'),
                    to_timestamp((v_payload ->> 'at')::bigint / 1000.0), p_device, v_actor, p_uid, v_id);

            when 'SPECIAL_TICKET_ISSUED' then
                insert into public.special_ticket_issue (
                    id, code, name, mode, value, max_duration_minutes, max_uses, valid_from, valid_to, issued_at,
                    issue_device_id, issued_by, issue_submitted_by, issue_operation_id)
                values (
                    v_ticket_id, v_payload ->> 'code', btrim(v_payload ->> 'name'), v_payload ->> 'mode',
                    (v_payload ->> 'value')::bigint, (v_payload ->> 'maxDurationMinutes')::int,
                    (v_payload ->> 'maxUses')::int,
                    to_timestamp((v_payload ->> 'validFrom')::bigint / 1000.0),
                    to_timestamp((v_payload ->> 'validTo')::bigint / 1000.0),
                    to_timestamp((v_payload ->> 'issuedAt')::bigint / 1000.0),
                    p_device, v_actor, p_uid, v_id);

            when 'SPECIAL_TICKET_VOIDED' then
                update public.special_ticket_issue set
                    status = 'VOIDED',
                    voided_at = to_timestamp((v_payload ->> 'voidedAt')::bigint / 1000.0),
                    void_reason = btrim(v_payload ->> 'reason'),
                    void_device_id = p_device, voided_by = v_actor, void_submitted_by = p_uid, void_operation_id = v_id
                where id = v_ticket.id;
            end case;
        end if;

        if v_incident is not null then
            v_incident_text := format('Operación %s del teléfono %s: %s', v_type, p_device, v_note);
            perform app.incident(v_incident,
                                 case when v_result = 'REJECTED' then null else coalesce(v_stay.id, v_stay_id) end,
                                 case when v_type in ('PAYMENT_REGISTERED', 'PAYMENT_VOIDED') then v_payment_id end,
                                 v_id, v_incident_text);
        end if;
    exception when others then
        -- Algo violó una restricción: no se aplica nada y queda registrada como rechazada.
        v_result := 'REJECTED';
        v_note := left('error_de_validacion: ' || sqlerrm, 300);
        insert into public.operation (
            id, device_id, client_seq, type, entity_type, entity_id, stay_id, causation_operation_id,
            submitted_by, actor_user_id, client_actor_ref, client_shift_ref, authorization_status,
            schema_version, payload, payload_hash, occurred_at, result, result_note)
        values (
            v_id, p_device, null, v_type, p_op ->> 'entityType', (p_op ->> 'entityUuid')::uuid,
            null, (p_op ->> 'causationOperationId')::uuid,
            p_uid, v_actor, v_claimed, nullif(p_op ->> 'shiftRef', ''), v_auth,
            coalesce((p_op ->> 'schemaVersion')::int, 1), v_payload, v_hash,
            to_timestamp((p_op ->> 'createdAt')::bigint / 1000.0), v_result, v_note);
    end;

    return jsonb_build_object('operationId', v_id, 'status', v_result, 'note', v_note);
end $$;

revoke all on function app.ingest_one_v2(uuid, uuid, jsonb) from public;

-- ───────────────────────── 3. Revisión de retiros y gastos ─────────────────────────

-- Un hecho por movimiento revisado; nunca se modifica ni se borra.
create table public.cash_movement_review (
    id           uuid primary key,
    movement_id  uuid not null unique references public.cash_movement (id) on delete restrict,
    decision     text not null check (decision in ('APPROVED', 'REJECTED')),
    note         text not null check (length(btrim(note)) between 3 and 500),
    reviewed_by  uuid not null references public.profile (id),
    reviewed_at  timestamptz not null default now()
);

revoke all on public.cash_movement_review from public, anon, authenticated;
grant select on public.cash_movement_review to authenticated;
alter table public.cash_movement_review enable row level security;
-- Personal: todas; los demás, las de los movimientos que ellos enviaron.
create policy cash_movement_review_select on public.cash_movement_review for select to authenticated
    using (app.is_staff()
           or (app.is_member() and exists (select 1 from public.cash_movement m
                                           where m.id = movement_id and m.submitted_by = auth.uid())));

create trigger cash_movement_review_no_delete before delete on public.cash_movement_review
    for each row execute function app.forbid_delete();
create trigger cash_movement_review_no_truncate before truncate on public.cash_movement_review
    for each statement execute function app.forbid_delete();
create trigger cash_movement_review_immutable before update on public.cash_movement_review
    for each row execute function app.forbid_update();
create trigger cash_movement_review_audit after insert or update on public.cash_movement_review
    for each row execute function app.audit_row();

-- Aprueba (APPROVED) o no (REJECTED) un retiro o gasto que quedó en CONFLICT.
-- Solo supervisora o dueño activos; nadie revisa su propio movimiento.
-- Idempotente por p_id: repetir la misma llamada devuelve lo guardado.
create function public.review_cash_movement(p_id uuid, p_movement_id uuid, p_decision text, p_note text)
    returns jsonb
    language plpgsql security definer set search_path = '' as $$
declare
    v_uid uuid := auth.uid();
    v_prev public.cash_movement_review;
    v_move public.cash_movement;
    v_result text;
begin
    if not app.is_staff() then
        raise exception 'Solo supervisora o dueño revisan retiros y gastos' using errcode = 'insufficient_privilege';
    end if;
    if p_id is null or p_movement_id is null then
        raise exception 'Faltan datos' using errcode = 'invalid_parameter_value';
    end if;
    if p_decision is null or p_decision not in ('APPROVED', 'REJECTED') then
        raise exception 'Decisión inválida' using errcode = 'invalid_parameter_value';
    end if;
    if length(btrim(coalesce(p_note, ''))) < 3 then
        raise exception 'Falta la nota de la revisión' using errcode = 'invalid_parameter_value';
    end if;

    select * into v_prev from public.cash_movement_review where id = p_id;
    if found then
        if v_prev.movement_id = p_movement_id and v_prev.decision = p_decision and v_prev.reviewed_by = v_uid then
            return jsonb_build_object('id', v_prev.id, 'movementId', v_prev.movement_id,
                                      'decision', v_prev.decision, 'duplicate', true);
        end if;
        raise exception 'Identificador de revisión reutilizado' using errcode = 'unique_violation';
    end if;

    select * into v_move from public.cash_movement where id = p_movement_id;
    if not found then
        raise exception 'Movimiento inexistente' using errcode = 'no_data_found';
    end if;
    select o.result into v_result from public.operation o where o.id = v_move.operation_id;
    if v_result is distinct from 'CONFLICT' then
        raise exception 'Este movimiento no está en revisión' using errcode = 'check_violation';
    end if;
    if v_move.submitted_by = v_uid or v_move.user_id = v_uid then
        raise exception 'Nadie revisa su propio movimiento' using errcode = 'insufficient_privilege';
    end if;
    if exists (select 1 from public.cash_movement_review r where r.movement_id = p_movement_id) then
        raise exception 'El movimiento ya fue revisado' using errcode = 'check_violation';
    end if;

    insert into public.cash_movement_review (id, movement_id, decision, note, reviewed_by)
    values (p_id, p_movement_id, p_decision, btrim(p_note), v_uid);
    return jsonb_build_object('id', p_id, 'movementId', p_movement_id, 'decision', p_decision, 'duplicate', false);
end $$;

-- ───────────────────────── 4. Estado de revisión para el teléfono ─────────────────────────

-- Para las operaciones que la misma cuenta envió (como mucho 200 por llamada):
-- resultado y nota del servidor, la primera incidencia que generó y, si es un
-- movimiento de caja, su revisión. Las demás operaciones no aparecen.
create function public.my_operation_reviews(p_operation_ids uuid[])
    returns table (operation_id uuid, result text, note text, incident_type text, incident_status text,
                   incident_resolved_at timestamptz, review_decision text, reviewed_at timestamptz)
    language sql stable security definer set search_path = '' as $$
    select o.id, o.result, o.result_note, i.type, i.status, i.resolved_at, r.decision, r.reviewed_at
    from public.operation o
    left join lateral (select x.type, x.status, x.resolved_at from public.incident x
                       where x.operation_id = o.id order by x.created_at limit 1) i on true
    left join public.cash_movement m on m.operation_id = o.id
    left join public.cash_movement_review r on r.movement_id = m.id
    where app.is_member()
      and o.submitted_by = auth.uid()
      and o.id = any ((coalesce(p_operation_ids, '{}'::uuid[]))[1:200])
$$;

revoke all on function public.review_cash_movement(uuid, uuid, text, text) from public, anon;
revoke all on function public.my_operation_reviews(uuid[]) from public, anon;
grant execute on function public.review_cash_movement(uuid, uuid, text, text) to authenticated;
grant execute on function public.my_operation_reviews(uuid[]) to authenticated;
