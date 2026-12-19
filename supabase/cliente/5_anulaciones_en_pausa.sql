-- PASO 5 (se pega después de 1a, 1b, 1c, 2, 3 y 4): ANULACIONES EN PAUSA.
--
-- Cuando un teléfono pide anular una estadía, esa estadía queda «en pausa» mientras la
-- solicitud espera decisión o está autorizada sin aplicar: sale de la lista de vehículos
-- dentro y deja de contar tiempo. Si la rechazan o vence, vuelve a la lista.
--
-- Qué cambia:
--   1. public.paused_stay_ids(): ids de las estadías dentro con una anulación en curso y desde
--      cuándo (hora en que se pidió: ahí se congela el tiempo).
--      La usan TODOS los teléfonos (también los trabajadores, que solo ven sus propias
--      solicitudes), para que el otro teléfono también la saque de su lista. Solo devuelve
--      el id y la hora: no muestra el motivo ni quién la pidió.
--
-- No borra ni modifica datos. Se puede pegar de nuevo sin riesgo. Sin este paso la app
-- funciona igual, pero cada teléfono solo pone en pausa las anulaciones que pidió él.

begin;

do $plantilla$
begin
  if to_regprocedure('app.authorization_effective_status(public.authorization_request)') is null then
    raise exception 'Falta el esquema: pegar antes 1a, 1b y 1c.';
  end if;
end $plantilla$;

drop function if exists public.paused_stay_ids();
create function public.paused_stay_ids() returns table (stay_id uuid, requested_at timestamptz)
    language sql stable security definer set search_path = '' as $$
    select r.stay_id, min(r.requested_at)
      from public.authorization_request r
      join public.stay s on s.id = r.stay_id
     where app.is_member()
       and r.request_type = 'STAY_VOID'
       and s.status = 'ACTIVE'
       and app.authorization_effective_status(r) in ('PENDING_AUTHORIZATION', 'AUTHORIZED')
     group by r.stay_id
$$;
revoke all on function public.paused_stay_ids() from public, anon;
grant execute on function public.paused_stay_ids() to authenticated;

commit;
