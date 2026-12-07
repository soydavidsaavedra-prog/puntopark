#!/usr/bin/env bash
# Prueba de concurrencia de la propuesta P20 (caso 8): cobros simultáneos de una misma
# estadía desde dos sesiones. Necesita datos CONFIRMADOS (dos sesiones no ven lo que la otra
# no confirmó), así que solo se corre en una base desechable con P19 y P20 aplicadas:
#   - local: supabase/local/validar_propuesta_p20.sh (crea una base temporal y la borra);
#   - CI: el último paso de «Supabase base de datos» (el Supabase local del runner).
# Nunca en dev ni producción. Escribe datos sintéticos PRUEBA con ids fijos.
#
#   DB_URL=postgresql://... supabase/pruebas-extra/p20_concurrencia.sh
#   (sin DB_URL usa las variables PG* de siempre)
#
# Cada envío corre en su propia sesión: begin; ingest_operations; pg_sleep; commit. La
# segunda sesión arranca mientras la primera sigue abierta, así que sin el bloqueo de P20
# las dos deciden sin ver el cobro de la otra.
set -euo pipefail

db=("${DB_URL:-}")
[ -z "${DB_URL:-}" ] && db=()
q() { psql "${db[@]}" -X -q -v ON_ERROR_STOP=1 "$@"; }

owner=b2100000-0000-4000-8000-000000000001
super=b2100000-0000-4000-8000-000000000002
emp=b2100000-0000-4000-8000-000000000003
emp2=b2100000-0000-4000-8000-000000000004
devE=d2100000-0000-4000-8000-00000000000e
devF=d2100000-0000-4000-8000-00000000000f
stR=52100000-0000-4000-8000-000000000001   # débito conciliado directo como recibido
stN=52100000-0000-4000-8000-000000000002   # no recibido, con un nuevo intento habilitado
stI=52100000-0000-4000-8000-000000000003   # independiente
stJ=52100000-0000-4000-8000-000000000004   # independiente
stK=52100000-0000-4000-8000-000000000005   # independiente, para el mismo envío repetido
payR=72100000-0000-4000-8000-000000000001
payN=72100000-0000-4000-8000-000000000002

if q -tA -c "select to_regclass('public.payment_retry_authorization') is null" | grep -q t; then
    echo "Falta P19 en esta base" >&2; exit 2
fi
if q -tA -c "select exists (select 1 from public.stay where id = '$stR')" | grep -q t; then
    echo "La base ya tiene los datos de esta prueba: córrela en una base nueva" >&2; exit 2
fi
echo "app.charge_block: $(q -tA -c "select case provolatile when 'v' then 'con P20 (bloquea la estadía)' else 'SIN P20' end
                                    from pg_proc where proname = 'charge_block'")"

op() { # dev seq opid typ enttype ent stay actor payload
    printf '{"operationId":"%s","seq":%s,"type":"%s","entityType":"%s","entityUuid":"%s","stayUuid":%s,"causationOperationId":null,"deviceId":"%s","actorUserRef":"%s","shiftRef":null,"authorization":"NOT_REQUIRED","schemaVersion":1,"payload":%s,"createdAt":1792700000000}' \
        "$3" "$2" "$4" "$5" "$6" "$7" "$1" "$8" "$9"
}
entry_op() { # dev seq opid stay actor n
    op "$1" "$2" "$3" STAY_ENTRY_REGISTERED STAY "$4" "\"$4\"" "$5" \
       "{\"stayUuid\":\"$4\",\"publicCode\":\"PCC$6AXYZ\",\"plate\":\"PCC$6$6\",\"plateRaw\":\"PCC$6$6\",\"entryAt\":1792700000000,\"tariffVersion\":1,\"tariffSnapshot\":\"v=1;name=PRUEBA;mode=PER_BLOCK;price=900;unit=30\",\"duplicateReason\":null}"
}
pay_op() { # dev seq opid stay pay actor kind
    local verif=CASH_RECEIVED name=Efectivo
    [ "$7" = ELECTRONIC ] && verif=DECLARED_UNVERIFIED name=Débito
    op "$1" "$2" "$3" PAYMENT_REGISTERED PAYMENT "$5" "\"$4\"" "$6" \
       "{\"paymentUuid\":\"$5\",\"stayUuid\":\"$4\",\"amountClp\":900,\"methodName\":\"$name\",\"methodKind\":\"$7\",\"verification\":\"$verif\",\"reference\":null,\"paidAt\":1792701000000,\"idempotencyKey\":\"prueba-p20c-$5\"}"
}
# Un envío en su propia sesión; deja la transacción abierta $4 segundos antes de confirmar.
send() { # uid dev opjson hold_seconds
    q -tA -c "begin" \
      -c "select set_config('request.jwt.claims', json_build_object('sub', '$1', 'role', 'authenticated')::text, true)" \
      -c "set local role authenticated" \
      -c "select (public.ingest_operations('$2', jsonb_build_array('$3'::jsonb)) -> 0)::text" \
      -c "select pg_sleep($4)" -c "commit" 2>&1 | grep -v '^$' | grep -v '^[[:space:]]*$' | grep -v '^SET$' | grep -E 'operationId|ERROR' || true
}
as_user() { # uid sql
    q -tA -c "begin" \
      -c "select set_config('request.jwt.claims', json_build_object('sub', '$1', 'role', 'authenticated')::text, true)" \
      -c "set local role authenticated" -c "$2" -c "commit" >/dev/null
}
count() { q -tA -c "select count(*) from public.payment where stay_id = '$1'"; }
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT; cd "$tmp"
fails=0; n=0
check() { # cond msg
    n=$((n + 1))
    if [ "$1" = 1 ]; then echo "ok c$n - $2"; else echo "FALLA c$n - $2"; fails=$((fails + 1)); fi
}

# ── Datos confirmados ──
q -c "insert into auth.users (id, email) values
        ('$owner', 'dueno.p20c@estacionamiento.invalid'), ('$super', 'supervisora.p20c@estacionamiento.invalid'),
        ('$emp', 'empleado.p20c@estacionamiento.invalid'), ('$emp2', 'empleado2.p20c@estacionamiento.invalid');
      insert into public.profile (id, display_name, role, active) values
        ('$owner', 'PRUEBA Dueño P20c', 'OWNER', true), ('$super', 'PRUEBA Supervisora P20c', 'SUPERVISOR', true),
        ('$emp', 'PRUEBA Empleado P20c', 'EMPLOYEE', true), ('$emp2', 'PRUEBA Empleado 2 P20c', 'EMPLOYEE', true);" >/dev/null
as_user "$emp" "select public.register_device('$devE', 'PRUEBA Teléfono P20c')"
as_user "$emp2" "select public.register_device('$devF', 'PRUEBA Otro teléfono P20c')"
seed="[$(entry_op $devE 1 0e210000-0000-4000-8000-000000000001 $stR $emp 2),$(entry_op $devE 2 0e210000-0000-4000-8000-000000000002 $stN $emp 3),$(entry_op $devE 3 0e210000-0000-4000-8000-000000000003 $stI $emp 4),$(entry_op $devE 4 0e210000-0000-4000-8000-000000000004 $stJ $emp 5),$(entry_op $devE 5 0e210000-0000-4000-8000-000000000005 $stK $emp 6),$(pay_op $devE 6 0b210000-0000-4000-8000-000000000001 $stR $payR $emp ELECTRONIC),$(pay_op $devE 7 0b210000-0000-4000-8000-000000000002 $stN $payN $emp ELECTRONIC)]"
as_user "$emp" "do \$\$ begin
    if exists (select 1 from jsonb_array_elements(public.ingest_operations('$devE', '$seed'::jsonb)) x where x ->> 'status' <> 'ACCEPTED') then
        raise exception 'datos de la prueba incompletos';
    end if; end \$\$"
as_user "$owner" "select public.reconcile_payment('4c210000-0000-4000-8000-000000000001', '$payR', 'RECEIVED', 'PRUEBA abono');
                  select public.reconcile_payment('4c210000-0000-4000-8000-000000000002', '$payN', 'NOT_RECEIVED', 'PRUEBA sin abono')"
as_user "$super" "select public.authorize_payment_retry('a2100000-0000-4000-8000-000000000001', '$payN', 'PRUEBA nuevo intento')"

# ── A. Pago recibido: dos cobros simultáneos, uno por teléfono ──
send $emp $devE "$(pay_op $devE 10 0b210000-0000-4000-8000-000000000010 $stR 72100000-0000-4000-8000-000000000010 $emp CASH)" 2 > a1.out &
sleep 0.7
send $emp2 $devF "$(pay_op $devF 10 0b210000-0000-4000-8000-000000000011 $stR 72100000-0000-4000-8000-000000000011 $emp2 CASH)" 0 > a2.out &
wait
echo "   A: $(cat a1.out) | $(cat a2.out)"
check "$([ "$(count $stR)" = 1 ] && grep -q cobro_con_pago_recibido a1.out && grep -q cobro_con_pago_recibido a2.out && echo 1)" \
    "A. dos cobros simultáneos de una estadía con pago recibido: ambos rechazados, la estadía sigue con 1 cobro"

# ── B. Nuevo intento habilitado: dos cobros simultáneos desde dos teléfonos ──
t0=$(date +%s.%N)
send $emp $devE "$(pay_op $devE 11 0b210000-0000-4000-8000-000000000020 $stN 72100000-0000-4000-8000-000000000020 $emp CASH)" 2 > b1.out &
sleep 0.7
( send $emp2 $devF "$(pay_op $devF 11 0b210000-0000-4000-8000-000000000021 $stN 72100000-0000-4000-8000-000000000021 $emp2 CASH)" 0 > b2.out
  awk "BEGIN { printf \"%.1f\", $(date +%s.%N) - $t0 }" > b2.t ) &
wait
echo "   B: $(cat b1.out) | $(cat b2.out) (la segunda terminó a los $(cat b2.t) s)"
check "$([ "$(count $stN)" = 2 ] && [ "$(cat b1.out b2.out | grep -c '"ACCEPTED"')" = 1 ] && grep -q reintento_ya_usado b2.out && echo 1)" \
    "B. dos intentos simultáneos tras la habilitación: se acepta uno solo; el otro, reintento_ya_usado"

# ── C. El mismo envío dos veces a la vez (mismo id de operación y de cobro) ──
c_op="$(pay_op $devE 12 0b210000-0000-4000-8000-000000000030 $stK 72100000-0000-4000-8000-000000000030 $emp CASH)"
send $emp $devE "$c_op" 2 > c1.out &
sleep 0.7
send $emp $devE "$c_op" 0 > c2.out &
wait
send $emp $devE "$c_op" 0 > c3.out
echo "   C: $(cat c1.out) | $(head -c 160 c2.out) | reenvío: $(cat c3.out)"
check "$([ "$(count $stK)" = 1 ] && grep -q '"ACCEPTED"' c1.out && grep -q '"DUPLICATE"' c3.out \
         && [ "$(q -tA -c "select count(*) from public.operation where id = '0b210000-0000-4000-8000-000000000030'")" = 1 ] && echo 1)" \
    "C. el mismo envío simultáneo dos veces: un solo cobro y una sola operación; reenviarlo después da DUPLICATE"

# ── D. Estadías independientes no se esperan entre sí ──
send $emp $devE "$(pay_op $devE 13 0b210000-0000-4000-8000-000000000040 $stI 72100000-0000-4000-8000-000000000040 $emp CASH)" 3 > d1.out &
sleep 0.7
t0=$(date +%s.%N)
send $emp2 $devF "$(pay_op $devF 13 0b210000-0000-4000-8000-000000000041 $stJ 72100000-0000-4000-8000-000000000041 $emp2 CASH)" 0 > d2.out
d2=$(awk "BEGIN { printf \"%.1f\", $(date +%s.%N) - $t0 }")
wait
echo "   D: $(cat d1.out) | $(cat d2.out) (la segunda tardó $d2 s mientras la primera seguía abierta)"
check "$([ "$(count $stI)" = 1 ] && [ "$(count $stJ)" = 1 ] && grep -q '"ACCEPTED"' d1.out && grep -q '"ACCEPTED"' d2.out \
         && awk "BEGIN { exit !($d2 < 1.5) }" && echo 1)" \
    "D. cobros simultáneos de estadías distintas: ambos aceptados y el segundo no espera al primero"

echo "Concurrencia P20: $((n - fails)) de $n ok"
[ "$fails" = 0 ]
