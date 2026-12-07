# Servidor (Supabase)

| Carpeta | Qué hay |
|---|---|
| `migrations/` | El esquema completo, en orden: tablas, seguridad (RLS), funciones de la app y del panel. Es la fuente de verdad. |
| `cliente/` | Lo mismo en 3 archivos para pegar en el SQL Editor de un proyecto **nuevo** (`1a`, `1b`, `1c`) y el alta del dueño (`2_dueno_y_configuracion.sql`). Lo genera `tools/cliente/aplicar.py`; no editar a mano. |
| `tests/`, `pruebas-extra/` | Pruebas de seguridad, sincronización, dinero y autorizaciones. Corren en el flujo «Supabase base de datos» de GitHub Actions, en un Supabase local que se borra al terminar. |
| `local/` | Validación sin Docker (`validar.sh`, con un PostgreSQL vacío) y las consultas de huella del esquema. |
| `seed.sql` | Datos PRUEBA solo para el Supabase local de las pruebas. Nunca en el proyecto del cliente. |

## Proyecto nuevo de un cliente

Los pasos están en el [LEEME.md](../LEEME.md) de la raíz (sección 2). Resumen:

1. Proyecto nuevo, región São Paulo, registro público desactivado.
2. SQL Editor: pegar `cliente/1a_esquema.sql`, `1b` y `1c`, en ese orden. Cada uno es una
   transacción: si falla, no queda nada a medias. `1a` se niega a correr si la base ya tiene el esquema.
3. Authentication → Users → Add user → Create new user (correo del dueño, Auto Confirm).
4. SQL Editor: pegar `cliente/2_dueno_y_configuracion.sql` (crea el perfil de dueño y los medios de pago).

Al terminar, la huella de funciones (`local/huella_funciones.sql`) es
`71|4d74900e1398985ef3e871b11d62dda7`, la misma del sistema original.

## Cambios al servidor de un cliente ya en uso

- Nunca `supabase db push` ni volver a pegar `1a/1b/1c`: un cambio es un archivo nuevo en
  `migrations/` con fecha mayor, probado antes en el flujo «Supabase base de datos», que se
  pega a mano en el SQL Editor con una guarda al inicio (que falle si la base no está como se espera).
- Las cuentas (correo y contraseña) se crean siempre en Authentication → Users, nunca por SQL.
  Después el dueño las registra en la app (Menú → Equipo) con el código de la cuenta.

## Validar en local (sin Docker)

```sh
PGHOST=... PGUSER=postgres supabase/local/validar.sh
```

Crea una base temporal con una simulación mínima de Supabase, aplica migraciones, semilla
y pruebas, y la borra. Nunca apuntarlo a la base de un cliente.
