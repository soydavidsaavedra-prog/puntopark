package com.estacionamiento.app.data.sync

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.Migrations
import com.estacionamiento.app.data.db.SettingEntity
import com.estacionamiento.app.data.db.SyncOperationEntity
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.AuthorizationStatus
import com.estacionamiento.domain.model.SyncEntityType
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.sync.OperationPayloads
import com.estacionamiento.domain.sync.OutboxProgress
import com.estacionamiento.domain.sync.RecordSyncStatus
import com.estacionamiento.domain.sync.ServerResponse
import com.estacionamiento.domain.sync.SyncTransitions
import kotlinx.coroutines.flow.Flow

/** Quién ejecuta una acción. Hoy siempre [PENDING]: aún no existen cuentas ni turnos. */
data class Actor(val userRef: String?, val shiftRef: String?) {
    companion object {
        /** Usuario y turno pendientes. No es un usuario: es la ausencia explícita de uno. */
        val PENDING = Actor(null, null)
    }
}

/**
 * Cola local de operaciones para la futura sincronización. No hace llamadas de
 * red: solo guarda, ordena y cambia el estado de las operaciones según
 * [SyncTransitions]. Ninguna operación pasa a sincronizada sin una
 * [ServerResponse] de esa misma operación.
 */
class SyncOutbox(private val db: AppDatabase, private val time: TimeSource) {
    private val dao = db.syncOperationDao()

    val unsentCount: Flow<Int> = dao.observeUnsentCount()

    /** Identificador de este dispositivo: se crea una vez y no cambia. */
    suspend fun deviceId(): String {
        db.settingDao().getValue(Migrations.DEVICE_ID_KEY)?.let { return it }
        db.settingDao().insertIfAbsent(SettingEntity(Migrations.DEVICE_ID_KEY, Uuids.random(), time.nowMillis()))
        return db.settingDao().getValue(Migrations.DEVICE_ID_KEY)!!
    }

    /**
     * Encola una operación. Debe llamarse dentro de la misma transacción que el
     * cambio que describe: así ambos se guardan juntos o ninguno.
     */
    suspend fun enqueue(
        type: SyncOperationType,
        entityType: SyncEntityType,
        entityUuid: String,
        stayUuid: String?,
        payload: String,
        at: Long,
        deviceId: String,
        actor: Actor = Actor.PENDING,
        causationOperationId: String? = null,
        authorization: AuthorizationStatus = AuthorizationStatus.NOT_REQUIRED,
    ): String {
        check(db.inTransaction()) { "La operación debe encolarse en la misma transacción que el cambio" }
        val operationId = Uuids.random()
        val p = OutboxProgress.NEW
        dao.insert(
            SyncOperationEntity(
                operationId = operationId, type = type, entityType = entityType, entityUuid = entityUuid,
                stayUuid = stayUuid, causationOperationId = causationOperationId, deviceId = deviceId,
                actorUserRef = actor.userRef, shiftRef = actor.shiftRef, authorization = authorization,
                schemaVersion = OperationPayloads.SCHEMA_VERSION, payload = payload, createdAt = at,
                state = p.state, attempts = p.attempts, lastAttemptAt = p.lastAttemptAt, lastError = p.lastError,
                acknowledgedAt = p.acknowledgedAt, serverNote = p.serverNote,
            )
        )
        return operationId
    }

    suspend fun entryOperationId(stayUuid: String): String? = dao.entryOperationId(stayUuid)

    suspend fun nextPending(limit: Int = 50): List<SyncOperationEntity> = dao.nextPending(limit)

    suspend fun get(operationId: String): SyncOperationEntity? = dao.getByOperationId(operationId)

    suspend fun statusForStay(stayUuid: String): RecordSyncStatus = RecordSyncStatus.of(dao.forStay(stayUuid).map { it.state })

    /** Marca el inicio de un envío (intentos + 1). El operationId no cambia nunca. */
    suspend fun beginAttempt(operationId: String) = transition(operationId) { SyncTransitions.start(it, time.nowMillis()) }

    /** El envío falló (red, tiempo agotado): vuelve a la cola con el error. */
    suspend fun recordFailure(operationId: String, error: String) = transition(operationId) { SyncTransitions.fail(it, error) }

    /** Aplica la respuesta del servidor a esa operación. */
    suspend fun applyResponse(operationId: String, response: ServerResponse) =
        transition(operationId) { SyncTransitions.applyResponse(it, operationId, response, time.nowMillis()) }

    /** Al arrancar: lo que quedó «enviando» por un cierre forzado vuelve a la cola. */
    suspend fun recoverInterrupted(): Int = db.withTransaction {
        val stuck = dao.sending()
        stuck.forEach { op -> dao.update(op.withProgress(SyncTransitions.recoverInterrupted(op.progress()))) }
        stuck.size
    }

    private suspend fun transition(operationId: String, change: (OutboxProgress) -> OutboxProgress): SyncOperationEntity =
        db.withTransaction {
            val op = dao.getByOperationId(operationId) ?: throw NoSuchElementException("Operación inexistente: $operationId")
            val updated = op.withProgress(change(op.progress()))
            dao.update(updated)
            updated
        }

    private fun SyncOperationEntity.progress() = OutboxProgress(state, attempts, lastAttemptAt, lastError, acknowledgedAt, serverNote)

    private fun SyncOperationEntity.withProgress(p: OutboxProgress) = copy(
        state = p.state, attempts = p.attempts, lastAttemptAt = p.lastAttemptAt, lastError = p.lastError,
        acknowledgedAt = p.acknowledgedAt, serverNote = p.serverNote,
    )
}
