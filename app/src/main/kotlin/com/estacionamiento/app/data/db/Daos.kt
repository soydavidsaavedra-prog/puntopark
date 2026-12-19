package com.estacionamiento.app.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.estacionamiento.domain.model.SyncState
import kotlinx.coroutines.flow.Flow

/** Fila mínima de la cola para contar estados. */
data class SeqState(val seq: Long, val state: SyncState)

/** `seq` de la operación pendiente más antigua de un autor. */
data class ActorOldestSeq(val actorUserRef: String, val seq: Long)

/** Por autor (null = anteriores a las cuentas): operaciones que aún se enviarán y la más antigua. */
data class UnsentByActor(val actorUserRef: String?, val count: Int, val oldestAt: Long)

@Dao
interface SettingDao {
    @Query("SELECT * FROM app_setting")
    fun observeAll(): Flow<List<SettingEntity>>

    @Query("SELECT * FROM app_setting")
    suspend fun getAll(): List<SettingEntity>

    @Upsert
    suspend fun upsertAll(settings: List<SettingEntity>)

    @Query("SELECT `value` FROM app_setting WHERE `key` = :key")
    suspend fun getValue(key: String): String?

    /** Inserta solo si la clave no existe (p. ej. el id del dispositivo, que nunca cambia). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(setting: SettingEntity): Long
}

@Dao
interface TariffDao {
    @Query("SELECT * FROM tariff ORDER BY active DESC, name")
    fun observeAll(): Flow<List<TariffEntity>>

    @Query("SELECT COUNT(*) FROM tariff WHERE active = 1")
    fun observeActiveCount(): Flow<Int>

    @Query("SELECT * FROM tariff WHERE id = :id")
    suspend fun getById(id: Long): TariffEntity?

    @Query("SELECT * FROM tariff WHERE active = 1 ORDER BY name")
    fun observeActive(): Flow<List<TariffEntity>>

    @Query("SELECT * FROM tariff WHERE id = :id")
    fun observeById(id: Long): Flow<TariffEntity?>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(tariff: TariffEntity): Long

    @Query("SELECT * FROM tariff")
    suspend fun getAll(): List<TariffEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertVersion(version: TariffVersionEntity): Long

    @Query("SELECT * FROM tariff_version WHERE tariffId = :tariffId ORDER BY version DESC")
    fun observeVersions(tariffId: Long): Flow<List<TariffVersionEntity>>

    @Update
    suspend fun update(tariff: TariffEntity)
}

@Dao
interface PaymentMethodDao {
    @Query("SELECT * FROM payment_method ORDER BY sortOrder, name")
    fun observeAll(): Flow<List<PaymentMethodEntity>>

    @Query("SELECT * FROM payment_method WHERE active = 1 ORDER BY sortOrder, name")
    fun observeActive(): Flow<List<PaymentMethodEntity>>

    @Query("SELECT * FROM payment_method WHERE id = :id")
    suspend fun getById(id: Long): PaymentMethodEntity?

    @Query("SELECT * FROM payment_method WHERE name = :name COLLATE NOCASE")
    suspend fun getByName(name: String): PaymentMethodEntity?

    @Query("SELECT * FROM payment_method")
    suspend fun getAll(): List<PaymentMethodEntity>

    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM payment_method")
    suspend fun maxSortOrder(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(method: PaymentMethodEntity): Long

    @Update
    suspend fun update(method: PaymentMethodEntity)
}

@Dao
interface StayDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(stay: StayEntity): Long

    @Query("SELECT * FROM stay WHERE id = :id")
    suspend fun getById(id: Long): StayEntity?

    @Query("SELECT * FROM stay WHERE publicCode = :code")
    suspend fun getByPublicCode(code: String): StayEntity?

    @Query("SELECT * FROM stay WHERE uuid = :uuid")
    suspend fun getByUuid(uuid: String): StayEntity?

    @Query("SELECT * FROM stay WHERE id = :id")
    fun observeById(id: Long): Flow<StayEntity?>

    @Query("SELECT * FROM stay WHERE status = 'ACTIVE' ORDER BY entryAt DESC")
    fun observeActive(): Flow<List<StayEntity>>

    @Query("SELECT * FROM stay WHERE status = 'ACTIVE'")
    suspend fun activeList(): List<StayEntity>

    /** Solo para quitar una estancia de otro teléfono que ya salió (sin cobros ni registros aquí). */
    @Delete
    suspend fun delete(stay: StayEntity)

    @Query("SELECT * FROM stay WHERE status = 'ACTIVE' AND plate = :plate")
    suspend fun getActiveByPlate(plate: String): List<StayEntity>

    /** Búsqueda por matrícula (prefijo o contenido) entre estancias activas. */
    @Query("SELECT * FROM stay WHERE status = 'ACTIVE' AND plate LIKE '%' || :plateFragment || '%' ORDER BY entryAt DESC LIMIT 50")
    suspend fun searchActiveByPlate(plateFragment: String): List<StayEntity>

    @Update
    suspend fun update(stay: StayEntity)

    @Query("UPDATE stay SET printStatus = :status, updatedAt = :at WHERE id = :id")
    suspend fun updatePrintStatus(id: Long, status: String, at: Long)

    @Query("SELECT COUNT(*) FROM stay WHERE status = 'ACTIVE'")
    fun observeActiveCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM stay WHERE entryAt >= :fromInclusive AND entryAt < :toExclusive AND status != 'VOIDED'")
    fun observeEntriesBetween(fromInclusive: Long, toExclusive: Long): Flow<Int>

    @Query("SELECT COUNT(*) FROM stay WHERE exitAt >= :fromInclusive AND exitAt < :toExclusive AND status = 'CLOSED'")
    fun observeExitsBetween(fromInclusive: Long, toExclusive: Long): Flow<Int>

    /** Entradas registradas en el turno [shiftUuid] (no anuladas). */
    @Query("SELECT COUNT(*) FROM stay WHERE entryShiftRef = :shiftUuid AND status != 'VOIDED'")
    fun observeEntriesInShift(shiftUuid: String): Flow<Int>

    /** Salidas completadas en el turno [shiftUuid], hayan entrado en él o en uno anterior. */
    @Query("SELECT COUNT(*) FROM stay WHERE exitShiftRef = :shiftUuid AND status = 'CLOSED'")
    fun observeExitsInShift(shiftUuid: String): Flow<Int>

    /** Vehículos que siguen dentro y entraron antes del turno [shiftUuid] (o sin turno). */
    @Query("SELECT COUNT(*) FROM stay WHERE status = 'ACTIVE' AND (entryShiftRef IS NULL OR entryShiftRef != :shiftUuid)")
    fun observeActiveFromEarlierShifts(shiftUuid: String): Flow<Int>

    @Query("SELECT COUNT(*) FROM stay")
    suspend fun countAll(): Int

    /** Historial: estancias que entraron o salieron en el intervalo, más recientes primero. */
    @Query(
        "SELECT * FROM stay WHERE (entryAt >= :fromInclusive AND entryAt < :toExclusive) " +
            "OR (exitAt >= :fromInclusive AND exitAt < :toExclusive) ORDER BY entryAt DESC"
    )
    suspend fun between(fromInclusive: Long, toExclusive: Long): List<StayEntity>

    @Query("SELECT * FROM stay WHERE plate LIKE '%' || :plateFragment || '%' ORDER BY entryAt DESC LIMIT 200")
    suspend fun searchAllByPlate(plateFragment: String): List<StayEntity>
}

@Dao
interface PaymentDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(payment: PaymentEntity): Long

    /** Dinero efectivamente cobrado (pagos confirmados) en el intervalo. */
    @Query("SELECT COALESCE(SUM(amountMinor), 0) FROM payment WHERE status = 'CONFIRMED' AND paidAt >= :fromInclusive AND paidAt < :toExclusive")
    fun observeCollectedBetween(fromInclusive: Long, toExclusive: Long): Flow<Long>

    /** Dinero cobrado (pagos confirmados) en el turno [shiftUuid]: el pago es del turno que lo recibió. */
    @Query("SELECT COALESCE(SUM(amountMinor), 0) FROM payment WHERE status = 'CONFIRMED' AND shiftRef = :shiftUuid")
    fun observeCollectedInShift(shiftUuid: String): Flow<Long>

    @Query("SELECT COUNT(*) FROM payment")
    suspend fun countAll(): Int

    @Query("SELECT * FROM payment WHERE idempotencyKey = :key")
    suspend fun getByIdempotencyKey(key: String): PaymentEntity?

    @Query("SELECT * FROM payment WHERE uuid = :uuid")
    suspend fun getByUuid(uuid: String): PaymentEntity?

    @Query("SELECT * FROM payment WHERE stayId = :stayId ORDER BY paidAt")
    suspend fun forStay(stayId: Long): List<PaymentEntity>

    @Query("SELECT * FROM payment WHERE stayId = :stayId ORDER BY paidAt")
    fun observeForStay(stayId: Long): Flow<List<PaymentEntity>>

    @Query("SELECT * FROM payment WHERE id = :id")
    suspend fun getById(id: Long): PaymentEntity?

    @Update
    suspend fun update(payment: PaymentEntity)

    @Query("SELECT * FROM payment WHERE paidAt >= :fromInclusive AND paidAt < :toExclusive ORDER BY paidAt")
    suspend fun between(fromInclusive: Long, toExclusive: Long): List<PaymentEntity>

    @Query(
        "SELECT payment.*, payment_method.kind AS methodKind FROM payment " +
            "JOIN payment_method ON payment_method.id = payment.methodId WHERE payment.shiftRef = :shiftUuid ORDER BY paidAt"
    )
    suspend fun forShift(shiftUuid: String): List<PaymentWithKind>
}

@Dao
interface OperationLogDao {
    @Insert
    suspend fun insert(entry: OperationLogEntity): Long

    @Query("SELECT * FROM operation_log ORDER BY at DESC, id DESC LIMIT :limit")
    suspend fun latest(limit: Int): List<OperationLogEntity>

    @Query("SELECT * FROM operation_log WHERE stayId = :stayId ORDER BY at, id")
    suspend fun forStay(stayId: Long): List<OperationLogEntity>
}

/** Trabajo de impresión con los datos mínimos de su estancia para mostrarlo en la cola. */
data class PrintJobWithStay(
    @androidx.room.Embedded val job: PrintJobEntity,
    val plate: String?,
    val publicCode: String?,
)

@Dao
interface PrintJobDao {
    @Insert
    suspend fun insert(job: PrintJobEntity): Long

    @Update
    suspend fun update(job: PrintJobEntity)

    @Query("SELECT * FROM print_job WHERE id = :id")
    suspend fun getById(id: Long): PrintJobEntity?

    @Query(
        "SELECT print_job.*, stay.plate AS plate, stay.publicCode AS publicCode FROM print_job " +
            "LEFT JOIN stay ON stay.id = print_job.stayId " +
            "WHERE print_job.status IN ('PENDING', 'SENDING', 'ERROR') " +
            "ORDER BY print_job.createdAt DESC LIMIT 100"
    )
    fun observeOpen(): Flow<List<PrintJobWithStay>>

    @Query("SELECT * FROM print_job WHERE stayId = :stayId ORDER BY createdAt DESC")
    fun observeForStay(stayId: Long): Flow<List<PrintJobEntity>>

    @Query("SELECT COALESCE(MAX(copyNumber), 0) FROM print_job WHERE stayId = :stayId AND documentType = :type")
    suspend fun maxCopy(stayId: Long, type: String): Int

    /** Trabajos que quedaron «Enviando» porque la app se cerró a mitad de envío. */
    @Query("SELECT * FROM print_job WHERE status = 'SENDING'")
    suspend fun interrupted(): List<PrintJobEntity>

    @Query("SELECT * FROM print_job WHERE status IN ('PENDING', 'ERROR') ORDER BY createdAt")
    fun observePending(): Flow<List<PrintJobEntity>>

    @Query("SELECT * FROM print_job WHERE stayId = :stayId ORDER BY createdAt")
    suspend fun forStay(stayId: Long): List<PrintJobEntity>
}

@Dao
interface SyncOperationDao {
    /** ABORT: un operationId repetido es un error de programación, nunca se sobrescribe. */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(op: SyncOperationEntity): Long

    @Update
    suspend fun update(op: SyncOperationEntity)

    @Query("SELECT * FROM sync_operation WHERE operationId = :operationId")
    suspend fun getByOperationId(operationId: String): SyncOperationEntity?

    /** Próximas operaciones a enviar, en el orden en que ocurrieron. */
    @Query("SELECT * FROM sync_operation WHERE state = 'PENDING' ORDER BY seq LIMIT :limit")
    suspend fun nextPending(limit: Int): List<SyncOperationEntity>

    @Query("SELECT * FROM sync_operation WHERE state = 'SENDING'")
    suspend fun sending(): List<SyncOperationEntity>

    @Query("SELECT * FROM sync_operation WHERE stayUuid = :stayUuid ORDER BY seq")
    suspend fun forStay(stayUuid: String): List<SyncOperationEntity>

    @Query("SELECT operationId FROM sync_operation WHERE stayUuid = :stayUuid AND type = 'STAY_ENTRY_REGISTERED' ORDER BY seq LIMIT 1")
    suspend fun entryOperationId(stayUuid: String): String?

    @Query("SELECT COUNT(*) FROM sync_operation WHERE state IN ('PENDING', 'SENDING')")
    fun observeUnsentCount(): Flow<Int>

    /** Como [nextPending], pero solo las posteriores a [afterSeq] (lo anterior a activar la sincronización no se envía). */
    @Query("SELECT * FROM sync_operation WHERE state = 'PENDING' AND seq > :afterSeq ORDER BY seq LIMIT :limit")
    suspend fun nextPendingAfter(afterSeq: Long, limit: Int): List<SyncOperationEntity>

    /** Como [nextPendingAfter], limitado a los tipos que el servidor sabe recibir. */
    @Query("SELECT * FROM sync_operation WHERE state = 'PENDING' AND seq > :afterSeq AND type IN (:types) ORDER BY seq LIMIT :limit")
    suspend fun nextPendingAfterOfTypes(afterSeq: Long, types: List<String>, limit: Int): List<SyncOperationEntity>

    /** Como [nextPendingAfterOfTypes], solo las de [actor] y las anteriores a las cuentas (sin autor). */
    @Query(
        "SELECT * FROM sync_operation WHERE state = 'PENDING' AND seq > :afterSeq AND type IN (:types) " +
            "AND (actorUserRef IS NULL OR actorUserRef = :actor) ORDER BY seq LIMIT :limit"
    )
    suspend fun nextPendingAfterOfTypesFor(afterSeq: Long, types: List<String>, actor: String, limit: Int): List<SyncOperationEntity>

    /** Operaciones de [actor] que aún se enviarán (pendientes o enviándose, posteriores a [afterSeq] y de [types]). */
    @Query(
        "SELECT COUNT(*) FROM sync_operation WHERE state IN ('PENDING', 'SENDING') AND seq > :afterSeq " +
            "AND type IN (:types) AND actorUserRef = :actor"
    )
    suspend fun unsentCountFor(afterSeq: Long, types: List<String>, actor: String): Int

    /** Lo que aún se enviará, agrupado por autor (posterior a [afterSeq] y de [types]). */
    @Query(
        "SELECT actorUserRef, COUNT(*) AS count, MIN(createdAt) AS oldestAt FROM sync_operation " +
            "WHERE state IN ('PENDING', 'SENDING') AND seq > :afterSeq AND type IN (:types) GROUP BY actorUserRef"
    )
    fun observeUnsentByActor(afterSeq: Long, types: List<String>): Flow<List<UnsentByActor>>

    /** Por autor, la operación pendiente más antigua que se enviará (para respetar el orden entre sesiones). */
    @Query(
        "SELECT actorUserRef, MIN(seq) AS seq FROM sync_operation WHERE state = 'PENDING' AND seq > :afterSeq " +
            "AND type IN (:types) AND actorUserRef IS NOT NULL GROUP BY actorUserRef"
    )
    suspend fun oldestPendingSeqByActor(afterSeq: Long, types: List<String>): List<ActorOldestSeq>

    /** Autores con operaciones por enviar, para enviarlas con la sesión de cada uno. */
    @Query("SELECT DISTINCT actorUserRef FROM sync_operation WHERE state = 'PENDING' AND actorUserRef IS NOT NULL")
    suspend fun pendingActors(): List<String>

    @Query("SELECT COALESCE(MAX(seq), 0) FROM sync_operation")
    suspend fun maxSeq(): Long

    @Query("SELECT seq, state FROM sync_operation")
    fun observeSeqStates(): Flow<List<SeqState>>

    /** Las últimas operaciones que el servidor dejó en conflicto o rechazó, la más nueva primero. */
    @Query("SELECT * FROM sync_operation WHERE state IN ('CONFLICT', 'REJECTED') ORDER BY seq DESC LIMIT :limit")
    fun observeProblems(limit: Int): Flow<List<SyncOperationEntity>>

    @Query("SELECT COUNT(*) FROM sync_operation")
    suspend fun countAll(): Int
}

@Dao
interface VehicleTypeDao {
    @Query("SELECT * FROM vehicle_type ORDER BY sortOrder, name")
    fun observeAll(): Flow<List<VehicleTypeEntity>>

    @Query("SELECT * FROM vehicle_type WHERE active = 1 ORDER BY sortOrder, name")
    fun observeActive(): Flow<List<VehicleTypeEntity>>

    @Query("SELECT * FROM vehicle_type WHERE id = :id")
    suspend fun getById(id: Long): VehicleTypeEntity?

    @Query("SELECT * FROM vehicle_type WHERE name = :name COLLATE NOCASE")
    suspend fun getByName(name: String): VehicleTypeEntity?

    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM vehicle_type")
    suspend fun maxSortOrder(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(type: VehicleTypeEntity): Long

    @Update
    suspend fun update(type: VehicleTypeEntity)
}

@Dao
interface AgreementDao {
    @Query("SELECT * FROM agreement ORDER BY active DESC, name")
    fun observeAll(): Flow<List<AgreementEntity>>

    @Query("SELECT * FROM agreement WHERE active = 1 ORDER BY name")
    fun observeActive(): Flow<List<AgreementEntity>>

    @Query("SELECT * FROM agreement WHERE id = :id")
    suspend fun getById(id: Long): AgreementEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(agreement: AgreementEntity): Long

    @Update
    suspend fun update(agreement: AgreementEntity)
}

@Dao
interface SpecialTicketDao {
    @Query("SELECT * FROM special_ticket ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<SpecialTicketEntity>>

    @Query("SELECT * FROM special_ticket WHERE id = :id")
    suspend fun getById(id: Long): SpecialTicketEntity?

    @Query("SELECT * FROM special_ticket WHERE validationCode = :code")
    suspend fun getByCode(code: String): SpecialTicketEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(ticket: SpecialTicketEntity): Long

    @Update
    suspend fun update(ticket: SpecialTicketEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertUse(use: SpecialTicketUseEntity): Long

    @Query("SELECT * FROM special_ticket_use WHERE stayId = :stayId")
    suspend fun usesForStay(stayId: Long): List<SpecialTicketUseEntity>
}

@Dao
interface ShiftDao {
    @Query("SELECT * FROM shift WHERE status = 'OPEN' ORDER BY openedAt DESC LIMIT 1")
    suspend fun open(): ShiftEntity?

    @Query("SELECT * FROM shift WHERE status = 'OPEN' ORDER BY openedAt DESC LIMIT 1")
    fun observeOpen(): Flow<ShiftEntity?>

    @Query("SELECT * FROM shift ORDER BY openedAt DESC LIMIT :limit")
    fun observeLatest(limit: Int): Flow<List<ShiftEntity>>

    @Query("SELECT * FROM shift WHERE uuid IN (:uuids)")
    suspend fun getByUuids(uuids: List<String>): List<ShiftEntity>

    @Query("SELECT * FROM shift WHERE id = :id")
    suspend fun getById(id: Long): ShiftEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(shift: ShiftEntity): Long

    @Query("SELECT * FROM shift WHERE uuid = :uuid")
    suspend fun getByUuid(uuid: String): ShiftEntity?

    @Query("SELECT * FROM shift WHERE status = 'CLOSED' ORDER BY closedAt DESC LIMIT :limit")
    fun observeClosed(limit: Int): Flow<List<ShiftEntity>>

    /**
     * Cierra el turno solo si sigue abierto: devuelve 0 si ya estaba cerrado, así un
     * segundo cierre (doble toque, reintento) nunca lo modifica.
     */
    @Query(
        "UPDATE shift SET status = 'CLOSED', closedAt = :closedAt, expectedCashMinor = :expected, " +
            "declaredCashMinor = :declared, differenceMinor = :difference, closeNote = :note, " +
            "closedByRef = :byRef, closedByName = :byName, closeReport = :report WHERE id = :id AND status = 'OPEN'"
    )
    suspend fun closeIfOpen(
        id: Long, closedAt: Long, expected: Long, declared: Long, difference: Long, note: String?,
        byRef: String?, byName: String?, report: String,
    ): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMovement(movement: CashMovementEntity): Long

    @Query("SELECT * FROM cash_movement WHERE shiftId = :shiftId ORDER BY at")
    suspend fun movements(shiftId: Long): List<CashMovementEntity>

    /** Movimientos de la caja con el envío que los llevó al servidor (su id y lo que respondió). */
    @Query(
        "SELECT m.*, o.operationId AS operationId, o.state AS syncState FROM cash_movement m " +
            "LEFT JOIN sync_operation o ON o.entityUuid = m.uuid AND o.type = 'CASH_MOVEMENT_REGISTERED' " +
            "WHERE m.shiftId = :shiftId ORDER BY m.at, m.id"
    )
    suspend fun movementsWithSync(shiftId: Long): List<MovementWithSync>

    /** Guarda la última revisión que informó el servidor. No toca importe, motivo ni hora. */
    @Query("UPDATE cash_movement SET reviewDecision = :decision, reviewNote = :note, executed = :executed WHERE uuid = :uuid")
    suspend fun saveReview(uuid: String, decision: String?, note: String?, executed: Boolean): Int

}

/** Movimiento de caja con su envío; [syncState] null si nunca se encoló (no debería ocurrir). */
data class MovementWithSync(
    @androidx.room.Embedded val movement: CashMovementEntity,
    val operationId: String?,
    val syncState: com.estacionamiento.domain.model.SyncState?,
)

/** Pago con el tipo de su método, para cuadrar la caja. */
data class PaymentWithKind(
    @androidx.room.Embedded val payment: PaymentEntity,
    val methodKind: com.estacionamiento.domain.model.PaymentMethodKind,
)

@Dao
interface AuthorizationRequestDao {
    @Insert
    suspend fun insert(r: AuthorizationRequestEntity): Long

    @Update
    suspend fun update(r: AuthorizationRequestEntity)

    @Query("SELECT * FROM authorization_request WHERE id = :id")
    suspend fun getById(id: Long): AuthorizationRequestEntity?

    @Query("SELECT * FROM authorization_request WHERE uuid = :uuid")
    suspend fun getByUuid(uuid: String): AuthorizationRequestEntity?

    @Query("SELECT * FROM authorization_request WHERE stayId = :stayId ORDER BY requestedAt DESC, id DESC")
    fun observeForStay(stayId: Long): Flow<List<AuthorizationRequestEntity>>

    @Query("SELECT * FROM authorization_request WHERE state IN (:states) ORDER BY requestedAt, id")
    suspend fun inStates(states: List<String>): List<AuthorizationRequestEntity>

    /** Anulaciones de estancia en curso: esas estancias quedan en pausa, fuera de «vehículos dentro». */
    @Query("SELECT * FROM authorization_request WHERE kind = 'STAY_VOID' AND state IN ('PENDING_SEND', 'SENT', 'AUTHORIZED')")
    fun observeOpenStayVoids(): Flow<List<AuthorizationRequestEntity>>

    @Query("SELECT * FROM authorization_request WHERE kind = 'STAY_VOID' AND state IN ('PENDING_SEND', 'SENT', 'AUTHORIZED')")
    suspend fun openStayVoids(): List<AuthorizationRequestEntity>

    @Query("SELECT * FROM authorization_request WHERE state IN (:states) AND requesterRef = :requester ORDER BY requestedAt, id")
    suspend fun inStatesFor(states: List<String>, requester: String): List<AuthorizationRequestEntity>

    /** Personas con solicitudes por enviar o por decidir: sus sesiones también se usan en la pasada. */
    @Query("SELECT DISTINCT requesterRef FROM authorization_request WHERE state IN ('PENDING_SEND', 'SENT', 'AUTHORIZED')")
    suspend fun openRequesters(): List<String>

    /**
     * Solicitudes de [requester] por enviar, por decidir o autorizadas sin aplicar: su sesión debe
     * seguir aquí. Una autorizada ya vencida en este reloj ([now]) no cuenta: no se puede usar.
     */
    @Query(
        "SELECT COUNT(*) FROM authorization_request WHERE requesterRef = :requester AND state IN ('PENDING_SEND', 'SENT', 'AUTHORIZED') " +
            "AND NOT (state = 'AUTHORIZED' AND expiresAt IS NOT NULL AND expiresAt <= :now)"
    )
    suspend fun countOpenFor(requester: String, now: Long): Int
}
