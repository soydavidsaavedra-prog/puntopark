-- Generado por tools/cliente/aplicar.py desde cliente/cliente.json. No editar a mano.
-- PASO 2: crea el perfil del DUEÑO y los medios de pago iniciales.
--
-- Antes de pegarlo:
--   Supabase → Authentication → Users → Add user → Create new user
--   correo: dueno@ejemplo.cl   contraseña: una fuerte (12+)   marcar «Auto Confirm User».
--
-- Después: pegar este archivo completo en SQL Editor → Run. Debe terminar con una fila
-- «dueño creado». Si sale un error, no se guardó nada: leer el mensaje y corregir.
-- Se puede pegar de nuevo sin riesgo: si el dueño ya existe, no hace nada.

begin;

do $plantilla$
declare
  v_id uuid;
begin
  if to_regclass('public.profile') is null then
    raise exception 'Falta el esquema: pegar antes 1a, 1b y 1c.';
  end if;
  select id into v_id from auth.users
   where lower(email) = 'dueno@ejemplo.cl' and email_confirmed_at is not null;
  if v_id is null then
    raise exception 'No existe el usuario dueno@ejemplo.cl confirmado. Crearlo en Authentication → Users → Add user (marcar Auto Confirm User).';
  end if;
  if exists (select 1 from public.profile where role = 'OWNER') then
    if exists (select 1 from public.profile where id = v_id and role = 'OWNER') then
      raise notice 'El dueño ya existía: no se cambia nada.';
      return;
    end if;
    raise exception 'Ya hay otro dueño en esta base. No se crea un segundo.';
  end if;
  insert into public.profile (id, display_name, role) values (v_id, 'Nombre del dueño', 'OWNER');
end $plantilla$;

insert into public.payment_method (name, kind, sort_order) values
    ('Efectivo', 'CASH', 1),
    ('Tarjeta', 'ELECTRONIC', 2)
on conflict (name) do nothing;

select p.display_name as "dueño creado", u.email as correo, p.role as rol, p.active as activo,
       (select string_agg(name, ', ' order by sort_order) from public.payment_method) as medios_de_pago
  from public.profile p join auth.users u on u.id = p.id
 where p.role = 'OWNER';

commit;
