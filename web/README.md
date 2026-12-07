# Panel web del estacionamiento

Panel administrativo para el **dueño** y la **supervisora**. Los empleados siguen trabajando en la app Android.

- **Stack:** Next.js 16 (App Router), TypeScript estricto y Tailwind 4.
- **Backend:** el mismo Supabase de la app. No hay backend aparte.
- **Seguridad:**
  - Cada consulta usa la sesión de quien navega, así que **RLS decide qué ve cada rol**.
  - El panel no tiene claves de servicio ni permisos propios.
  - No existe cliente de Supabase en el navegador; todo pasa por el servidor de Next.
- **Acciones:** solo dos, y ambas llaman a funciones del servidor que ya validan rol y reglas:
  - decidir una solicitud: `decide_authorization`;
  - resolver una incidencia: `resolve_incident`.
- **Cobros:** nunca se calculan aquí. Se muestran los montos que guardó la app y la tarifa congelada de cada estadía.

## Requisitos

- Node 20.9 o superior (la CI usa Node 22).

## Configuración

```bash
cp .env.example .env.local
```

Variables de entorno (solo en el servidor, ninguna lleva `NEXT_PUBLIC_`):

| Variable | Valor |
|---|---|
| `SUPABASE_URL` | `https://<ref>.supabase.co`. `http://` solo se admite con 127.0.0.1 o localhost. |
| `SUPABASE_PUBLISHABLE_KEY` | Clave publicable `sb_publishable_...` |

El panel **se niega a arrancar** con una clave `sb_secret_...` o un JWT con rol `service_role` (`lib/env.ts`).

## Comandos

```bash
npm ci              # instalar exactamente lo del package-lock
npm run dev         # desarrollo en http://localhost:3000
npm run lint
npm run typecheck
npm test            # pruebas unitarias y de servidor con mocks (vitest), sin Supabase
npm run build
npm start           # producción, después de build
```

Prueba de punta a punta (navegador real) contra un Supabase **local**. Así la corre la CI en `.github/workflows/web-panel.yml`:

```bash
supabase start                                 # en la raíz del repo, con Docker
# crear dueno/supervisora/empleado.panel@example.com con la API de admin del stack local
psql "$DB_URL" -f web/e2e/seed.sql
npm run build && npm start &
npm install --no-save playwright@1.63.0 && npx playwright install chromium
PANEL_URL=http://127.0.0.1:3000 E2E_PASSWORD=... E2E_SCREENSHOTS=./capturas node e2e/panel.mjs
```

## Seguridad

- **Rutas privadas:**
  - Todas las rutas fuera de `/login`, `/acceso-denegado` y `/auth/salir` exigen sesión (`proxy.ts`).
  - Además, cada página y cada acción vuelve a comprobar en el servidor la sesión, el perfil activo y el alcance del módulo (`lib/auth.ts`).
- **Escritura:** solo existen las dos acciones con confirmación, y las dos pasan por funciones del servidor que validan rol y regla.
  - Las acciones del servidor de Next rechazan peticiones de otro origen.
  - `/auth/salir` también las rechaza, con un 403.
- **Cookies de sesión:** `httpOnly` y `SameSite=Lax`. No hay cliente de Supabase en el navegador y las variables se leen en tiempo de ejecución, así que no quedan en el JavaScript público. Comprobado: compilando con valores de prueba, no aparecen en `.next/static`.
- **Auth caído:** si Supabase Auth no responde, el panel muestra un error de conexión en vez de echar a la persona como si su sesión hubiera vencido.

## Vercel

- `vercel.json` despliega solo la rama `main` (las demás ramas no gastan compilaciones). En Vercel: **Root Directory `web`**, preset Next.js. Pasos completos en el `LEEME.md` de la raíz.
- Variables (Production): `SUPABASE_URL` y `SUPABASE_PUBLISHABLE_KEY` del proyecto del cliente. Opcional: `PANEL_CSP` (`off`, `report-only` o `enforce`).

## Módulos

Cada página indica en su cabecera si funciona por completo («Funcional»), en parte («Parcial») o si está pendiente. También indica si el rol actual la ve limitada. La fuente es `lib/modules.ts`.

| Módulo | Estado | Dueño | Supervisora |
|---|---|---|---|
| Resumen | Funcional | Completo | Vehículos dentro, solicitudes e incidencias; sin cifras de dinero |
| Vehículos y estadías | Funcional | Completo | Vehículos dentro y estadías con solicitud (RLS) |
| Pagos y movimientos | Funcional, solo consulta | Completo | Solo lo que ella envió |
| Turnos y caja | Funcional, solo consulta | Completo | Solo lo que ella envió |
| Tarifas y modalidades | Parcial: consulta | Completo | Completo |
| Solicitudes de autorización | Parcial: la app aún no crea solicitudes | Decide cualquier tipo | Decide solo los tipos habilitados |
| Incidencias | Funcional | Consulta y resuelve | Consulta y resuelve |
| Auditoría | Funcional | Completo | Sin acceso |
| Configuración | Parcial: consulta | Completo | Completo, sin editar |


## Estructura

- `proxy.ts` y `lib/supabase/proxy.ts`: renuevan la sesión y mandan a `/login` a quien no la tiene.
- `lib/auth.ts`: `requireStaff` (sesión y perfil activo de dueño o supervisora) y `requireModule` (alcance por módulo). Ambos se aplican en el servidor en cada página y acción.
- `lib/queries.ts`: todas las consultas, de solo lectura.
- `app/(panel)/*`: las páginas.
- `app/login`, `app/acceso-denegado` y `app/auth/salir`: el acceso.
- `components/`: piezas de interfaz, más el diálogo de confirmación de acciones.
- `tests/`: vitest.
- `e2e/`: punta a punta.
- `../supabase/tests/05_panel_web.sql`: fija las reglas de RLS que el panel da por hechas.
