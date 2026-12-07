# Sistema de estacionamiento (plantilla)

App Android para operar un estacionamiento (ingresos, cobros, salidas, caja, tickets
térmicos por Bluetooth, lector de patente) que funciona sin internet y envía todo a un
servidor Supabase cuando hay red, más un panel web (Next.js) para el dueño y la
supervisora.

**Para dar de alta un cliente nuevo, seguir [LEEME.md](LEEME.md).**

## Qué se personaliza por cliente

Todo en la carpeta [`cliente/`](cliente):

| Archivo | Qué es |
|---|---|
| `cliente/cliente.json` | Nombre, nombre corto, applicationId, versión, colores, Supabase (URL y clave publicable), dueño, tarifas iniciales y medios de pago |
| `cliente/logo.png` | Logo completo (pantalla de acceso de la app y del panel, reporte de cierre) |
| `cliente/isologo.png` | Símbolo cuadrado (ícono de la app, cabecera y pestaña del panel) |

Después de cambiar algo ahí: `python3 tools/cliente/aplicar.py` (necesita Pillow). El
script copia nombre, colores, logos, tarifas y SQL a la app, al panel y a `supabase/cliente/`.
La compilación de la APK se niega a seguir si eso no está al día.

## Estructura

```
cliente/         Configuración y logos del cliente (lo único que cambia entre clientes)
tools/cliente/   aplicar.py: lleva cliente/ al resto del proyecto
core/            Kotlin puro: dinero en enteros, resultados, textos ASCII, reloj
domain/          Kotlin puro: reglas de negocio (tarifas, caja, autorizaciones…)
                 domain/…/cliente/Cliente.kt lo genera aplicar.py
printer-escpos/  Kotlin puro: comandos ESC/POS y QR para la impresora térmica
app/             App Android (Compose, Room, WorkManager, Supabase)
web/             Panel web del dueño y la supervisora (Next.js; ver web/README.md)
supabase/        Servidor: migraciones, SQL para un proyecto nuevo, pruebas (ver supabase/README.md)
.github/         Flujos de GitHub Actions, todos a mano para ahorrar minutos
```

Reglas que se mantienen en todos los clientes:

- Dinero en pesos chilenos, en enteros (sin decimales).
- La app solo lleva la clave **publicable** de Supabase; la compilación falla si aparece una secreta.
- La seguridad la pone el servidor (RLS y funciones); el panel solo usa la sesión de quien entra.

## Flujos de GitHub Actions (todos manuales)

| Flujo | Para qué | Minutos aprox. |
|---|---|---|
| Compilar APK | Pruebas + APK + pre-release para instalar | 10–15 |
| Supabase base de datos | Pruebas del servidor en un Supabase local | 5–8 |
| Envío de la cola contra Supabase local | Prueba app ↔ servidor | 10–15 |
| Panel web | Lint, pruebas, build y prueba en navegador | 8–12 |

Ninguno corre solo con un push: el plan gratis de GitHub tiene 2.000 minutos al mes
compartidos entre todos los repositorios privados.
