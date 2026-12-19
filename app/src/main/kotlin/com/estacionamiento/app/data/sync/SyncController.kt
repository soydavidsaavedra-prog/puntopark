package com.estacionamiento.app.data.sync

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.SettingEntity
import com.estacionamiento.app.data.db.SyncOperationEntity
import com.estacionamiento.app.data.db.UnsentByActor
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.sync.AuthorizationStore
import com.estacionamiento.domain.sync.AuthorizationSync
import com.estacionamiento.domain.sync.MultiAuthorSync
import com.estacionamiento.domain.sync.OutboxStore
import com.estacionamiento.domain.sync.ReviewLookup
import com.estacionamiento.domain.sync.ServerResponse
import com.estacionamiento.domain.sync.SyncCompatibility
import com.estacionamiento.domain.sync.SyncCounts
import com.estacionamiento.domain.sync.SyncEngine
import com.estacionamiento.domain.sync.SyncReport
import com.estacionamiento.domain.sync.SyncTransport
import com.estacionamiento.domain.sync.WireOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Fila de la cola tal como viaja al servidor. */
fun SyncOperationEntity.toWire() = WireOperation(
    operationId = operationId, seq = seq, type = type.name, entityType = entityType.name, entityUuid = entityUuid,
    stayUuid = stayUuid, causationOperationId = causationOperationId, deviceId = deviceId, actorUserRef = actorUserRef,
    shiftRef = shiftRef, authorization = authorization.name, schemaVersion = schemaVersion, payload = payload,
    createdAt = createdAt,
)

/** Resultado de la última pasada, para la pantalla. */
data class LastSync(val at: Long, val outcome: SyncReport.Outcome, val error: String?)

/** Ajustes de la sincronización, guardados en `app_setting`. */
class SyncSettings(private val db: AppDatabase, private val time: TimeSource) {
    private val settings = db.settingDao()

    private val values: Flow<Map<String, String>> = settings.observeAll().map { list -> list.associate { it.key to it.value } }

    val enabled: Flow<Boolean> = values.map { it[KEY_ENABLED] == "true" }.distinctUntilChanged()

    val lastSync: Flow<LastSync?> = values.map { v ->
        val at = v[KEY_LAST_AT]?.toLongOrNull() ?: return@map null
        val outcome = v[KEY_LAST_OUTCOME]?.let { o -> SyncReport.Outcome.entries.firstOrNull { it.name == o } } ?: return@map null
        LastSync(at, outcome, v[KEY_LAST_ERROR]?.takeIf { it.isNotEmpty() })
    }.distinctUntilChanged()

    val counts: Flow<SyncCounts> = combine(db.syncOperationDao().observeSeqStates(), values) { rows, v ->
        SyncCounts.of(rows.map { it.seq to it.state }, v[KEY_BASELINE_SEQ]?.toLongOrNull())
    }.distinctUntilChanged()

    /** Lo que aún se enviará, por autor. Vacío si el envío nunca se activó (nada saldrá). */
    @OptIn(ExperimentalCoroutinesApi::class)
    val unsentByActor: Flow<List<UnsentByActor>> = values.map { it[KEY_BASELINE_SEQ]?.toLongOrNull() }.distinctUntilChanged()
        .flatMapLatest { baseline ->
            if (baseline == null) flowOf(emptyList())
            else db.syncOperationDao().observeUnsentByActor(baseline, SyncCompatibility.sendable.map { it.name })
        }

    suspend fun isEnabled(): Boolean = settings.getValue(KEY_ENABLED) == "true"

    /** null = nunca se activó: no se envía nada. */
    suspend fun baselineSeq(): Long? = settings.getValue(KEY_BASELINE_SEQ)?.toLongOrNull()

    /**
     * Activa el envío. La primera vez fija la línea base: lo que ya estaba en la cola
     * no se envía nunca. La línea base no cambia al desactivar y volver a activar.
     */
    suspend fun enable() = db.withTransaction {
        val now = time.nowMillis()
        settings.insertIfAbsent(SettingEntity(KEY_BASELINE_SEQ, db.syncOperationDao().maxSeq().toString(), now))
        settings.upsertAll(listOf(SettingEntity(KEY_ENABLED, "true", now)))
    }

    /**
     * Envío obligatorio: activa el envío con línea base 0, así sale TODO lo registrado en el
     * teléfono, también lo anterior a esta versión (p. ej. una caja abierta antes). Lo ya
     * enviado no se repite: la cola solo envía lo pendiente. No hace nada si ya está así.
     */
    suspend fun enableEverything() = db.withTransaction {
        if (settings.getValue(KEY_ENABLED) == "true" && settings.getValue(KEY_BASELINE_SEQ) == "0") return@withTransaction
        val now = time.nowMillis()
        settings.upsertAll(listOf(SettingEntity(KEY_BASELINE_SEQ, "0", now), SettingEntity(KEY_ENABLED, "true", now)))
    }

    suspend fun disable() = settings.upsertAll(listOf(SettingEntity(KEY_ENABLED, "false", time.nowMillis())))

    suspend fun isDeviceRegistered(): Boolean = settings.getValue(KEY_DEVICE_REGISTERED) == "true"

    suspend fun markDeviceRegistered() = settings.upsertAll(listOf(SettingEntity(KEY_DEVICE_REGISTERED, "true", time.nowMillis())))

    suspend fun saveReport(report: SyncReport) {
        val now = time.nowMillis()
        settings.upsertAll(
            listOf(
                SettingEntity(KEY_LAST_AT, now.toString(), now),
                SettingEntity(KEY_LAST_OUTCOME, report.outcome.name, now),
                SettingEntity(KEY_LAST_ERROR, report.error.orEmpty().take(300), now),
            )
        )
    }

    companion object {
        const val KEY_ENABLED = "sync_enabled"
        const val KEY_BASELINE_SEQ = "sync_baseline_seq"
        const val KEY_DEVICE_REGISTERED = "sync_device_registered"
        const val KEY_LAST_AT = "sync_last_at"
        const val KEY_LAST_OUTCOME = "sync_last_outcome"
        const val KEY_LAST_ERROR = "sync_last_error"
    }
}

/** La cola de Room vista por [SyncEngine]. Solo entrega operaciones posteriores a la línea base. */
class RoomOutboxStore(
    private val db: AppDatabase,
    private val outbox: SyncOutbox,
    private val settings: SyncSettings,
) : OutboxStore {
    override suspend fun deviceId(): String = outbox.deviceId()
    override suspend fun isDeviceRegistered(): Boolean = settings.isDeviceRegistered()
    override suspend fun markDeviceRegistered() = settings.markDeviceRegistered()

    override suspend fun nextPending(limit: Int): List<WireOperation> {
        val baseline = settings.baselineSeq() ?: return emptyList()
        // Los tipos que el servidor aún no acepta quedan en la cola, sin enviarse (ver SyncCompatibility).
        val types = SyncCompatibility.sendable.map { it.name }
        return db.syncOperationDao().nextPendingAfterOfTypes(baseline, types, limit).map { it.toWire() }
    }

    override suspend fun nextPendingFor(limit: Int, actorUserRef: String): List<WireOperation> {
        val baseline = settings.baselineSeq() ?: return emptyList()
        val types = SyncCompatibility.sendable.map { it.name }
        return db.syncOperationDao().nextPendingAfterOfTypesFor(baseline, types, actorUserRef, limit).map { it.toWire() }
    }

    override suspend fun nextPendingAfter(afterSeq: Long, limit: Int, actorUserRef: String?): List<WireOperation> {
        val baseline = settings.baselineSeq() ?: return emptyList()
        val after = maxOf(baseline, afterSeq)
        val types = SyncCompatibility.sendable.map { it.name }
        val dao = db.syncOperationDao()
        val rows = if (actorUserRef == null) dao.nextPendingAfterOfTypes(after, types, limit)
        else dao.nextPendingAfterOfTypesFor(after, types, actorUserRef, limit)
        return rows.map { it.toWire() }
    }

    override suspend fun oldestPendingSeqByActor(): Map<String, Long> {
        val baseline = settings.baselineSeq() ?: return emptyMap()
        return db.syncOperationDao().oldestPendingSeqByActor(baseline, SyncCompatibility.sendable.map { it.name })
            .associate { it.actorUserRef to it.seq }
    }

    /**
     * Operaciones de [actorUserRef] que el servidor aún no recibió y que esta versión enviará.
     * Las anteriores a la línea base o de tipos que no se envían no cuentan: no saldrán nunca.
     */
    suspend fun unsentFor(actorUserRef: String): Int {
        val baseline = settings.baselineSeq() ?: return 0
        val types = SyncCompatibility.sendable.map { it.name }
        return db.syncOperationDao().unsentCountFor(baseline, types, actorUserRef)
    }

    override suspend fun beginAttempt(operationId: String) {
        outbox.beginAttempt(operationId)
    }

    override suspend fun recordFailure(operationId: String, error: String) {
        outbox.recordFailure(operationId, error)
    }

    override suspend fun recoverInterrupted() {
        outbox.recoverInterrupted()
    }

    override suspend fun applyResponse(operationId: String, response: ServerResponse): SyncState =
        outbox.applyResponse(operationId, response).state
}

/** Pasadas con la app cerrada. [schedule] y [cancel] se pueden llamar muchas veces. */
interface BackgroundSync {
    fun schedule()
    fun cancel()

    companion object {
        val NONE = object : BackgroundSync {
            override fun schedule() = Unit
            override fun cancel() = Unit
        }
    }
}

/**
 * Enciende y apaga el envío según el ajuste. [transportFactory] devuelve null si esta
 * versión no trae servidor configurado; puede crear el cliente de Supabase, así que
 * [applySetting] y [setEnabled] se llaman desde el hilo principal.
 *
 * Con la app abierta envía [SyncScheduler]; con la app cerrada, [background]. Las dos
 * pasan por [runPass], de a una por vez, así que una operación nunca se envía dos veces a la vez.
 */
class SyncController(
    private val scope: CoroutineScope,
    val settings: SyncSettings,
    private val store: OutboxStore,
    private val unsentCount: Flow<Int>,
    /** false si esta versión no trae servidor configurado. */
    val isConfigured: Boolean,
    private val transportFactory: () -> SyncTransport?,
    private val background: BackgroundSync = BackgroundSync.NONE,
    /**
     * Una sesión por cada otra persona con operaciones pendientes y sesión guardada en el
     * teléfono: así cada operación sale con la sesión de su autor, aunque ahora opere otro.
     */
    private val othersFactory: suspend () -> List<SyncTransport> = { emptyList() },
    /** Tras cada pasada, dentro del mismo turno exclusivo (p. ej. borrar sesiones ya sin pendientes). */
    private val afterPass: suspend () -> Unit = {},
    /** Donde se llama a [transportFactory]; las pruebas usan otro. */
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    /** Solicitudes de autorización: se envían, se lee su decisión y se aplican las autorizadas. */
    private val authorizations: AuthorizationStore? = null,
    /**
     * true = el envío está siempre activo: se enciende solo al abrir la app, envía todo lo
     * registrado en el teléfono (línea base 0) y no se puede apagar.
     * Solo tiene efecto si la versión trae servidor ([isConfigured]).
     */
    val alwaysOn: Boolean = false,
) {
    private var scheduler: SyncScheduler? = null
    private var watcher: Job? = null
    private val passLock = Mutex()
    @Volatile
    private var passInFlight: Job? = null
    /** Las pasadas cortadas o fallidas no afectan a [scope]. */
    private val passScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    private val forced get() = alwaysOn && isConfigured

    suspend fun applySetting() {
        if (forced) settings.enableEverything()
        if (settings.isEnabled()) start() else stop()
    }

    suspend fun setEnabled(on: Boolean) {
        if (on) settings.enable() else if (!forced) settings.disable()
        applySetting()
    }

    /**
     * Detiene el envío y espera a que termine la pasada en curso, sin cambiar el ajuste
     * guardado. Para tareas que reemplazan la base (restaurar una copia).
     */
    suspend fun pause() {
        stop()
        passLock.withLock { }
    }

    fun request(trigger: SyncTrigger) {
        scheduler?.request(trigger)
    }

    /**
     * Una pasada pedida por el sistema con la app cerrada. null si el envío está apagado
     * o esta versión no trae servidor; en ese caso no se toca la cola.
     */
    suspend fun runBackgroundPass(): SyncReport? {
        if (forced) settings.enableEverything()
        if (!settings.isEnabled()) return null
        val transport = withContext(mainDispatcher) { transportFactory() } ?: return null
        return runPass(transport).also { settings.saveReport(it) }
    }

    /**
     * Una pasada, de a una. Corre aparte para que [exclusive] pueda cortarla: con mala señal
     * cada llamada al servidor puede tardar hasta que vence su plazo, y quien desbloquea con
     * su PIN no debe esperar eso. Lo que quedó «enviándose» vuelve a la cola en la próxima.
     */
    private suspend fun runPass(transport: SyncTransport): SyncReport = passLock.withLock {
        val pass = passScope.async { passBody(transport) }
        passInFlight = pass
        try {
            pass.await()
        } catch (e: CancellationException) {
            // Si quien pidió la pasada fue cancelado, se propaga; si solo se cortó la pasada, se reintenta.
            currentCoroutineContext().ensureActive()
            SyncReport(SyncReport.Outcome.RETRY_LATER, error = INTERRUPTED)
        } finally {
            passInFlight = null
            withContext(NonCancellable) { pass.cancelAndJoin() }
        }
    }

    private suspend fun passBody(transport: SyncTransport): SyncReport {
        val others = othersFactory()
        // Entre varias sesiones se respeta el orden de la cola (ver MultiAuthorSync).
        val report = try {
            val sent = MultiAuthorSync(store).run(listOf(transport) + others)
            // Después de la cola: una solicitud necesita que su estancia o su pago ya estén en el
            // servidor. Lo que se aplique aquí encola operaciones que salen en la próxima pasada.
            // (el contador de la cola ya pide esa pasada). Un error aquí no anula la pasada de la cola.
            authorizations?.let { a -> runCatching { AuthorizationSync(a).run(listOf(transport) + others) } }
            sent
        } finally {
            withContext(NonCancellable) { others.forEach { runCatching { it.close() } } }
        }
        runCatching { afterPass() }
        return report
    }

    /**
     * Estado de revisión de operaciones enviadas, con la sesión abierta en la app. Solo
     * informa las que envió esa cuenta; no toca la cola.
     */
    suspend fun reviews(operationIds: List<String>): ReviewLookup {
        if (!isConfigured) return ReviewLookup.Unavailable("Esta versión no trae servidor configurado")
        val transport = withContext(mainDispatcher) { transportFactory() }
            ?: return ReviewLookup.Unavailable("Sin sesión abierta")
        if (!transport.hasSession()) return ReviewLookup.Unavailable("Sin sesión abierta")
        return transport.operationReviews(operationIds)
    }

    /**
     * Ejecuta [block] sin ninguna pasada en curso (por ejemplo, al cambiar la sesión activa).
     * No espera a que termine la pasada en curso: la corta, y la siguiente retoma lo pendiente.
     */
    suspend fun <T> exclusive(block: suspend () -> T): T {
        passInFlight?.cancel()
        return passLock.withLock { block() }
    }

    private fun start() {
        background.schedule()
        val transport = transportFactory() ?: return
        val s = scheduler ?: SyncScheduler(
            scope = scope,
            runPass = { runPass(transport) },
            onReport = { settings.saveReport(it) },
        ).also { scheduler = it }
        s.start()
        s.request(SyncTrigger.START)
        if (watcher?.isActive != true) {
            // Cada operación nueva pide una pasada (salvo durante la espera entre reintentos).
            watcher = scope.launch { unsentCount.drop(1).collect { s.request(SyncTrigger.NEW_OPERATION) } }
        }
    }

    companion object {
        const val INTERRUPTED = "Envío interrumpido (cambio de sesión): se retoma enseguida"
    }

    private fun stop() {
        background.cancel()
        watcher?.cancel()
        watcher = null
        scheduler?.stop()
    }
}
