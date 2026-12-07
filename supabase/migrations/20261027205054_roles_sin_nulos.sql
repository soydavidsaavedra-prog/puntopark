-- PROPUESTA, NO APLICADA. Fuera de supabase/migrations a propósito: ni la CLI ni
-- la CI la ejecutan como migración. Sin begin/commit, como las migraciones. Se
-- convierte en migración copiándola a supabase/migrations con una fecha nueva, solo
-- con autorización expresa del dueño.
--
-- Problema: app.is_staff() y app.is_owner() devuelven NULL (no false) cuando la
-- sesión no tiene un perfil activo: `NULL in (...)` es NULL. En RLS da igual (NULL
-- niega), pero public.resolve_incident() hace `if not app.is_staff() then raise`,
-- y `not NULL` tampoco entra al if. Resultado, comprobado en PostgreSQL local: una
-- supervisora DESACTIVADA que conozca el id de una incidencia la puede marcar como
-- resuelta. Una cuenta sin perfil también pasa esa barrera y solo la detiene la
-- clave foránea de resolved_by.
--
-- Qué cambia: las dos funciones devuelven false en vez de NULL. Misma firma, mismos
-- permisos (create or replace los conserva).
--
-- Qué NO cambia: ninguna política, tabla, dato ni otra función. En RLS, NULL y
-- false significan lo mismo (se niega), así que nadie gana ni pierde acceso; solo se
-- cierra la barrera de resolve_incident. app.is_member() ya devolvía false.
--
-- Pruebas: supabase/propuestas/pruebas/p16_roles_sin_nulos.sql con
-- supabase/local/validar_propuesta_p16.sh.

create or replace function app.is_staff() returns boolean
    language sql stable set search_path = '' as $$
    select coalesce(app.current_member_role() in ('SUPERVISOR', 'OWNER'), false)
$$;
create or replace function app.is_owner() returns boolean
    language sql stable set search_path = '' as $$
    select coalesce(app.current_member_role() = 'OWNER', false)
$$;
