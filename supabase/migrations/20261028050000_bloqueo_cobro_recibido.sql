-- P20 (migración 20261028050000, aplicada en DEV el 28-10-2026; antes propuestas/20261028000700).
-- Va después de P19. Reversión: propuestas/revertir_p20.sql.
--
-- Problema (defecto de P19 encontrado en la validación del 28-10-2026):
--   La regla aprobada dice que un pago conciliado como RECIBIDO nunca permite otro cobro de
--   la estadía. app.charge_block de P19 solo miraba los pagos que tienen una conciliación
--   NOT_RECEIVED: un débito conciliado directamente como RECEIVED (sin pasar antes por «no
--   recibido») no bloqueaba nada.
--     - Un nuevo cobro desde el MISMO teléfono se aceptaba y la estadía quedaba con 2 cobros.
--     - Desde OTRO teléfono quedaba en CONFLICT 'posible_cobro_doble', pero el cobro SÍ se
--       creaba.
--   El caso «no recibido» y después «recibido» ya quedaba bloqueado.
--
--   Además, el nuevo intento habilitado tras un pago no recibido se controlaba sin bloqueo:
--   dos cobros simultáneos de esa estadía (dos teléfonos, o dos envíos a la vez) leían ambos
--   «intento sin usar» y se aceptaban los dos.
--
-- Qué cambia (solo reemplaza app.charge_block; no toca datos, tablas, permisos ni
-- app.ingest_one_v2, que la sigue llamando igual):
--   1. Bloquea si la estadía tiene un pago CONFIRMED con alguna conciliación RECEIVED, haya o
--      no una NOT_RECEIVED antes: nota 'cobro_con_pago_recibido', desde cualquier teléfono y
--      con cualquier rol. El cobro NO se crea (CONFLICT, incidencia POSSIBLE_DOUBLE_CHARGE
--      ligada al pago recibido), como ya hacía P19 con los otros bloqueos.
--   2. Mantiene igual las reglas de P19 para NOT_RECEIVED y las mismas notas:
--      'cobro_con_pago_en_investigacion' sin nuevo intento habilitado; 'reintento_ya_usado'
--      si el intento habilitado ya se registró. Resolver la incidencia sigue sin desbloquear
--      (se basa en las conciliaciones y habilitaciones, no en la incidencia).
--   3. Antes de decidir, bloquea la fila de la estadía (FOR NO KEY UPDATE) hasta el fin de la
--      transacción. Así las decisiones de cobro de una misma estadía van de a una: el segundo
--      cobro simultáneo espera al primero y, al seguir, ya ve su cobro (en READ COMMITTED cada
--      sentencia toma una foto nueva). Por eso la función pasa de SQL STABLE a plpgsql
--      VOLATILE: una función STABLE no puede bloquear filas.
--        - FOR NO KEY UPDATE y no FOR UPDATE: choca consigo mismo y con los UPDATE de la
--          estadía, pero no con las inserciones que solo la referencian por clave foránea
--          (operaciones, incidencias, cobros de otras transacciones), que siguen sin esperar.
--        - Estadías distintas no se bloquean entre sí.
--        - Un lote que cobra varias estadías en orden distinto que otro lote simultáneo puede
--          terminar en deadlock: Postgres aborta uno de los dos lotes completo, sin escribir
--          nada, y el teléfono lo reenvía (los ids de operación lo hacen idempotente). Ya
--          pasaba con los UPDATE de estadías (cierre, anulación) antes de P20.
--   No hace falta una restricción nueva: la regla depende de conciliaciones y habilitaciones
--   que llegan después del cobro, y el bloqueo por estadía basta para serializarla.
--
-- Qué NO cambia: códigos de error y notas; contratos de ingest_operations; reintentos
-- idempotentes (mismo id de operación devuelve DUPLICATE); el cobro duplicado por id
-- ('cobro_ya_existe'); 'posible_cobro_doble' entre teléfonos; los permisos (la función sigue
-- sin EXECUTE para public, anon y authenticated: solo la usa la ingesta, SECURITY DEFINER).
-- Un pago recibido que después se anula (con su autorización) deja de bloquear, como en P19.
--
-- Se puede correr una sola vez sobre una base con P14–P19 (CREATE OR REPLACE con la misma
-- firma y el mismo tipo de retorno). Reversión: supabase/propuestas/revertir_p20.sql.
-- Pruebas: supabase/propuestas/pruebas/p20_bloqueo_cobro_recibido.sql (con rollback) y
-- supabase/propuestas/pruebas/p20_concurrencia.sh, con supabase/local/validar_propuesta_p20.sh.

-- ¿Se puede cobrar de nuevo esta estadía? Devuelve el pago que lo impide y el motivo, o nada.
--   cobro_con_pago_recibido          un pago se confirmó recibido (directo o tarde): no se
--                                    cobra de nuevo nunca.
--   cobro_con_pago_en_investigacion  no recibido y sin nuevo intento habilitado.
--   reintento_ya_usado               el nuevo intento habilitado ya se registró.
-- Efecto lateral: deja bloqueada la fila de la estadía hasta el fin de la transacción.
create or replace function app.charge_block(p_stay uuid)
    returns table (payment_id uuid, note text)
    language plpgsql volatile security definer set search_path = '' as $$
begin
    -- P20: serializa las decisiones de cobro de esta estadía (ver cabecera).
    perform 1 from public.stay s where s.id = p_stay for no key update;

    return query
    select p.id,
           case when exists (select 1 from public.payment_reconciliation r
                             where r.payment_id = p.id and r.result = 'RECEIVED') then 'cobro_con_pago_recibido'
                when a.id is null then 'cobro_con_pago_en_investigacion'
                else 'reintento_ya_usado'
           end
    from public.payment p
    left join public.payment_retry_authorization a on a.payment_id = p.id
    where p.stay_id = p_stay and p.status = 'CONFIRMED'
      and (
          -- P20: recibido, aunque nunca haya estado «no recibido».
          exists (select 1 from public.payment_reconciliation r
                  where r.payment_id = p.id and r.result = 'RECEIVED')
          -- P19, igual: no recibido sin nuevo intento, o con el intento ya usado.
          or (exists (select 1 from public.payment_reconciliation r
                      where r.payment_id = p.id and r.result = 'NOT_RECEIVED')
              and (a.id is null
                   or exists (select 1 from public.payment q
                              where q.stay_id = p_stay and q.id <> p.id and q.created_at >= a.authorized_at))))
    -- Si hay varios, el recibido manda (es el bloqueo definitivo); luego el más antiguo.
    order by (exists (select 1 from public.payment_reconciliation r
                      where r.payment_id = p.id and r.result = 'RECEIVED')) desc,
             p.created_at, p.id
    limit 1;
end $$;
revoke all on function app.charge_block(uuid) from public, anon, authenticated;
