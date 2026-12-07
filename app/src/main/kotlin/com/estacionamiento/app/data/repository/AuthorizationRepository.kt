package com.estacionamiento.app.data.repository

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.AuthorizationRequestEntity
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.sync.Actor
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.model.AuthorizationStatus
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.plate.Plate
import com.estacionamiento.domain.pricing.PaymentVoidRules
import com.estacionamiento.domain.sync.AuthorizationKind
import com.estacionamiento.domain.sync.AuthorizationRequestWire
import com.estacionamiento.domain.sync.AuthorizationSendResult
import com.estacionamiento.domain.sync.AuthorizationState
import com.estacionamiento.domain.sync.AuthorizationStore
import com.estacionamiento.domain.sync.AuthorizationTransitions
import com.estacionamiento.domain.sync.AuthorizationValidity
import com.estacionamiento.domain.sync.AuthorizationWire
import com.estacionamiento.domain.sync.ServerAuthorization
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject

/**
 * Solicitudes de autorización del teléfono (anular estancia, corregir matrícula, anular pago,
 * salida con saldo).
 *
 * - Pedir no cambia la estancia ni el pago: guarda la solicitud (PENDING_SEND) con su motivo,
 *   quién la pide, el teléfono y la hora. Funciona sin conexión.
 * - La pasada de sincronización la envía, lee la decisión y, si quedó AUTHORIZED, la aplica
 *   una sola vez ([applyAuthorized]): la acción se hace en una transacción junto con su
 *   operación (`authorization = AUTHORIZED`, con el id de esta solicitud) y la solicitud queda
 *   APPLIED. Si el registro ya no lo permite (salió, se anuló, la caja del pago cerró), queda
 *   FAILED con el motivo y no se aplica nada.
 * - Nunca se aplica una solicitud que el servidor no informó como AUTHORIZED.
 * - Vigencia: el servidor informa el vencimiento (24 horas desde que se pidió o desde que se
 *   autorizó) y su hora; el teléfono lo guarda traducido a su reloj ([AuthorizationValidity])
 *   y no usa una vencida, ni sin conexión. Vencer no toca la estancia ni el saldo; queda en
 *   el registro de auditoría, igual que un intento de usarla.
 */
class AuthorizationRepository(
    private val db: AppDatabase,
    private val time: TimeSource,
    private val stays: StayRepository,
    private val outbox: SyncOutbox = SyncOutbox(db, time),
) : AuthorizationStore {
    private val dao = db.authorizationRequestDao()

    fun observeForStay(stayId: Long): Flow<List<AuthorizationRequestEntity>> = dao.observeForStay(stayId)

    suspend fun requestStayVoid(stayId: Long, reason: String): AppResult<AuthorizationRequestEntity> =
        request(AuthorizationKind.STAY_VOID, stayId, null, reason) { null }

    suspend fun requestPlateCorrection(stayId: Long, newPlateRaw: String, reason: String): AppResult<AuthorizationRequestEntity> {
        val plate = Plate.normalize(newPlateRaw)
        Plate.validate(plate)?.let { return AppError.Validation(it).err() }
        return request(AuthorizationKind.STAY_PLATE_CORRECTION, stayId, null, reason) { stay ->
            if (stay.plate == plate) return@request AppError.Validation("La matrícula corregida es igual a la actual").err()
            AuthorizationWire.plateCorrectionPayload(stay.plate, plate, newPlateRaw.trim()).ok()
        }
    }

    /**
     * Salida con saldo pendiente hasta [maxBalanceClp] (la decide solo el dueño). No se aplica
     * sola: la usa una vez el cobro de la salida, si el saldo no supera el tope.
     */
    suspend fun requestExitWithBalance(stayId: Long, maxBalanceClp: Long, reason: String): AppResult<AuthorizationRequestEntity> {
        if (maxBalanceClp <= 0) return AppError.Validation("Indica el saldo máximo que quedaría pendiente").err()
        return request(AuthorizationKind.EXIT_WITH_BALANCE, stayId, null, reason) { AuthorizationWire.exitWithBalancePayload(maxBalanceClp).ok() }
    }

    suspend fun requestPaymentVoid(paymentId: Long, reason: String): AppResult<AuthorizationRequestEntity> {
        val p = db.paymentDao().getById(paymentId) ?: return AppError.NotFound("El pago no existe").err()
        PaymentVoidRules.voidError(p.status == PaymentStatus.VOIDED, reason)?.let { return AppError.Validation(it).err() }
        stays.paymentVoidBlock(p)?.let { return it.err() }
        return request(AuthorizationKind.PAYMENT_VOID, p.stayId, p, reason) { null }
    }

    private suspend fun request(
        kind: AuthorizationKind,
        stayId: Long,
        payment: com.estacionamiento.app.data.db.PaymentEntity?,
        reason: String,
        payload: suspend (com.estacionamiento.app.data.db.StayEntity) -> AppResult<String>?,
    ): AppResult<AuthorizationRequestEntity> {
        // Cualquiera que opere con la caja abierta puede pedir; decidir es del panel.
        db.operatingError(Permission.CHECKOUT)?.let { return it.err() }
        val requester = db.operatorRef() ?: return AppError.Validation("Abre tu sesión para pedir una autorización").err()
        val why = reason.trim()
        if (why.length !in 3..500) return AppError.Validation("Indica el motivo (de 3 a 500 caracteres)").err()
        return storageCall("No se pudo guardar la solicitud") {
            db.withTransaction<AppResult<AuthorizationRequestEntity>> {
                val stay = db.stayDao().getById(stayId) ?: return@withTransaction AppError.NotFound("La estancia no existe").err()
                if (payment == null && stay.status != StayStatus.ACTIVE) {
                    return@withTransaction AppError.Conflict("La estancia ya no está activa").err()
                }
                val data = when (val r = payload(stay)) {
                    null -> "{}"
                    is AppResult.Ok -> r.value
                    is AppResult.Err -> return@withTransaction AppResult.Err(r.error)
                }
                val open = dao.inStates(OPEN).any { it.kind == kind && it.stayId == stay.id && it.paymentId == payment?.id }
                if (open) return@withTransaction AppError.Conflict("Ya hay una solicitud en curso para este registro").err()
                val now = time.nowMillis()
                val entity = AuthorizationRequestEntity(
                    kind = kind, stayId = stay.id, stayUuid = stay.uuid, paymentId = payment?.id, paymentUuid = payment?.uuid,
                    reason = why, payload = data, requesterRef = requester, deviceId = outbox.deviceId(), requestedAt = now,
                    state = AuthorizationState.PENDING_SEND, updatedAt = now,
                )
                entity.copy(id = dao.insert(entity)).ok()
            }
        }
    }

    // ───────────── AuthorizationStore: lo usa la pasada de sincronización ─────────────

    override suspend fun toSend(requesterRef: String): List<AuthorizationRequestWire> =
        dao.inStatesFor(listOf(AuthorizationState.PENDING_SEND.name), requesterRef).map { it.toWire() }

    override suspend fun awaitingDecision(requesterRef: String): List<String> =
        dao.inStatesFor(listOf(AuthorizationState.SENT.name, AuthorizationState.AUTHORIZED.name), requesterRef).map { it.uuid }

    override suspend fun recordSend(id: String, result: AuthorizationSendResult) = change(id) { r ->
        val note = (result as? AuthorizationSendResult.Deferred)?.let { "Esperando que el registro llegue al servidor (${it.note})" }
        r.copy(state = AuthorizationTransitions.afterSend(r.state, result), lastError = note)
    }

    override suspend fun recordSendFailure(id: String, error: String, permanent: Boolean) = change(id) { r ->
        if (permanent && r.state == AuthorizationState.PENDING_SEND) r.copy(state = AuthorizationState.FAILED, lastError = error.take(300))
        else r.copy(lastError = error.take(300))
    }

    override suspend fun recordServer(status: ServerAuthorization) {
        db.withTransaction {
            val r = dao.getByUuid(status.id) ?: return@withTransaction
            val now = time.nowMillis()
            val next = AuthorizationTransitions.afterServer(r.state, status.status)
            // El plazo se guarda en el reloj del teléfono con la diferencia medida ahora.
            val deadline = AuthorizationValidity.localDeadline(status.expiresAt, status.serverNow, now) ?: r.expiresAt
            val updated = r.copy(
                state = next, decisionNote = status.decisionNote ?: r.decisionNote, expiresAt = deadline,
                lastError = if (next == AuthorizationState.FAILED && r.state != AuthorizationState.FAILED) "La autorización ya fue usada por otra operación" else r.lastError,
            )
            if (updated == r) return@withTransaction
            dao.update(updated.copy(updatedAt = now))
            if (next == AuthorizationState.EXPIRED && r.state != AuthorizationState.EXPIRED) {
                logExpiry(db, r, OperationType.AUTHORIZATION_EXPIRED, now, "informada_por_el_servidor", outbox.deviceId())
            }
        }
    }

    /**
     * Aplica, una por una, las autorizadas. Sin caja abierta esperan a la próxima pasada. La
     * salida con saldo no se aplica aquí: la usa el cobro de la salida.
     */
    override suspend fun applyAuthorized(): Int =
        dao.inStates(listOf(AuthorizationState.AUTHORIZED.name))
            .filter { it.kind != AuthorizationKind.EXIT_WITH_BALANCE }
            .count { applyOne(it.id) is AppResult.Ok }

    /**
     * Aplica una solicitud autorizada. Todo en una transacción: la acción, su operación y la
     * marca APPLIED, o nada. Releer el estado dentro de la transacción impide aplicarla dos veces.
     */
    suspend fun applyOne(id: Long): AppResult<AuthorizationRequestEntity> = storageCall("No se pudo aplicar la autorización") {
        db.withTransaction<AppResult<AuthorizationRequestEntity>> {
            val r = dao.getById(id) ?: return@withTransaction AppError.NotFound("La solicitud no existe").err()
            if (r.state != AuthorizationState.AUTHORIZED) {
                return@withTransaction AppError.Conflict("La solicitud no está autorizada (${r.state.label})").err()
            }
            val now = time.nowMillis()
            if (AuthorizationValidity.isExpired(r.expiresAt, now)) {
                expireOnUse(db, r, now, outbox.deviceId())
                return@withTransaction AppError.Conflict(AUTHORIZATION_EXPIRED).err()
            }
            // No es un error: sigue autorizada hasta que se cobre la salida.
            if (r.kind == AuthorizationKind.EXIT_WITH_BALANCE) {
                return@withTransaction AppError.Validation("Esta autorización se usa al cobrar la salida, con saldo dentro del tope").err()
            }
            val shift = db.shiftDao().open() ?: return@withTransaction AppError.Validation("Abre la caja para aplicar la autorización").err()
            // La operación sale a nombre de quien pidió: el servidor exige que sea esa persona.
            val actor = Actor(r.requesterRef, shift.uuid)
            val result = when (r.kind) {
                AuthorizationKind.STAY_VOID ->
                    stays.applyVoidStay(r.stayId, r.reason, actor, AuthorizationStatus.AUTHORIZED, r.uuid).map { it.second }
                AuthorizationKind.STAY_PLATE_CORRECTION -> {
                    val raw = runCatching { JSONObject(r.payload).getString("plateAfterRaw") }.getOrNull()
                        ?: return@withTransaction fail(r, "La solicitud no trae la matrícula corregida")
                    stays.applyPlateCorrection(r.stayId, raw, r.reason, actor, AuthorizationStatus.AUTHORIZED, r.uuid).map { it.second }
                }
                AuthorizationKind.PAYMENT_VOID -> {
                    val paymentId = r.paymentId ?: return@withTransaction fail(r, "La solicitud no trae el pago")
                    stays.applyPaymentVoid(paymentId, r.reason, actor, AuthorizationStatus.AUTHORIZED, r.uuid).map { it.second }
                }
                AuthorizationKind.EXIT_WITH_BALANCE -> error("se descarta arriba")
            }
            when (result) {
                is AppResult.Ok -> {
                    val applied = r.copy(state = AuthorizationState.APPLIED, appliedOperationId = result.value, lastError = null, updatedAt = time.nowMillis())
                    dao.update(applied)
                    applied.ok()
                }
                // El registro cambió desde que se pidió: no se aplica y queda el motivo.
                is AppResult.Err -> fail(r, result.error.message)
            }
        }
    }

    private suspend fun fail(r: AuthorizationRequestEntity, why: String): AppResult<AuthorizationRequestEntity> {
        dao.update(r.copy(state = AuthorizationState.FAILED, lastError = why.take(300), updatedAt = time.nowMillis()))
        return AppError.Conflict(why).err()
    }

    private suspend fun change(uuid: String, block: (AuthorizationRequestEntity) -> AuthorizationRequestEntity) {
        db.withTransaction {
            val r = dao.getByUuid(uuid) ?: return@withTransaction
            val next = block(r)
            if (next != r) dao.update(next.copy(updatedAt = time.nowMillis()))
        }
    }

    private fun AuthorizationRequestEntity.toWire() = AuthorizationRequestWire(
        id = uuid, kind = kind, stayUuid = if (kind == AuthorizationKind.PAYMENT_VOID) null else stayUuid,
        paymentUuid = paymentUuid, reason = reason, payload = payload, deviceId = deviceId, requesterRef = requesterRef,
    )

    companion object {
        private val OPEN = AuthorizationState.entries.filter { it.isOpen }.map { it.name }
    }
}

/** Una autorización vencida no se usa: hay que pedir otra. */
const val AUTHORIZATION_EXPIRED = "La autorización venció (24 horas desde que se autorizó). Pide una nueva."

/**
 * Se intentó usar una autorización vencida: queda EXPIRED y en el registro de auditoría el
 * vencimiento y el intento. No toca la estancia, el pago ni el saldo. Va dentro de la
 * transacción de quien la llama.
 */
internal suspend fun expireOnUse(db: AppDatabase, r: AuthorizationRequestEntity, now: Long, deviceId: String) {
    db.authorizationRequestDao().update(r.copy(state = AuthorizationState.EXPIRED, lastError = AUTHORIZATION_EXPIRED, updatedAt = now))
    logExpiry(db, r, OperationType.AUTHORIZATION_EXPIRED, now, "vencida_en_el_telefono", deviceId)
    logExpiry(db, r, OperationType.AUTHORIZATION_EXPIRED_USE, now, "uso_bloqueado", deviceId)
}

private suspend fun logExpiry(db: AppDatabase, r: AuthorizationRequestEntity, type: OperationType, now: Long, why: String, deviceId: String) {
    db.operationLogDao().insert(
        OperationLogEntity(
            type = type, stayId = r.stayId, paymentId = r.paymentId, at = now,
            details = "solicitud=${r.uuid};tipo=${r.kind.name};vence=${r.expiresAt ?: "?"};motivo=$why",
            actorUserRef = r.requesterRef, deviceId = deviceId,
        )
    )
}
