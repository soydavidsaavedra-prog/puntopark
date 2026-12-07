-- DATOS DE PRUEBA para el entorno de desarrollo. Todo lleva el prefijo
-- «PRUEBA» para que nunca se confunda con datos reales. No crea usuarios:
-- las cuentas de prueba se crean a mano en Authentication (ver README).
-- Supabase CLI lo aplica con `supabase db reset` (solo en local).

insert into public.payment_method (name, kind, sort_order) values
    ('PRUEBA Efectivo', 'CASH', 1),
    ('PRUEBA Transferencia', 'ELECTRONIC', 2),
    ('PRUEBA Tarjeta', 'ELECTRONIC', 3)
on conflict (name) do nothing;

insert into public.tariff (id, name) values
    ('7a000000-0000-4000-8000-0000000000a1', 'PRUEBA Por minuto')
on conflict (id) do nothing;
-- La versión de tarifa exige un dueño (created_by): se crea al dar de alta el
-- primer dueño de prueba, con la consulta del paso 5 del README.
