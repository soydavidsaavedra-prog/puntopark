package com.estacionamiento.domain.sync

import com.estacionamiento.domain.model.SyncState
import kotlin.coroutines.cancellation.CancellationException

/** La cola local, vista por el motor. En la app la implementa Room (`SyncOutbox`). */
interface OutboxStore {
    suspend fun deviceId(): String
    suspend fun isDeviceRegistered(): Boolean
    suspend fun markDeviceRegistered()

    /** Operaciones en PENDING, en orden de `seq`. */
    suspend fun nextPending(limit: Int): List<WireOperation>

    /**
     * Como [nextPending], solo las de [actorUserRef] (y las anteriores a las cuentas, sin autor).
     * Las de otra persona esperan a que se envíen con la sesión de esa persona.
     */
    suspend fun nextPendingFor(limit: Int, actorUserRef: String): List<WireOperation> =
        nextPending(Int.MAX_VALUE).filter { it.actorUserRef == null || it.actorUserRef == actorUserRef }.take(limit)

    /**
     * Como [nextPendingFor] (o [nextPending] si [actorUserRef] es null), solo con `seq` mayor
     * que [afterSeq]. Con esto una pasada sigue avanzando aunque algunas queden en espera.
     */
    suspend fun nextPendingAfter(afterSeq: Long, limit: Int, actorUserRef: String?): List<WireOperation> =
        (if (actorUserRef == null) nextPending(Int.MAX_VALUE) else nextPendingFor(Int.MAX_VALUE, actorUserRef))
            .filter { it.seq > afterSeq }.take(limit)

    /** Por autor: `seq` de su operación pendiente más antigua (sin las que no tienen autor). */
    suspend fun oldestPendingSeqByActor(): Map<String, Long> =
        nextPending(Int.MAX_VALUE).mapNotNull { op -> op.actorUserRef?.let { it to op.seq } }
            .groupBy({ it.first }, { it.second }).mapValues { (_, seqs) -> seqs.min() }

    suspend fun beginAttempt(operationId: String)
    suspend fun recordFailure(operationId: String, error: String)

    /** Devuelve a PENDING lo que quedó en SENDING por una pasada interrumpida. */
    suspend fun recoverInterrupted()

    /** Aplica la respuesta y devuelve el estado en que quedó la operación. */
    suspend fun applyResponse(operationId: String, response: ServerResponse): SyncState
}

/**
 * Fallo del transporte. [permanent] = repetir no lo arregla (sesión inválida, teléfono
 * desactivado, petición rechazada): hay que avisar a una persona. Si no, es pasajero
 * (sin red, tiempo agotado, servidor caído o saturado) y se reintenta con espera.
 * En ambos casos las operaciones siguen en la cola.
 */
class SyncTransportFailure(message: String, val permanent: Boolean, cause: Throwable? = null) : Exception(message, cause)

/** El servidor, visto por el motor. En la app lo implementa supabase-kt. */
interface SyncTransport {
    /** Hay una sesión con la que enviar. Sin ella no se intenta nada. */
    suspend fun hasSession(): Boolean

    /**
     * UUID de la cuenta de la sesión. Con él solo se envían las operaciones de esa cuenta:
     * una operación nunca viaja con la sesión de otra persona. null = sin filtro.
     */
    suspend fun sessionUserId(): String? = null

    /** Libera lo que el transporte haya abierto para una pasada. */
    suspend fun close() {}

    /** `register_device`. Lanza si el servidor lo rechaza o no hay red. */
    suspend fun registerDevice(deviceId: String)

    /** `ingest_operations`: recibe el lote en JSON y devuelve la respuesta en JSON. Lanza si no hay respuesta. */
    suspend fun ingest(deviceId: String, batchJson: String): String

    /**
     * `my_operation_reviews`: revisión en el servidor de operaciones enviadas por esta cuenta.
     * Nunca lanza por un error del servidor: devuelve [ReviewLookup.Unavailable].
     */
    suspend fun operationReviews(operationIds: List<String>): ReviewLookup =
        ReviewLookup.Unavailable("Este envío no consulta revisiones")

    /** `request_authorization`. Lanza [SyncTransportFailure] si no hay respuesta o el servidor la rechaza. */
    suspend fun requestAuthorization(request: AuthorizationRequestWire): AuthorizationSendResult =
        throw SyncTransportFailure("Este envío no pide autorizaciones", permanent = false)

    /** `authorization_requests_view`. Nunca lanza por un error del servidor. */
    suspend fun authorizationStatuses(ids: List<String>): AuthorizationLookup =
        AuthorizationLookup.Unavailable("Este envío no consulta autorizaciones")
}

/** Resultado de una pasada de sincronización. */
data class SyncReport(
    val outcome: Outcome,
    val synced: Int = 0,
    val conflicts: Int = 0,
    val rejected: Int = 0,
    /** Diferidas por el servidor o sin respuesta: siguen en la cola. */
    val retrying: Int = 0,
    val error: String? = null,
) {
    enum class Outcome {
        /** No queda nada pendiente que se pueda enviar ahora. */
        DONE,

        /** Algo quedó en la cola para otro intento (red, timeout, diferidas). */
        RETRY_LATER,

        /** No hay sesión: no se envió nada. */
        NOT_SIGNED_IN,

        /** Error permanente: reintentar no sirve hasta que alguien lo corrija. La cola queda intacta. */
        BLOCKED,
    }

    companion object {
        /**
         * Junta las pasadas de varias sesiones (una por autor). Si alguna quedó para otro
         * intento, se reintenta; luego pesa un error permanente.
         */
        fun merge(a: SyncReport, b: SyncReport): SyncReport {
            val outcomes = setOf(a.outcome, b.outcome)
            val outcome = listOf(Outcome.RETRY_LATER, Outcome.BLOCKED, Outcome.DONE).firstOrNull { it in outcomes } ?: Outcome.NOT_SIGNED_IN
            return SyncReport(
                outcome, a.synced + b.synced, a.conflicts + b.conflicts, a.rejected + b.rejected, a.retrying + b.retrying,
                a.error ?: b.error,
            )
        }
    }
}

/**
 * Envía la cola al servidor según el contrato. Garantías:
 * - nunca marca una operación como enviada sin una respuesta del servidor para ella;
 * - un fallo de red o una respuesta ilegible devuelve todo el lote a la cola, con el
 *   mismo `operationId` (el servidor responderá DUPLICATE a lo que ya tenía);
 * - una operación sin línea en la respuesta vuelve a la cola;
 * - las que quedan en espera (diferidas o sin respuesta) no frenan a las siguientes: la
 *   pasada avanza por `seq` y no vuelve a enviar en la misma pasada lo que ya envió;
 * - un fallo del transporte detiene la pasada.
 *
 * No admite dos pasadas simultáneas sobre la misma cola: quien lo llame debe garantizarlo.
 */
class SyncEngine(
    private val store: OutboxStore,
    private val transport: SyncTransport,
    private val batchSize: Int = SyncWire.MAX_BATCH,
    private val maxBatchesPerRun: Int = 20,
) {
    init {
        require(batchSize in 1..SyncWire.MAX_BATCH)
        require(maxBatchesPerRun >= 1)
    }

    /** [untilSeq]: solo envía operaciones con `seq` menor (null = sin límite). */
    suspend fun runOnce(untilSeq: Long? = null): SyncReport {
        if (!transport.hasSession()) return SyncReport(SyncReport.Outcome.NOT_SIGNED_IN)
        val actor = transport.sessionUserId()
        // Solo corre una pasada a la vez (el worker es único), así que lo que esté en SENDING quedó colgado.
        store.recoverInterrupted()
        val deviceId = store.deviceId()

        if (!store.isDeviceRegistered()) {
            try {
                transport.registerDevice(deviceId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return SyncReport(outcomeOf(e), error = describe("No se pudo registrar el teléfono", e))
            }
            store.markDeviceRegistered()
        }

        var synced = 0
        var conflicts = 0
        var rejected = 0
        var retrying = 0
        // Cada lote empieza después del último enviado en esta pasada.
        var cursor = Long.MIN_VALUE
        repeat(maxBatchesPerRun) {
            val batch = store.nextPendingAfter(cursor, batchSize, actor).filter { untilSeq == null || it.seq < untilSeq }
            if (batch.isEmpty()) {
                val outcome = if (retrying > 0) SyncReport.Outcome.RETRY_LATER else SyncReport.Outcome.DONE
                return SyncReport(outcome, synced, conflicts, rejected, retrying)
            }
            cursor = batch.maxOf { it.seq }

            batch.forEach { store.beginAttempt(it.operationId) }
            val results: Map<String, WireResult> = try {
                SyncWire.decodeResults(transport.ingest(deviceId, SyncWire.encodeBatch(batch))).associateBy { it.operationId }
            } catch (e: CancellationException) {
                // Lo que quedó en SENDING vuelve a la cola al inicio de la próxima pasada.
                throw e
            } catch (e: Exception) {
                val error = describe("Envío fallido", e)
                batch.forEach { store.recordFailure(it.operationId, error) }
                return SyncReport(outcomeOf(e), synced, conflicts, rejected, retrying + batch.size, error)
            }

            for (op in batch) {
                val line = results[op.operationId]
                val response = line?.let { runCatching { SyncWire.toServerResponse(it) }.getOrNull() }
                if (response == null) {
                    store.recordFailure(op.operationId, if (line == null) NO_RESPONSE else "Respuesta no reconocida: ${line.status}")
                    retrying++
                    continue
                }
                when (store.applyResponse(op.operationId, response)) {
                    SyncState.SYNCED -> synced++
                    SyncState.CONFLICT -> conflicts++
                    SyncState.REJECTED -> rejected++
                    else -> retrying++
                }
            }
        }
        // Se alcanzó el máximo de lotes por pasada: queda trabajo para la siguiente.
        return SyncReport(SyncReport.Outcome.RETRY_LATER, synced, conflicts, rejected, retrying)
    }

    private fun outcomeOf(e: Exception) =
        if (e is SyncTransportFailure && e.permanent) SyncReport.Outcome.BLOCKED else SyncReport.Outcome.RETRY_LATER

    private fun describe(prefix: String, e: Exception) = "$prefix: ${e.message ?: e::class.simpleName}"

    companion object {
        const val NO_RESPONSE = "El servidor no respondió por esta operación"
    }
}

/**
 * Envía con varias sesiones del mismo teléfono (una por autor) respetando el orden en que
 * ocurrieron las cosas: en cada ronda sale primero quien tiene la operación pendiente más
 * antigua, y solo hasta donde empieza lo pendiente de otro autor con sesión aquí. Así el
 * cierre de caja de A llega antes que la apertura de B y el servidor no ve dos turnos abiertos.
 *
 * Si una ronda no avanza (algo quedó en espera), se deja de ordenar y cada sesión envía lo
 * suyo sin límite, como antes: el orden nunca deja operaciones sin enviar.
 */
class MultiAuthorSync(
    private val store: OutboxStore,
    private val engineFor: (SyncTransport) -> SyncEngine = { SyncEngine(store, it) },
    private val maxRounds: Int = 50,
) {
    suspend fun run(transports: List<SyncTransport>): SyncReport {
        val byActor = LinkedHashMap<String, SyncTransport>()
        val unfiltered = mutableListOf<SyncTransport>()
        for (t in transports) {
            if (!t.hasSession()) continue
            val id = t.sessionUserId()
            if (id == null) unfiltered += t else byActor.putIfAbsent(id, t)
        }
        var report = SyncReport(SyncReport.Outcome.NOT_SIGNED_IN)
        if (byActor.size > 1) {
            for (round in 1..maxRounds) {
                val oldest = store.oldestPendingSeqByActor().filterKeys { it in byActor }
                val first = oldest.minByOrNull { it.value } ?: break
                val bound = oldest.filterKeys { it != first.key }.values.minOrNull()
                val r = engineFor(byActor.getValue(first.key)).runOnce(untilSeq = bound)
                report = SyncReport.merge(report, r)
                val moved = r.synced + r.conflicts + r.rejected > 0
                if (r.outcome == SyncReport.Outcome.BLOCKED || !moved) break
            }
        }
        // Lo que quede, cada sesión sin límite (si ya está todo, no envía nada).
        for (t in unfiltered + byActor.values) report = SyncReport.merge(report, engineFor(t).runOnce())
        return report
    }
}

