-- SOLO PARA VALIDACIÓN LOCAL EN UN POSTGRESQL VACÍO. NUNCA aplicar en Supabase.
--
-- Reproduce lo mínimo que Supabase ya trae y de lo que dependen las
-- migraciones: los roles de la API (anon, authenticated, service_role), el
-- esquema auth con auth.users, auth.uid() y auth.jwt(), pgcrypto en el esquema
-- extensions y los privilegios por defecto que Supabase concede en public
-- (que las migraciones deben revocar explícitamente).

-- Los roles son del clúster: se crean solo si no existen.
do $$
begin
    if not exists (select 1 from pg_roles where rolname = 'anon') then
        create role anon nologin noinherit;
    end if;
    if not exists (select 1 from pg_roles where rolname = 'authenticated') then
        create role authenticated nologin noinherit;
    end if;
    if not exists (select 1 from pg_roles where rolname = 'service_role') then
        create role service_role nologin noinherit bypassrls;
    end if;
end $$;
grant anon, authenticated, service_role to postgres;

create schema extensions;
create extension pgcrypto with schema extensions;

create schema auth;
create table auth.users (
    id uuid primary key default gen_random_uuid(),
    email text unique,
    created_at timestamptz not null default now()
);

-- Igual que en Supabase: el usuario sale del JWT que PostgREST deja en request.jwt.claims.
create function auth.jwt() returns jsonb language sql stable as $$
    select coalesce(nullif(current_setting('request.jwt.claims', true), ''), '{}')::jsonb
$$;
create function auth.uid() returns uuid language sql stable as $$
    select nullif(auth.jwt() ->> 'sub', '')::uuid
$$;
create function auth.role() returns text language sql stable as $$
    select auth.jwt() ->> 'role'
$$;
grant usage on schema auth to anon, authenticated, service_role;
grant execute on all functions in schema auth to anon, authenticated, service_role;

-- Privilegios por defecto de Supabase en public: todo para los roles de la API.
grant usage on schema public to anon, authenticated, service_role;
alter default privileges in schema public grant all on tables to anon, authenticated, service_role;
alter default privileges in schema public grant all on sequences to anon, authenticated, service_role;
alter default privileges in schema public grant all on functions to anon, authenticated, service_role;
