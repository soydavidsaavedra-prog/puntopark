# Dar de alta un cliente nuevo

Guía paso a paso para crear el sistema de un cliente a partir de esta plantilla: app
Android + panel web + servidor Supabase, con su nombre, logo, colores y tarifas.

**Quién hace qué**

- **Tú (David):** crear las cuentas (Supabase y Vercel), pegar el SQL, crear el usuario del
  dueño, instalar la APK en los teléfonos.
- **Claude** (en el hilo del cliente): crear el repositorio, llenar `cliente/`, generar la
  clave de firma, compilar y publicar la APK, y los cambios de interfaz que pida el dueño.

Tiempo aproximado: 1 a 2 horas la primera vez, con los datos del cliente a mano.

---

## 0. Datos que hay que pedirle al cliente

| Dato | Ejemplo | Dónde va |
|---|---|---|
| Nombre del negocio (tickets, panel, reportes) | `ESTACIONAMIENTO CENTRO` | `nombre` |
| Nombre corto (debajo del ícono del teléfono, máx. 30) | `Est. Centro` | `nombreCorto` |
| Logo completo, PNG con fondo transparente, 1.000 px o más de ancho | — | `cliente/logo.png` |
| Símbolo cuadrado (ícono), PNG transparente, ideal 1024×1024 | — | `cliente/isologo.png` |
| 2 colores: principal y uno oscuro (cabecera del panel) | `#0B6E4F`, `#08261C` | `colores` |
| Correo y nombre del dueño | `dueno@empresa.cl` | `dueno` |
| Tarifas: minutos por bloque, precio general, tramos iniciales (opcional), camión y ticket diario (`null` si no se usan) | 30, 900, `[{"hasta": 20, "precio": 500}]`, 1500, 4000 | `tarifas` |
| Medios de pago (siempre uno de efectivo) | Efectivo, Tarjeta | `mediosPago` |

Si el cliente no tiene el símbolo cuadrado, se puede recortar del logo. Los colores tienen
que dejar leer texto blanco encima: `aplicar.py` avisa si son muy claros.

---

## 1. Repositorio del cliente (Claude, con tu OK)

1. Crear un repositorio **privado** nuevo en tu GitHub desde la plantilla, por ejemplo
   `estacionamiento-centro` (en GitHub: plantilla → **Use this template** → Private).
   No tiene límite de cantidad en el plan gratis.
2. Llenar `cliente/cliente.json` y reemplazar `cliente/logo.png` y `cliente/isologo.png`.
   - `android.applicationId`: **único por cliente** y para siempre, por ejemplo
     `cl.dsstudio.estcentro`. Si dos clientes lo comparten, sus apps se pisan en un teléfono.
   - `slug`: minúsculas y guiones; es el nombre del archivo APK.
   - `supabase`: se completa en el paso 2.6.
3. Correr `python3 tools/cliente/aplicar.py` y revisar los avisos.
4. Crear la **clave de firma** del cliente (una sola vez, nunca se cambia):
   ```sh
   keytool -genkeypair -v -keystore clave-CLIENTE.keystore -alias androiddebugkey \
     -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
     -dname "CN=NOMBRE DEL CLIENTE"
   base64 -w0 clave-CLIENTE.keystore > clave-CLIENTE.base64
   ```
   - Guardar el contenido de `clave-CLIENTE.base64` como secreto del repositorio
     **`CLAVE_FIRMA_BASE64`** (Settings → Secrets and variables → Actions → New repository secret).
   - Guardar una **copia de respaldo** de la clave fuera del repositorio. Si se pierde, las
     APK nuevas no se pueden instalar encima: habría que desinstalar y se pierden los datos
     del teléfono.
   - La clave nunca se sube al repositorio.
5. Subir los cambios a `main`.

---

## 2. Servidor Supabase (tú)

### 2.1 Cuenta y proyecto

1. Crear la cuenta en [supabase.com](https://supabase.com) (plan Free).
2. **New project**:
   - Name: el del cliente, por ejemplo `estacionamiento-centro`.
   - Database password: generar una y **guardarla** en tu gestor de contraseñas.
   - Region: **South America (São Paulo)**.
3. Esperar a que diga que el proyecto está listo (1 o 2 minutos).

### 2.2 Seguridad de las cuentas

En **Authentication → Sign In / Providers**:

- **Allow new users to sign up: desactivado.** Las cuentas las creas tú; nadie se registra solo.
- En **Email**: contraseña mínima de 12 caracteres.

### 2.3 Pegar el esquema (3 archivos, en orden)

Los archivos están en el repositorio del cliente, carpeta `supabase/cliente/`.

Para **cada uno**, en este orden: `1a_esquema.sql`, `1b_esquema.sql`, `1c_esquema.sql`:

1. **SQL Editor → New query** (una pestaña nueva por archivo).
2. Abrir el archivo, copiar **todo** el contenido y pegarlo.
3. **Run**. Debe terminar con *Success. No rows returned*.

Si Supabase muestra un aviso de «operación destructiva» o similar, confirmar: el archivo
solo crea cosas en una base vacía. Si sale un error, no se guardó nada de ese archivo: copiar
el mensaje y pasárselo a Claude. `1a` se niega a correr si la base ya tiene el esquema, y
`1b`/`1c` se niegan si falta el anterior.

### 2.4 Usuario del dueño

**Authentication → Users → Add user → Create new user**:

- Email: el del dueño (el mismo de `cliente.json`).
- Password: una fuerte, de 12 o más.
- Marcar **Auto Confirm User**.

### 2.5 Perfil del dueño y medios de pago

SQL Editor → New query → pegar **todo** `supabase/cliente/2_dueno_y_configuracion.sql` → Run.

Debe mostrar una fila con el nombre del dueño, su correo, rol `OWNER` y los medios de pago.
Se puede volver a pegar sin riesgo: si el dueño ya existe, no cambia nada.

### 2.5b Tarifas desde el panel (si `configDesdePanel` es `true`)

Pegar `supabase/cliente/3_dueno_acceso_total.sql` y luego `supabase/cliente/4_tarifas_desde_panel.sql`.
El paso 4 crea la tarifa «General» del servidor (revisar los valores al final del archivo:
están escritos a mano para cada cliente) y permite que el dueño cambie tarifas, tramos,
cortesía y medios de pago en el panel («Tarifas y modalidades»). Los teléfonos los descargan
solos y en la app quedan de solo lectura. Se puede volver a pegar sin riesgo.

### 2.5c Anulaciones en pausa (todos los clientes)

Pegar `supabase/cliente/5_anulaciones_en_pausa.sql`. Cuando un teléfono pide anular una
estadía, esa estadía sale de «vehículos dentro» y su tiempo se detiene en TODOS los teléfonos
y en el panel, hasta que la decidan. Sin este paso la app funciona igual, pero solo el teléfono
que pidió la anulación la pone en pausa. Se puede volver a pegar sin riesgo.

### 2.6 Datos para la app y el panel

En **Project Settings → API Keys** (o el botón **Connect**):

- **Project URL**: `https://xxxxxxxxxxxxxxxxxxxx.supabase.co`
- **Publishable key**: empieza con `sb_publishable_`.

Pasárselas a Claude: son públicas por diseño. **Nunca** copiar ni enviar la *secret key*
(`sb_secret_…`) ni la contraseña de la base.

> **Ojo con el plan Free:** Supabase pausa los proyectos gratis después de 7 días sin uso.
> Con el estacionamiento operando todos los días no pasa, pero si el cliente cierra una
> semana, hay que entrar a Supabase y apretar **Restore**. Los datos no se pierden.

---

## 3. Primera APK (Claude)

1. Claude pone la URL y la publishable key en `cliente/cliente.json`, corre `aplicar.py`
   y sube el cambio.
2. GitHub → repositorio del cliente → **Actions → Compilar APK → Run workflow**
   (con «Publicar» marcado). Tarda unos 12 minutos.
3. Si termina en verde, la APK queda en **Releases** como *pre-release*:
   `slug-versión-commit.apk`, con su SHA-256 al lado.

El flujo se niega a publicar si falta la clave de firma o si `cliente/` no está aplicado.

---

## 4. Panel web en Vercel (tú)

1. Crear la cuenta en [vercel.com](https://vercel.com) entrando **con tu GitHub**.
2. **Add New → Project → Import Git Repository** → elegir el repositorio del cliente
   (si no aparece: *Adjust GitHub App Permissions* y dar acceso solo a ese repositorio).
3. Antes de **Deploy**:
   - **Root Directory: `web`** (botón *Edit*).
   - **Environment Variables**:
     - `SUPABASE_URL` = la Project URL del paso 2.6
     - `SUPABASE_PUBLISHABLE_KEY` = la publishable key del paso 2.6
4. **Deploy**. Al terminar, copiar la dirección (`https://<proyecto>.vercel.app`).
5. **Settings → Deployment Protection**: dejar **Standard Protection** (protege las
   vistas previas, no la dirección principal). Si la dirección principal pide entrar a
   Vercel, la protección está en *All Deployments*: cambiarla.
6. En Supabase: **Authentication → URL Configuration → Site URL** = la dirección del panel.

Desde ahí, cada cambio que se suba a `main` actualiza el panel solo (no gasta minutos de GitHub).

> **Ojo con el plan de Vercel:** el plan gratis (Hobby) es para uso personal y no comercial
> según los términos de Vercel. Para un negocio que paga por el sistema, lo correcto es el
> plan Pro, o revisarlo con el cliente.

---

## 5. Puesta en marcha

1. **Panel:** el dueño entra con su correo y contraseña. Revisar Resumen, Tarifas y
   Configuración. En **Mi cuenta** puede cambiar su contraseña.
2. **Teléfonos:** descargar la APK desde Releases en el teléfono (o pasarla por cable),
   abrirla y permitir *instalar apps de esta fuente*. Comparar el SHA-256 si se quiere
   verificar.
3. **Primera apertura de la app:** seguir la configuración inicial. Entrar con la cuenta
   del dueño.
4. **Menú → Tarifas → Cargar tarifas confirmadas:** crea General (con sus tramos), y Camión y
   Ticket diario si el cliente los usa, con los precios de `cliente.json`, y los medios de pago. Se pueden editar después.
5. **Menú → Tickets e impresora:** emparejar la impresora térmica y probar.
6. **Equipo (supervisora y empleados):** para cada persona,
   1. Supabase → Authentication → Users → Add user → Create new user (correo, contraseña,
      Auto Confirm);
   2. en la app, con el dueño: **Menú → Equipo** → registrar con el código de esa cuenta y elegir el rol.

---

## 6. Versiones nuevas

1. Hacer el cambio pedido por el dueño (Claude).
2. En `cliente/cliente.json` subir `android.versionCode` en 1 y cambiar `versionName`
   (por ejemplo `1.0.0` → `1.1.0`). Correr `aplicar.py`.
3. Subir a `main` (el panel se actualiza solo) y correr **Compilar APK**.
4. Instalar la APK nueva **encima** de la anterior: con la misma clave no se pierde nada.
   **No desinstalar**: desinstalar borra los datos del teléfono.

Cambios en el servidor (SQL): ver `supabase/README.md`. Nunca volver a pegar `1a/1b/1c`
en un cliente que ya opera.

---

## 7. Minutos de GitHub Actions

Todos los flujos son manuales. Una APK gasta unos 10 a 15 minutos de los 2.000 mensuales
del plan gratis, compartidos con todos tus repositorios privados. Las pruebas del
servidor y del panel (otros flujos) solo hace falta correrlas cuando se cambia el SQL o el panel.

---

## 8. Problemas comunes

| Problema | Qué hacer |
|---|---|
| `aplicar.py` dice «Falta Pillow» | `pip install pillow` |
| Compilar APK falla en «Configuración del cliente al día» | Correr `aplicar.py` y subir lo que cambió |
| Compilar APK no publica: «falta CLAVE_FIRMA_BASE64» | Crear el secreto (paso 1.4) |
| La APK no se instala encima: «conflicto con un paquete existente» | Se firmó con otra clave. Usar siempre la del cliente; si no hay salida, desinstalar (se pierden los datos del teléfono) |
| El panel dice que falta configuración | Revisar las 2 variables en Vercel y volver a desplegar |
| La app dice que la cuenta no tiene perfil | Falta el paso 2.5 (dueño) o registrar a la persona en Equipo |
| Alguien olvidó su contraseña | Pedírselo a Claude en el hilo del cliente |
