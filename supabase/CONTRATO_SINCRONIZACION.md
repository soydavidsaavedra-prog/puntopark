# Contrato de sincronización Android ↔ PostgreSQL

Estado (fase 6): **cliente implementado y probado con un servidor simulado;
sin probar todavía contra Supabase real.** El servidor implementa este contrato en
`ingest_operations` y las pruebas SQL lo verifican. En la app:

| Pieza | Archivo |
|---|---|
| Formato del lote y de la respuesta | `domain/sync/SyncWire.kt` |
| Motor de envío (lotes, respuestas por operación, errores pasajeros y permanentes) | `domain/sync/SyncEngine.kt` |
| Llamadas `register_device` e `ingest_operations` con supabase-kt | `app/account/SupabaseSyncTransport.kt` |
| Reintentos con espera exponencial mientras la app está abierta | `app/data/sync/SyncScheduler.kt` |
| Cola de Room, línea base, estado y activación | `app/data/sync/SyncController.kt` |

El envío está **apagado** hasta que se activa en el panel. Al activarlo por primera
vez se guarda el último `seq` de la cola; lo anterior no se envía nunca.

## 1. Qué envía el teléfono

Cada fila de `sync_operation` (Room) viaja tal cual, con los mismos nombres de campo:

```json
{
  "operationId": "uuid v4, inmutable, se repite igual en cada reintento",
  "seq": 17,
  "type": "STAY_ENTRY_REGISTERED | STAY_CLOSED | PAYMENT_REGISTERED | STAY_VOIDED | STAY_PLATE_CORRECTED",
  "entityType": "STAY | PAYMENT",
  "entityUuid": "uuid del registro",
  "stayUuid": "uuid de la estancia",
  "causationOperationId": "operación previa o null",
  "deviceId": "uuid del teléfono",
  "actorUserRef": "uuid del usuario o null (pendiente)",
  "shiftRef": "referencia del turno o null",
  "authorization": "NOT_REQUIRED | REQUIRED_NOT_REQUESTED | AUTHORIZED | ...",
  "schemaVersion": 1,
  "payload": { "...": "OperationPayloads.kt; también se acepta como texto JSON" },
  "createdAt": 1792500000000
}
```

Llamada: `rpc ingest_operations(p_device_id, p_operations)`, con un lote de 1 a
100 operaciones en orden de `seq`, desde una sesión de Supabase Auth.

## 2. Qué responde el servidor (una respuesta por operación)

| `status` | Significado | Qué hace el teléfono (`SyncTransitions`) |
|---|---|---|
| `ACCEPTED` | Guardada y aplicada | `ServerResponse.Accepted` → `SYNCED` |
| `DUPLICATE` | Ya estaba, con el mismo contenido | `ServerResponse.Duplicate` → `SYNCED` |
| `CONFLICT` | Guardada, pero con una incidencia para revisión | `ServerResponse.Conflict` → `CONFLICT` (final) |
| `REJECTED` | Guardada como rechazada (o mal formada); no se aplicó | `ServerResponse.Rejected` → `REJECTED` (final) |
| `DEFERRED` | **No se guardó**; falta algo que llegará después | `fail()` → vuelve a `PENDING` y se reintenta |

`note` explica el motivo, por ejemplo `estancia_aun_no_recibida`,
`verificacion_no_permitida` o `posible_cobro_doble`.

`DEFERRED` se traduce a `ServerResponse.Deferred`: la operación vuelve a
`PENDING` con el motivo en `lastError` y se reintenta. Nunca se marca como
sincronizada.

Una operación sin línea en la respuesta, con un estado desconocido o con una
respuesta ilegible vuelve a la cola. Una línea con otro `operationId` se ignora.

## 3. Idempotencia y duplicados

- `operation.id = operationId` es la clave primaria. Si llega de nuevo el mismo
  id con el mismo contenido (mismo hash) desde el mismo teléfono, responde
  `DUPLICATE` sin tocar nada. Si es una operación ya rechazada o en conflicto,
  repite ese resultado.
- El mismo id con otro contenido se rechaza (`operation_id_reutilizado`) y no
  pisa lo guardado.
- Además del id, hay restricciones de negocio: `payment.idempotency_key` única,
  un código de ticket por teléfono y un `seq` por teléfono.
- Resultado: el teléfono entrega «al menos una vez» y el servidor aplica
  «exactamente una vez». Cortar la red o matar la app a mitad de un envío no
  duplica nada.

## 4. Operaciones relacionadas

- `causationOperationId` encadena cobro y salida con la entrada.
  - Si la previa no llegó, la respuesta es `DEFERRED`.
  - Si la previa fue rechazada, la operación se rechaza (`operacion_previa_rechazada`).
- Un cobro, cierre, anulación o corrección de una estancia que el servidor aún no
  tiene (por ejemplo, porque otro teléfono no ha sincronizado) responde `DEFERRED`.
- Dentro de un lote, cada operación se procesa en su propia subtransacción. Una
  rechazada no deshace ni detiene las demás.

## 5. Autoría

- `submitted_by` es siempre `auth.uid()`, la sesión que envía.
- `actor_user_id` se llena solo si `actorUserRef` coincide con la sesión.
  - Si viene `null` (operaciones anteriores a las cuentas), queda desconocido y no se inventa.
  - Si nombra a otra persona, la respuesta es `DEFERRED`. Esa operación espera a que esa persona inicie sesión y sincronice.
- El rol nunca viaja en la operación: el servidor lo lee de `profile`.

## 6. Conflictos entre teléfonos

| Caso | Resultado | Incidencia |
|---|---|---|
| Segundo cobro de la misma estancia desde otro teléfono | `CONFLICT`. **El cobro se guarda**, porque es dinero real | `POSSIBLE_DOUBLE_CHARGE` |
| Segundo cierre de una estancia ya cerrada | `CONFLICT`. Los importes del primer cierre no cambian | `DOUBLE_CLOSE` |
| Cierre o cobro de una estancia anulada | `CONFLICT` | `CLOSE_AFTER_VOID` / `PAYMENT_ON_VOIDED_STAY` |
| Código de ticket igual en otro teléfono | `CONFLICT`. Ambas estancias se guardan | `DUPLICATE_PUBLIC_CODE` |
| Patente ya activa sin motivo de duplicado | `CONFLICT`. Se guarda | `DUPLICATE_ACTIVE_PLATE` |
| Corrección de patente cuya «patente anterior» ya no coincide | `CONFLICT`. No se aplica | `PLATE_CORRECTION_MISMATCH` |
| Anulación o corrección hecha sin flujo de autorización (fase 3: `REQUIRED_NOT_REQUESTED`) | `CONFLICT`. Se refleja lo ocurrido en el teléfono | `UNAUTHORIZED_VOID` / `UNAUTHORIZED_PLATE_CORRECTION` |
| Anulación o corrección que dice `AUTHORIZED` sin solicitud autorizada en el servidor | `REJECTED`. No se aplica | — |
| Pago enviado como `VERIFIED` o `DISCREPANT`, o que contradice su método | `REJECTED` | — |

Ninguna incidencia borra ni corrige nada sola: la revisa una supervisora o el
dueño con `resolve_incident`.

Respecto al documento 03 de la fase 1, cambia una cosa: allí se proponía
rechazar las anulaciones sin autorización. Aquí se registran como conflicto,
porque ya ocurrieron en el teléfono y rechazarlas haría que el servidor no
reflejara la realidad.

## 6 bis. Tarifas y métodos de pago (decisión del 21-10-2026)

El servidor es la fuente oficial. El teléfono guarda una copia para operar sin red.

- **Cobros con tarifa vieja:** cada estancia guarda la instantánea de la tarifa con
  la que entró (`tariff_snapshot`, `tariff_version`). Si la tarifa cambia en el
  servidor mientras el teléfono está sin red, las estancias y cobros hechos con la
  versión anterior **se aceptan tal cual**: son hechos ya ocurridos y el dinero ya se
  cobró. Nunca se recalcula ni se corrige un cobro pasado.
- **Pagos:** el servidor guarda el nombre y el tipo del método tal como los envió el
  teléfono (`method_name`, `method_kind`), así que un método renombrado o desactivado
  en el servidor no rechaza pagos ya hechos.
- **Pendiente (siguiente tarea, sin cambios en el servidor):** descargar `tariff`,
  `tariff_version` y `payment_method` (RLS ya permite leerlos a los miembros).
  - Las estancias nuevas usarán la versión vigente descargada.
  - En el teléfono, la edición de tarifas dejará de ser la fuente oficial.
- **Pendiente (requiere una migración autorizada):** una incidencia
  `TARIFF_OUTDATED` cuando una estancia entra con una versión anterior a la vigente en
  el servidor en ese momento, para que el dueño la revise.

## 7. Reintentos y recuperación

- **Teléfono** (fase 3, ya implementado): la cola sobrevive a cierres forzados.
  `recoverInterrupted()` devuelve a `PENDING` lo que quedó en `SENDING`.
  `attempts`, `lastAttemptAt` y `lastError` registran cada intento.
- **Fase 6:**
  - Con la app abierta envía `SyncScheduler`. Con la app cerrada envía `SyncWorker`
    (WorkManager, permisos autorizados el 22-10-2026): cada 15 min como mínimo, solo
    con red y solo si el envío está activado. Las dos vías comparten un candado, así
    que nunca hay dos pasadas a la vez.
  - **Errores pasajeros** (sin red, timeout, 408, 429 y 5xx): espera de 30 s,
    1, 2, 4 y 8 min, hasta un máximo de 15 min. Al volver la red
    (`ACCESS_NETWORK_STATE`) se reintenta enseguida.
  - **Errores permanentes** (401, 403, 400 y demás 4xx): el envío se detiene y el
    panel lo muestra. Se vuelve a intentar con «Sincronizar ahora» o cada 15 min.
  - En los dos casos las operaciones siguen en la cola.
  - Lotes de hasta 100 en orden de `seq`, con una respuesta por operación. Sin
    respuesta se reenvía el mismo lote, idéntico, y el servidor responde
    `DUPLICATE` a lo que ya tenía.
- **Servidor:** cada operación es atómica. Se guarda junto con su efecto, o no
  se guarda.

## 8. Auditoría

- `operation` guarda todo lo recibido con su resultado: contenido, hash, hora
  del teléfono (`occurred_at`), hora del servidor (`received_at`), quién lo
  envió y desde qué teléfono. Es inmutable.
- `audit_log` guarda cada inserción o cambio en las tablas de negocio, con la
  fila anterior y la nueva y `auth.uid()`. Es inmutable y solo la lee el dueño.

## 9. Fuera de este contrato (fases siguientes)

- **Descarga de configuración:** implementada en la app sin función nueva en el
  servidor. Con la sesión iniciada, la app lee `tariff`, `tariff_version` y
  `payment_method` por PostgREST (RLS de miembro) y aplica todo o nada (ver §12).
  Perfiles y decisiones de autorización siguen sin bajar al teléfono.
- **Alertas por diferencias grandes** entre la hora del teléfono y la del servidor
  (los datos ya se guardan).

## 10. Operaciones v2 (migración `20261022000100_operaciones_v2`)

Estado: validada en un PostgreSQL local (`supabase/local/validar.sh`, pruebas
`tests/02_operaciones_v2.sql`) y **aplicada en estacionamiento-dev el 22-10-2026**
(versión remota `20261022003444`). No aplicada en producción. La app envía todos los
tipos (`SyncCompatibility.sendable = SERVER_V2`); una versión anterior de la app
seguía mandando solo los de v1 y dejaba el resto en cola.

Mismo sobre (§1), misma idempotencia (§3) y mismos estados (§2). Turnos, caja y
tickets **no llevan `stayUuid`**. Un payload mal formado se guarda como `REJECTED`
con la nota `<campo>_invalido` (por ejemplo `reason_invalido`). Las claves
desconocidas se toleran y quedan en `operation.payload`.

| Tipo (`entityType`, `entityUuid`) | Payload | Resultados posibles |
|---|---|---|
| `PAYMENT_VOIDED` (`PAYMENT`, `paymentUuid`) | `paymentUuid`, `stayUuid`, `amountClp` > 0, `voidedAt`, `reason` (≥ 5 caracteres sin espacios de borde) | `REQUIRED_NOT_REQUESTED` → `CONFLICT accion_sensible_sin_autorizacion` + incidencia `UNAUTHORIZED_PAYMENT_VOID` (se aplica); `AUTHORIZED` con solicitud `PAYMENT_VOID` autorizada → `ACCEPTED`, sin ella → `REJECTED autorizacion_inexistente`; otro → `REJECTED accion_sensible_no_autorizada`. Cobro ya anulado → `CONFLICT cobro_ya_anulado` (no cambia nada). Cobro aún no recibido → `DEFERRED cobro_aun_no_recibido`; cobro rechazado → `REJECTED cobro_rechazado`. Estancia o importe distintos del cobro → `REJECTED stayUuid_invalido` / `amountClp_invalido` |
| `SHIFT_OPENED` (`SHIFT`, `shiftUuid`) | `shiftUuid`, `openedAt`, `openingFloatClp` ≥ 0 | `ACCEPTED`; turno ya existente → `REJECTED turno_ya_existe`; otro turno abierto en el mismo teléfono → `CONFLICT turno_anterior_abierto` + incidencia `SHIFT_OVERLAP` (se guarda) |
| `SHIFT_CLOSED` (`SHIFT`, `shiftUuid`) | `shiftUuid`, `closedAt` ≥ apertura, `expectedCashClp`, `declaredCashClp` ≥ 0, `differenceClp` = contado − esperado, `note` (obligatoria si hay diferencia). Desde la app con arqueo de tarjeta (07-11-2026), además `cardExpectedClp`, `cardDeclaredClp` y `cardDifferenceClp` (máquina − sistema): el servidor no las valida y quedan en `operation.payload`, de donde las lee el panel | `ACCEPTED`; turno desconocido → `REJECTED turno_desconocido`; de otro teléfono → `REJECTED turno_de_otro_telefono`; ya cerrado → `CONFLICT turno_ya_cerrado` (no cambia el primer arqueo) |
| `CASH_MOVEMENT_REGISTERED` (`CASH_MOVEMENT`, `movementUuid`) | `movementUuid`, `shiftUuid`, `type` (`DEPOSIT`, `WITHDRAWAL`, `ADJUSTMENT`), `amountClp` ≠ 0 (negativo solo en ajuste), `reason`, `at` | `ACCEPTED`; turno desconocido, de otro teléfono o cerrado → `REJECTED turno_desconocido` / `turno_de_otro_telefono` / `turno_cerrado` |
| `SPECIAL_TICKET_ISSUED` (`SPECIAL_TICKET`, `issueUuid`) | `issueUuid`, `code` (8 caracteres del alfabeto de `PublicCode`), `name`, `mode`, `value`, `maxDurationMinutes`, `maxUses`, `validFrom`, `validTo`, `issuedAt` (mismas reglas que `SpecialTicketTerms`) | `ACCEPTED`; código repetido en el mismo teléfono → `REJECTED codigo_de_ticket_repetido`; igual a otro ticket de otro teléfono o a un código de estancia → `CONFLICT` + incidencia `DUPLICATE_PUBLIC_CODE` (se guarda) |
| `SPECIAL_TICKET_VOIDED` (`SPECIAL_TICKET`, `issueUuid`) | `issueUuid`, `voidedAt`, `reason` (≥ 5) | `REQUIRED_NOT_REQUESTED` → `CONFLICT accion_sensible_sin_autorizacion` + incidencia `UNAUTHORIZED_SPECIAL_TICKET_VOID` (se aplica); `AUTHORIZED` → `REJECTED autorizacion_inexistente` (aún no hay solicitudes para tickets); otro → `REJECTED`. Desconocido / de otro teléfono → `REJECTED`; ya anulado → `CONFLICT ticket_ya_anulado` |

Notas:

- Las anulaciones de cobro y de ticket son acciones sensibles: siguen la misma
  regla que `STAY_VOIDED` (§6). Como la app hoy las envía `REQUIRED_NOT_REQUESTED`,
  quedan en `CONFLICT` con incidencia, igual que las anulaciones de estancia.
- Anular un cobro no recalcula `stay.paid_clp` ni `balance_clp` en el servidor (una
  estancia cerrada no cambia sus importes): lo vigente es la suma de los cobros
  `CONFIRMED`. La anulación queda en `payment_void` y el cobro pasa a `VOIDED`.
- Un turno abierto antes de activar la sincronización (§«línea base») no existe en
  el servidor: su cierre y sus movimientos se rechazan con `turno_desconocido`.
- Con la migración v2 el servidor solo conoce emisión y anulación de tickets
  especiales. Los usos llegan con la migración v3 (§11).

## 11. Uso de tickets especiales (migración `20261022000200_tickets_uso`)

Estado: validada en el PostgreSQL local (`tests/03_tickets_uso.sql`, 39 pruebas; 253 en
total con las anteriores) y **aplicada en estacionamiento-dev el 22-10-2026** (versión
remota `20261022014222`), verificada con lecturas. No aplicada en producción. La app envía
los usos (`SyncCompatibility.sendable = SERVER_V3`); una versión anterior de la app los
dejaba en la cola y salen al actualizarla, en orden y una sola vez.

| Tipo (`entityType`, `entityUuid`) | Payload | Resultados posibles |
|---|---|---|
| `SPECIAL_TICKET_USED` (`SPECIAL_TICKET`, `useUuid`) | `useUuid` (= `entityUuid`), `issueUuid`, `stayUuid` (= `stayUuid` del sobre), `usedAt` | `ACCEPTED`. Ticket aún no recibido → `DEFERRED ticket_aun_no_recibido`; emisión rechazada → `REJECTED ticket_rechazado`. Estancia aún no recibida → `DEFERRED estancia_aun_no_recibida`. Mismo uso repetido → `REJECTED uso_ya_existe`; mismo ticket en la misma estancia → `REJECTED ticket_ya_usado_en_esta_estancia`. Ticket anulado antes del uso → `CONFLICT uso_de_ticket_anulado` + incidencia `SPECIAL_TICKET_USED_AFTER_VOID`. Más usos que `max_uses` → `CONFLICT usos_por_encima_del_maximo` + incidencia `SPECIAL_TICKET_OVERUSED`. En ambos conflictos el uso se guarda: ocurrió en el teléfono y se revisa después |

- La app encola el uso dentro de la misma transacción que el cobro, con
  `causationOperationId` = la operación de ingreso de esa estancia.
- `special_ticket_use` tiene `operation_id` único y `unique (ticket_id, stay_id)`:
  un reenvío nunca crea un segundo uso. No se puede borrar, truncar ni modificar.
- Lo leen el dueño y quien lo envió (RLS). Cada fila queda en `audit_log`.
- Los usos registrados antes de la versión 4 de la base del teléfono no se envían
  (son anteriores a la línea base), igual que el resto de lo anterior.

## 12. Descarga de configuración (app, sin migración)

- Solo con sesión de un perfil activo. Lee las tres tablas completas.
- **Todo o nada:** cualquier fila inválida (campo faltante, enum desconocido, fechas al
  revés, parámetros que la app no aceptaría a mano, nombres repetidos), una respuesta
  sin tarifas activas o sin métodos activos, o una versión menor que la ya aplicada
  rechaza la descarga entera. El teléfono sigue con la última configuración válida.
- Se aplica en una transacción de Room. Cada tarifa y método recuerda su id del
  servidor (`remoteUuid`); un cambio de parámetros crea una versión local nueva, así
  que las estancias abiertas conservan su instantánea. Un método creado a mano con el
  mismo nombre se vincula en vez de duplicarse.
- Moneda: el servidor guarda CLP sin decimales. Si el teléfono opera en otra moneda o
  con decimales, no se aplica nada.
- Huella SHA-256 del contenido canónico: se guarda en `app_setting` y en la auditoría
  (`CONFIG_DOWNLOADED`), igual que cada rechazo con su motivo.
- Tipos de vehículo, convenios, tickets especiales y lo exclusivo del teléfono en cada
  tarifa (tipo de vehículo, cargo inicial, mínimo) no existen en el servidor y no se tocan.


## 13. Varios teléfonos a la vez (vehículos compartidos, app, sin migración)

Para operar con dos o más teléfonos al mismo tiempo, cada uno con su operador, su caja y
su impresora. El envío ya sube al instante lo que registra cada teléfono; además cada
teléfono **baja** lo que registraron los demás (`app/data/sync/SharedStays.kt`):

- Cada 5 s, solo con la app a la vista, alguien desbloqueado, red y el envío activo, lee
  `stay?select=id,entry_device_id&status=eq.ACTIVE` (liviano). Las filas completas
  (`SHARED_STAY_COLUMNS`) se piden solo para ids nuevos o que cambiaron. Al volver la red,
  al traer la app al frente y tras cada envío, la lectura se adelanta.
- **Activa de otro teléfono:** se copia en Room tal cual (mismo `uuid`, `deviceId` del
  otro teléfono, nota «Ingreso registrado en otro teléfono»), sin operaciones en la cola.
  Se encuentra por patente o por el QR del ticket y se cobra como cualquier otra. El
  cobro y el cierre viajan sin `causationOperationId` (el ingreso no está en este
  teléfono) y el servidor los acepta: no exige que salga por el teléfono donde entró.
- **Propia que salió por otro teléfono:** si el servidor ya guardó su ingreso, no tiene
  nada pendiente aquí y la fila se ve `CLOSED`/`VOIDED`, se cierra aquí con los importes
  del servidor y la nota «Salida registrada en otro teléfono». No genera operaciones.
  Si RLS no la deja ver (la ingresó otra persona y quien está ahora es miembro), se deja
  como está y se vuelve a preguntar de vez en cuando.
- **Copia que ya no está activa:** se quita (si se ve cerrada, enseguida; si no se ve,
  a la segunda pasada).
- Nunca toca una estancia con operaciones sin enviar. Sin red no hace nada: cada
  teléfono sigue solo y se ponen al día al volver la red.
- Si dos teléfonos cobran el mismo vehículo sin red, el servidor ya lo deja como
  `POSSIBLE_DOUBLE_CHARGE` (§6) para que el dueño lo revise.
- RLS que se usa (ya existente, `1b_esquema.sql`): un miembro ve todas las estancias
  `ACTIVE` y las suyas; supervisora y dueño ven todas.
- Cuota: la lectura liviana pesa ~80 bytes por vehículo activo. Con 30 vehículos y dos
  teléfonos abiertos 12 h al día son ~1 GB al mes de salida de Supabase (plan gratis: 5 GB).
