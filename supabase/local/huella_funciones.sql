-- Huella de las funciones de app y public (cantidad|md5), sin comentarios ni espacios. Debe
-- coincidir con DEV y producción: 71|4d74900e1398985ef3e871b11d62dda7 tras 20261029000300.
select count(*)::text || '|' || md5(string_agg(p.oid::regprocedure::text || ':' ||
 md5(regexp_replace(regexp_replace(pg_get_functiondef(p.oid), '--[^\n]*', '', 'g'), '\s+', '', 'g')),
 ',' order by p.oid::regprocedure::text collate "C"))
from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname in ('app', 'public') and p.prokind = 'f';
