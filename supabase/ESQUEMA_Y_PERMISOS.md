# Esquema PostgreSQL y permisos por rol (fase 4)

Fuente de verdad: `supabase/migrations/`. Este documento lo resume.

## 1. Qué se crea y qué no

| Área | Tablas | Estado |
|---|---|---|
| Personas | `profile` (rol y estado de cada cuenta de Supabase Auth) | Creada |
| Teléfonos | `device` | Creada |
| Tarifas | `tariff` + `tariff_version` (versiones inmutables) | Creada |
| Métodos de pago | `payment_method` (con `kind`: efectivo, electrónico o sin clasificar) | Creada |
| Operaciones recibidas | `operation` (una fila por `operationId` del teléfono) | Creada |
| Estancias | `stay` | Creada |
| Cobros | `payment` | Creada |
| Autorizaciones | `authorization_request` + `authorization_rule` | Creada |
| Incidencias | `incident` | Creada |
| Auditoría | `audit_log` (automática por triggers) | Creada |
| Turnos | `shift` | Creada en `20261022000100` (aplicada en dev el 22-10-2026, no en producción). Un turno por teléfono; solo pasa de OPEN a CLOSED una vez. Las operaciones v1 siguen guardando `*_shift_ref` como texto, sin clave foránea |
| Caja y arqueos | `cash_movement` (inmutable); el arqueo vive en `shift` | Creada en `20261022000100`. Sin `cash_count` aparte |
| Anulación de cobros | `payment_void` (inmutable, una por cobro) | Creada en `20261022000100` |
| Tickets especiales | `special_ticket_issue` (emisión y anulación) | Creada en `20261022000100`. Los usos siguen solo en el teléfono |
| Convenios | `agreement` | **No creada.** Vive solo en el teléfono |
| Configuración del negocio | `app_setting` | **No creada.** Depende de la decisión D4 (si la configuración baja del servidor) |

## 2. Relaciones

```mermaid
erDiagram
    AUTH_USERS ||--|| PROFILE : "id"
    PROFILE ||--o{ DEVICE : "registered_by"
    TARIFF ||--|{ TARIFF_VERSION : "tariff_id"
    PROFILE ||--o{ TARIFF_VERSION : "created_by"
    DEVICE ||--o{ OPERATION : "device_id"
    PROFILE ||--o{ OPERATION : "submitted_by / actor_user_id"
    OPERATION ||--o| STAY : "entry_operation_id / close_operation_id"
    TARIFF_VERSION |o--o{ STAY : "tariff_version_id (opcional)"
    DEVICE ||--o{ STAY : "entry_device_id / exit_device_id"
    PROFILE |o--o{ STAY : "entry_user_id / exit_user_id"
    STAY ||--o{ PAYMENT : "stay_id"
    OPERATION ||--|| PAYMENT : "operation_id"
    PAYMENT_METHOD |o--o{ PAYMENT : "payment_method_id (opcional)"
    STAY |o--o{ AUTHORIZATION_REQUEST : "stay_id"
    PAYMENT |o--o{ AUTHORIZATION_REQUEST : "payment_id"
    PROFILE ||--o{ AUTHORIZATION_REQUEST : "requested_by / decided_by"
    STAY |o--o{ INCIDENT : "stay_id"
    OPERATION |o--o{ INCIDENT : "operation_id"
```

En palabras:

- La **estancia** nace con la operación `STAY_ENTRY_REGISTERED` y se cierra con `STAY_CLOSED`. Guarda las dos (`entry_operation_id`, `close_operation_id`).
- Cada **cobro** pertenece a una estancia y a la operación `PAYMENT_REGISTERED` que lo creó (relación 1 a 1).
- Cada **operación** guarda la estancia (`stay_id`) y la operación previa (`causation_operation_id`). Así se reconstruye la cadena entrada, cobro y salida.
- Las **autorizaciones** apuntan a la estancia o al cobro afectado. Quien pidió y quien decidió son siempre perfiles autenticados.
- Las **incidencias** apuntan a la estancia, el cobro y la operación que las originaron.

## 3. Identificadores únicos y restricciones

| Regla | Dónde |
|---|---|
| `stay.id` = `uuid` de Room; `payment.id` = `uuid` de Room; `operation.id` = `operationId` de Room | Clave primaria |
| El mismo `operationId` no se aplica dos veces | `operation` PK + `payload_hash` |
| Un teléfono no repite número de secuencia | `operation (device_id, client_seq)` único |
| Un teléfono no repite código de ticket | `stay (entry_device_id, public_code)` único |
| Un cobro no se registra dos veces por reintentos | `payment.idempotency_key` único, `payment.operation_id` único |
| Una tarifa no repite número de versión | `tariff_version (tariff_id, version)` único |
| Importes en pesos enteros y no negativos; un cobro es mayor que 0 | `CHECK` |
| Una estancia cerrada tiene salida, total y operación de cierre | `CHECK stay_closed_has_totals` |
| Solo el dueño decide su propia solicitud; una decisión tiene autor y hora | Trigger `auth_request_not_self` en `authorization_request` (desde 15-12-2026) |
| Estados con los mismos nombres que los enum de Kotlin | `CHECK ... in (...)` |

**Índices:** estancias por patente y estado, por estado, por fecha de entrada y por usuario. Cobros por estancia, por usuario y fecha, y por verificación pendiente. Operaciones por estancia, por remitente y las que no fueron aceptadas. Solicitudes e incidencias por estado. Auditoría por fila y por fecha.

## 4. Históricos que no cambian

Lo hacen cumplir triggers, que aplican también a `service_role` y al panel de Supabase:

- **Nada se borra.** `DELETE` y `TRUNCATE` fallan en todas las tablas de negocio.
- **Inmutables:** `operation`, `audit_log` y `tariff_version`.
- **`stay`:** los datos del ingreso no cambian. La patente solo cambia mediante una operación de corrección, que queda auditada. Una estancia cerrada no cambia su salida ni sus importes. Una anulada no cambia nada. Los estados solo avanzan: de ACTIVE a CLOSED o VOIDED, y de CLOSED a VOIDED.
- **`payment`:** el monto, la estancia, la fecha, el autor y el método no cambian. Solo pueden avanzar la vigencia (CONFIRMED a VOIDED) y la verificación del dinero:
  - DECLARED_UNVERIFIED a VERIFIED o DISCREPANT;
  - DISCREPANT a VERIFIED;
  - UNCLASSIFIED a CASH_RECEIVED o DECLARED_UNVERIFIED.

  Un pago en efectivo nunca pasa a «verificado».
- **Autorizaciones e incidencias:** se deciden o resuelven una sola vez.
- **Perfiles:** siempre queda al menos un dueño activo.
- **Tarifas:** cambiar una tarifa es crear una versión nueva. La estancia conserva la instantánea con la que entró (`tariff_snapshot`).

## 5. Matriz de permisos por rol

El rol se lee de `profile` con `auth.uid()`. Nada de lo que envíe el teléfono (ni un rol, ni un id de usuario) decide permisos. Una cuenta desactivada o sin perfil no ve nada.

| Recurso | Anónimo | Empleado | Supervisora | Dueño |
|---|---|---|---|---|
| Perfiles | ❌ | Lee el suyo | Lee todos | Lee, crea y modifica |
| Teléfonos | ❌ | Lee; registra con `register_device` | Igual | Igual, y además desactiva |
| Tarifas y métodos de pago | ❌ | Lee | Lee | Lee, crea y modifica (versión nueva) |
| Enviar operaciones (`ingest_operations`) | ❌ | ✅ a su nombre | ✅ a su nombre | ✅ a su nombre |
| Estancias | ❌ | Lee las activas y las que él registró o cerró | Igual, más las que tienen una solicitud | Lee todas |
| Cobros | ❌ | Lee los suyos | Los suyos, más los ligados a una solicitud | Lee todos |
| Operaciones recibidas | ❌ | Lee las suyas | Lee las suyas | Lee todas |
| Turnos, caja, anulaciones de cobro y tickets especiales (v2) | ❌ | Lee lo que él envió | Lee lo que ella envió (P14) | Lee todo |
| Pedir autorización | ❌ | ✅ | ✅ | ✅ |
| Decidir autorización | ❌ | ❌ | Solo los tipos que el dueño habilite | ✅ todas |
| Decidir su propia solicitud | ❌ | ❌ | ❌ | ✅ (15-12-2026) |
| Incidencias | ❌ | Lee las que reportó | Lee todas y resuelve | Lee todas y resuelve |
| Reglas de autorización | ❌ | ❌ | Lee | Lee y modifica |
| Auditoría | ❌ | ❌ | ❌ | Lee |
| Insertar o editar estancias, cobros u operaciones directamente | ❌ | ❌ | ❌ | ❌ (solo mediante funciones) |
| Borrar cualquier registro | ❌ | ❌ | ❌ | ❌ |

### Bloqueos documentados (no se crearon políticas permisivas)

| # | Qué falta decidir | Cómo queda hoy |
|---|---|---|
| P7 | Qué acciones son sensibles y cuáles decide la supervisora | `authorization_rule` está vacía, así que solo decide el dueño. El dueño habilita tipos para la supervisora sin migrar |
| P14 (nueva) | Si la supervisora ve información financiera (todos los cobros y las operaciones de otros) | Solo ve lo suyo y lo ligado a solicitudes |
| P10 | Turnos y caja | Sin tablas; solo se guardan las referencias de texto |
| D4 | Si tarifas y métodos bajan del servidor al teléfono | Resuelto en la app: descarga manual desde «Cuenta», todo o nada (contrato §12) |
| P15 (nueva) | Verificación de pagos electrónicos: quién la hace y contra qué | El esquema admite la transición, pero no hay función que la haga. Queda para la fase 6 |

## 5 bis. Cuentas individuales en la app

- **Alta de un trabajador:** el dueño crea la cuenta (correo y contraseña) en el panel de
  Supabase → Authentication → Users. No se crea por SQL ni desde la app, y la app no
  lleva ninguna clave de administración. La persona inicia sesión en «Cuenta» y ve su
  código (UUID); el dueño la registra en «Equipo» (insert/update en `profile`, que RLS
  solo permite al dueño). El guardia `profile_guard` impide dejar al sistema sin dueño
  activo, y la app además no deja al dueño cambiar su propio perfil.
- **Rol:** siempre lo confirma el servidor al iniciar sesión o al volver a consultar.
  El teléfono guarda la última verificación para seguir operando sin conexión.
  Cuenta desactivada o sin perfil → el teléfono deja de usarla como autor.
- **Autor:** el UUID verificado queda en la estancia (`entryUserRef`, `exitUserRef`),
  el pago (`userRef`), cada operación de la cola (`actorUserRef`, que el servidor
  compara con `auth.uid()`), el turno y cada fila de la auditoría local (trigger
  `operation_log_actor`).
- **Permisos en la app** (`AccessPolicy` y `OperatingRules`, mismo criterio que RLS).
  Desde el 22-10-2026 **sin una cuenta verificada no se opera**: ya no existen los modos
  «sin vincular» ni «vinculado sin sesión». Cada permiso se comprueba en el repositorio
  antes de guardar; las pantallas además ocultan lo no permitido.

| Acción | Sin sesión | Empleado | Supervisora | Dueño |
|---|---|---|---|---|
| Abrir caja (si no hay otra abierta en el teléfono) | ❌ | ✅ | ✅ | ✅ |
| Ingreso, cobro, movimientos de caja (solo en la caja propia) | ❌ | ✅ | ✅ | ✅ |
| Corregir matrícula (con caja abierta; el empleado solo en la suya) | ❌ | ✅ | ✅ | ✅ |
| Cerrar la caja (arqueo), propia o de otra persona | ❌ | ❌ | ✅ | ✅ |
| Anular estancia o pago (en la caja abierta del teléfono) | ❌ | ❌ | ✅ | ✅ |
| Emitir o anular ticket especial | ❌ | ❌ | ✅ | ✅ |
| Ver y reimprimir/compartir cierres | ❌ | solo los propios | todos | todos |
| Historial, resumen del período, auditoría, crear copia, exportar CSV | ❌ | ❌ | ✅ | ✅ |
| Impresora (elegir y probar) | ❌ | ✅ | ✅ | ✅ |
| Descargar configuración | ❌ | ✅ | ✅ | ✅ |
| Restaurar copia; tarifas, métodos, tipos, convenios, ajustes de operación | ❌ | ❌ | ❌ | ✅ |
| Equipo | ❌ | ❌ | ❌ | ✅ |

- **Caja (turno):** una sola abierta por teléfono. Ingresos, cobros y movimientos los hace
  solo quien la abrió. Sin caja abierta no hay ninguna operación financiera. El cierre (arqueo)
  lo hace la supervisora o el dueño, también el de la caja de un empleado (decisión del dueño,
  27-10-2026; el servidor todavía no comprueba el rol en `SHIFT_CLOSED`). El cierre es
  condicional (`status = 'OPEN'`), así que un segundo cierre no cambia nada, y guarda el
  reporte de cierre congelado (`shift.closeReport`, Room v5, solo local; el contrato con el
  servidor no cambió). Un pago de una caja ya cerrada no se puede anular desde la app.
- **Cambio de turno:** cerrar una caja no toca las estancias abiertas. Siguen dentro con su
  matrícula, código, hora de ingreso y tarifa congelada (`tariffSnapshot`), y aparecen en
  «Vehículos activos» del turno siguiente marcadas como de un turno anterior (la lista no se
  filtra por turno). La estancia guarda el turno de ingreso (`entryShiftRef`) y el de salida
  (`exitShiftRef`); el pago, el turno que lo recibió (`payment.shiftRef`). Por eso la caja, el
  panel («del turno») y el reporte de cierre cuentan solo lo cobrado por cada caja, y el
  resumen del período (supervisora y dueño) es el único que junta turnos. El servidor ya
  recibía estos mismos campos (`entry_shift_ref`, `exit_shift_ref`, `shift_ref`): no cambió
  el contrato ni hubo migración.
- **Decisiones pendientes del dueño** (se aplicó lo más restrictivo, sin inventar política):
  1. Reapertura de una caja cerrada: no existe.
  2. Entrega de caja entre trabajadores sin cerrarla: no existe; se cierra y se abre otra.
  3. Autorización de una diferencia de caja: hoy queda registrada con explicación
     obligatoria y viaja al servidor en `SHIFT_CLOSED`; no hay aprobación aparte.
  4. Devolución o anulación de un pago de una caja cerrada: bloqueada.
  5. Permiso de impresora: lo tiene cualquier cuenta que opera.
  6. Medios de pago «sin clasificar»: se muestran aparte y no suman al efectivo.
  7. Los botones CSV se quitaron de la pantalla de cierres; la exportación sigue en el
     código (`ReportRepository.exportCsv`), sin botón. Falta decidir si vuelve a otra pantalla.

## 5 ter. Acceso rápido con PIN en el teléfono compartido

Sin cambios en el servidor: ni tablas, ni funciones, ni RLS, ni Edge Functions.

- **Identidad:** cada trabajador sigue teniendo su propia cuenta de Supabase Auth, creada por
  el dueño en el panel. No hay cuentas compartidas ni la cuenta del dueño hace de otra persona.
- **Sesión por persona:** al entrar una vez con correo y contraseña, la sesión de Supabase de
  esa persona queda guardada en el teléfono, cifrada con AES-GCM y una clave del Android
  Keystore (`noBackupFilesDir/perfiles.bin`, fuera de Room, preferencias y respaldos). Las
  contraseñas nunca se guardan.
- **PIN:** de 4 a 6 dígitos, sin secuencias, repeticiones ni PIN comunes. Se guarda solo su
  huella PBKDF2-HMAC-SHA256 (120.000 iteraciones, sal propia por perfil), dentro del archivo
  cifrado. El PIN solo libera la sesión de su propio perfil; no existe en el servidor y no
  reemplaza a Supabase Auth: todo lo que llega al servidor va con la sesión de esa persona y
  lo autorizan RLS y la ingesta.
- **Intentos:** 3 fallos = 30 s de bloqueo, 4 = 1 min, 5 = 5 min, 6–7 = 15 min, 8–9 = 30 min.
  Al décimo se borran la sesión y el PIN de ese perfil: debe volver a entrar con correo y
  contraseña. Atrasar el reloj del teléfono no levanta el bloqueo.
- **Acciones críticas:** quien entró con PIN no puede usar Equipo, configuración (tarifas,
  métodos, tipos, convenios, ajustes) ni restaurar copias hasta confirmar con su contraseña
  (`CriticalActions`). El resto sigue la matriz de §5 bis; las anulaciones de la supervisora
  las vuelve a validar el servidor al recibirlas.
- **Envío de la cola:** cada operación sale solo con la sesión de su autor
  (`SyncTransport.sessionUserId`, consulta `nextPendingAfterOfTypesFor`). Las de una persona
  que ya no está desbloqueada salen con su sesión guardada, en un cliente aparte. El servidor,
  además, difiere toda operación cuyo autor no sea `auth.uid()`. Así un cambio de usuario nunca
  reasigna operaciones pendientes.
- **Al bloquear** (cerrar sesión, cerrar la caja, 2 minutos en segundo plano o reinicio de la
  app) nadie queda como autor, las pantallas del anterior se descartan y la caja abierta no
  se cierra: el siguiente trabajador queda bloqueado hasta que su dueño la cierre o la cierre
  una supervisora o el dueño.
- **Desactivar** (lógico, `profile.active = false`): al guardar en Equipo o al verificar con el
  servidor, el perfil se quita del teléfono y su sesión se cierra. El historial no cambia.
- **PIN olvidado:** «Olvidé mi PIN» → correo y contraseña → PIN nuevo. Si tampoco tiene la
  contraseña, el dueño la cambia en el panel y luego usa «Restablecer PIN» en Equipo.
- **Permisos adicionales por persona:** no existen en el servidor (solo el rol en `profile`).
  Agregarlos requeriría cambiar el esquema y RLS: no se hizo.

## 6. Funciones de la API

| Función | Quién | Qué hace |
|---|---|---|
| `register_device(device_id, name)` | Miembro activo | Registra el teléfono a nombre de la sesión. Es idempotente |
| `ingest_operations(device_id, operations[])` | Miembro activo, con teléfono registrado | Aplica hasta 100 operaciones de la cola. Ver el [contrato](CONTRATO_SINCRONIZACION.md) |
| `request_authorization(...)` | Miembro activo | Crea una solicitud a nombre de la sesión. Es idempotente por id |
| `decide_authorization(id, decisión, nota)` | Dueño, o supervisora si hay regla | Guarda la decisión con `decided_by = auth.uid()` |
| `resolve_incident(id, resolución)` | Supervisora o dueño | Cierra la incidencia a su nombre |

Todas son `SECURITY DEFINER` con `search_path` vacío. Fijan el autor con `auth.uid()`, y `anon` no puede ejecutarlas.
