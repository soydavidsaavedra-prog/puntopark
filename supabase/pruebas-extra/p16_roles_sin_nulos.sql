-- Prueba de la propuesta P16 (../20261027000300_roles_sin_nulos.sql).
-- No está en supabase/tests porque la propuesta no es migración: la corre
-- supabase/local/validar_propuesta_p16.sh en un PostgreSQL local vacío.
--
-- Comprueba el antes (una supervisora desactivada resuelve una incidencia) y el
-- después (42501), y que los permisos de todos los demás no cambian: RLS de
-- lectura, escritura de configuración y resolución por supervisora y dueño activos.
-- Datos sintéticos PRUEBA; termina en ROLLBACK.

\set QUIET on
\set ON_ERROR_STOP on
begin;

-- P19 a P22 ya son migraciones (versiones de DEV). Para probar el antes y el después,
-- dentro de esta transacción se revierten las posteriores a lo que prueba este archivo.
\ir ../revertir_p22.sql
\ir ../revertir_p21.sql
\ir ../revertir_p20.sql
\ir ../revertir_p19.sql

-- P15 y P16 ya son migraciones (20261028000100/200, aplicadas en DEV el 27-10).
-- Para seguir probando el antes y el después, dentro de esta transacción se
-- vuelve al estado anterior con la reversión y luego se aplica la propuesta.
\ir ../revertir_p15_p16.sql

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

\set owner  '''b1600000-0000-4000-8000-000000000001'''
\set super  '''b1600000-0000-4000-8000-000000000002'''
\set emp    '''b1600000-0000-4000-8000-000000000003'''
\set superx '''b1600000-0000-4000-8000-000000000004'''
\set ownerx '''b1600000-0000-4000-8000-000000000005'''
\set nadie  '''b1600000-0000-4000-8000-000000000006'''

insert into auth.users (id, email) values
    (:owner, 'dueno.p16@estacionamiento.invalid'),
    (:super, 'supervisora.p16@estacionamiento.invalid'),
    (:emp, 'empleado.p16@estacionamiento.invalid'),
    (:superx, 'supervisora.inactiva.p16@estacionamiento.invalid'),
    (:ownerx, 'dueno.inactivo.p16@estacionamiento.invalid'),
    (:nadie, 'sin.perfil.p16@estacionamiento.invalid');
insert into public.profile (id, display_name, role, active) values
    (:owner, 'PRUEBA Dueño', 'OWNER', true),
    (:super, 'PRUEBA Supervisora', 'SUPERVISOR', true),
    (:emp, 'PRUEBA Empleado', 'EMPLOYEE', true),
    (:superx, 'PRUEBA Supervisora inactiva', 'SUPERVISOR', false),
    (:ownerx, 'PRUEBA Dueño inactivo', 'OWNER', false);

select app.incident('MANUAL', null, null, null, 'PRUEBA ' || n) from generate_series(1, 6) n;
-- Los ids se entregan aparte, como si la persona los hubiera visto antes de que la desactivaran.
create table public.p16_ids as select row_number() over (order by description) n, id from public.incident;
grant select on public.p16_ids to authenticated;

create function pg_temp.resolve(k int, who text) returns jsonb language sql as $$
    select public.resolve_incident((select id from public.p16_ids where n = k), 'PRUEBA ' || who)
$$;
grant execute on function pg_temp.resolve(int, text) to authenticated;

-- ───────────────────────── Antes: lo que hay hoy ─────────────────────────

select pg_temp.ok(app.is_staff() is null and app.is_owner() is null and app.is_member() = false,
    'hoy, sin sesión, is_staff e is_owner dan NULL (is_member da false)');
set role authenticated;
select pg_temp.login(:superx);
select pg_temp.ok(pg_temp.resolve(1, 'inactiva') ->> 'status' = 'RESOLVED',
    'hoy una supervisora desactivada resuelve una incidencia por su id (el hueco que corrige P16)');
reset role;

-- ───────────────────────── Se aplica la propuesta (solo en esta transacción) ─────────────────────────

\ir ../20261027000300_roles_sin_nulos.sql

select pg_temp.ok(not has_function_privilege('anon', f, 'execute') and has_function_privilege('authenticated', f, 'execute'),
    f || ': authenticated sigue pudiendo llamarla y anon no')
  from unnest(array['app.is_staff()', 'app.is_owner()']) f;
select pg_temp.ok(app.is_staff() = false and app.is_owner() = false, 'sin sesión ahora dan false');

-- ───────────────────────── Después ─────────────────────────

set role authenticated;
select pg_temp.login(:superx);
select pg_temp.ok(app.is_staff() = false and app.is_owner() = false and app.is_member() = false,
    'supervisora desactivada: false en las tres');
select pg_temp.throws('select pg_temp.resolve(2, ''inactiva'')', 'la supervisora desactivada ya no resuelve', '42501');
select pg_temp.login(:ownerx);
select pg_temp.throws('select pg_temp.resolve(2, ''dueno inactivo'')', 'un dueño desactivado tampoco', '42501');
select pg_temp.login(:nadie);
select pg_temp.throws('select pg_temp.resolve(2, ''sin perfil'')',
    'una cuenta sin perfil recibe 42501, no un error de clave foránea', '42501');
select pg_temp.login(:emp);
select pg_temp.throws('select pg_temp.resolve(2, ''empleado'')', 'el empleado sigue sin resolver', '42501');
select pg_temp.ok(app.is_member() and not app.is_staff() and not app.is_owner(), 'empleado: miembro, no staff, no dueño');

select pg_temp.login(:super);
select pg_temp.ok(app.is_staff() and not app.is_owner(), 'supervisora activa: staff, no dueño');
select pg_temp.ok(pg_temp.resolve(3, 'supervisora') ->> 'status' = 'RESOLVED', 'la supervisora activa resuelve');
select pg_temp.ok((select count(*) = 6 from public.incident), 'la supervisora activa ve todas las incidencias');
select pg_temp.login(:owner);
select pg_temp.ok(app.is_staff() and app.is_owner(), 'dueño activo: staff y dueño');
select pg_temp.ok(pg_temp.resolve(4, 'dueno') ->> 'status' = 'RESOLVED', 'el dueño activo resuelve');
select pg_temp.ok((select count(*) > 0 from public.audit_log), 'el dueño sigue leyendo la auditoría');
select pg_temp.ok((select count(*) = 1 from public.payment_method where name = 'PRUEBA Efectivo'), 'y los métodos de pago');

-- RLS: quienes no son staff siguen sin ver ni escribir lo de staff.
select pg_temp.login(:superx);
select pg_temp.ok((select count(*) = 0 from public.incident) and (select count(*) = 0 from public.audit_log)
                  and (select count(*) = 1 from public.profile) and (select count(*) = 0 from public.authorization_rule),
    'la supervisora desactivada solo ve su perfil: sin incidencias, auditoría ni reglas');
select pg_temp.throws('insert into public.payment_method (id, name, kind) values (gen_random_uuid(), ''PRUEBA'', ''CASH'')',
    'ni crea métodos de pago', '42501');
select pg_temp.login(:emp);
select pg_temp.ok((select count(*) = 0 from public.incident) and (select count(*) = 0 from public.audit_log)
                  and (select count(*) = 1 from public.profile),
    'el empleado solo ve su perfil, sin incidencias ni auditoría');
update public.profile set role = 'OWNER' where id = auth.uid();
reset role;
select pg_temp.ok((select role = 'EMPLOYEE' from public.profile where id = :emp), 'su rol sigue siendo EMPLOYEE');
select pg_temp.ok((select count(*) = 3 from public.incident where status = 'RESOLVED'),
    'solo quedaron resueltas la del hueco (antes), la de la supervisora y la del dueño');

select format('== %s comprobaciones de la propuesta P16 en verde', current_setting('t.n'));
rollback;
