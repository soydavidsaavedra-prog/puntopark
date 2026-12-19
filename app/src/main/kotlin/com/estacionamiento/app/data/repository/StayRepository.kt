package com.estacionamiento.app.data.repository

import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.OperationLogEntity
import com.estacionamiento.app.data.db.PaymentEntity
import com.estacionamiento.app.data.db.PrintJobEntity
import com.estacionamiento.app.data.db.AgreementEntity
import com.estacionamiento.app.data.db.SpecialTicketEntity
import com.estacionamiento.app.data.db.SpecialTicketUseEntity
import com.estacionamiento.app.data.db.ShiftEntity
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.sync.Actor
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.core.Uuids
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.domain.checkout.PaymentRules
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.PrintDocumentType
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.AuthorizationStatus
import com.estacionamiento.domain.model.StayType
import com.estacionamiento.domain.model.AgreementKind
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.pricing.EntryMode
import com.estacionamiento.domain.pricing.EntryModeRules
import com.estacionamiento.domain.model.SyncEntityType
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.plate.Plate
import com.estacionamiento.domain.pricing.AgreementCandidate
import com.estacionamiento.domain.pricing.AgreementRules
import com.estacionamiento.domain.pricing.PaymentVoidRules
import com.estacionamiento.domain.pricing.PricedCharge
import com.estacionamiento.domain.pricing.PricingResolver
import com.estacionamiento.domain.pricing.SpecialTicketRules
import com.estacionamiento.domain.pricing.SpecialTicketTerms
import com.estacionamiento.domain.pricing.Validity
import com.estacionamiento.domain.sync.AuthorizationKind
import com.estacionamiento.domain.sync.AuthorizationState
import com.estacionamiento.domain.sync.AuthorizationValidity
import com.estacionamiento.domain.sync.OperationPayloads
import com.estacionamiento.domain.sync.jsonObject
import com.estacionamiento.domain.tariff.AgreementTerms
import com.estacionamiento.domain.tariff.InvalidStayTimesException
import com.estacionamiento.domain.sync.PaymentVerificationRules
import com.estacionamiento.domain.tariff.ChargeBreakdown
import com.estacionamiento.domain.tariff.ChargeResult
import com.estacionamiento.domain.tariff.TariffCalculator
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import kotlinx.coroutines.flow.combine

sealed class EntryOutcome {
    /** [replayed] = la misma petición ya se había registrado: se devuelve esa estancia, sin crear otra. */
    data class Created(val stay: StayEntity, val printJobId: Long, val replayed: Boolean = false) : EntryOutcome()

    /** Ya hay estancias activas con esa matrícula: se requiere confirmación con motivo. */
    data class DuplicatePlate(val existing: List<StayEntity>) : EntryOutcome()
}

/**
 * Qué condición especial pide el operador al cobrar. Prioridad sin acumular:
 * ticket especial > convenio > tarifa (ver [com.estacionamiento.domain.pricing.PricingResolver]).
 */
data class PricingChoice(val agreementId: Long? = null, val specialTicketCode: String? = null)

/** Cálculo de lo que se debe en un instante de salida concreto. */
data class CheckoutQuote(
    val stay: StayEntity,
    val params: TariffParams,
    val exitAt: Long,
    val priced: PricedCharge,
    val alreadyPaid: Money,
    val agreement: AgreementEntity? = null,
    val ticket: SpecialTicketEntity? = null,
) {
    val total: Money get() = priced.total
    val due: Money get() = total - alreadyPaid
    /** Desglose ya formateado con la moneda pedida al calcular. */
    fun breakdown(): List<String> = priced.lines
}

data class CheckoutRequest(
    val stayId: Long,
    /** Instante de salida mostrado al operador al confirmar: lo cobrado es lo mostrado. */
    val exitAt: Long,
    val amount: Money,
    val methodId: Long?,
    val reference: String?,
    /** Generada una vez por pantalla de cobro; un reintento no duplica el pago. */
    val idempotencyKey: String,
    val choice: PricingChoice = PricingChoice(),
)

/** Estancia abierta; [fromEarlierShift] = entró antes de la caja abierta ahora (o sin caja). */
data class ActiveStay(val stay: StayEntity, val fromEarlierShift: Boolean)

/** Estancia del historial con la caja en que entró y aquella en que salió (si se conocen en este teléfono). */
data class HistoryEntry(val stay: StayEntity, val entryShift: ShiftEntity?, val exitShift: ShiftEntity?)

data class CheckoutReceipt(val stay: StayEntity, val payment: PaymentEntity?, val replayed: Boolean)

/** Matrícula ya dentro y quien opera no puede autorizar la excepción. */
const val DUPLICATE_NEEDS_SUPERVISOR =
    "Esa matrícula ya está dentro. La excepción la registra la supervisora o el dueño con su sesión, con el motivo."

/** Estancia con la anulación pedida (en pausa). */
const val PAUSED_BY_VOID =
    "Este vehículo tiene una anulación pedida: queda en pausa, sin cobro ni tiempo, hasta que la decidan en el panel. Si la rechazan, vuelve a la lista."

/** Saldo pendiente sin autorización del dueño. */
const val EXIT_WITH_BALANCE_NEEDS_OWNER =
    "La salida con saldo necesita la autorización del dueño: pídela en esta estancia («Pedir salida con saldo») o cobra el total."

/**
 * Estancias: ingreso, cálculo, cobro, salida, anulación y corrección. Cada
 * operación es una transacción local que deja rastro en `operation_log` y
 * encola su operación de sincronización en `sync_operation` (las tres cosas
 * se guardan juntas o ninguna). Las estancias cerradas no se modifican.
 *
 * Turnos: el ingreso queda con el turno que lo registró (`entryShiftRef`) y la salida, el
 * pago y el cierre de la estancia con el turno que los procesó (`exitShiftRef`,
 * `payment.shiftRef`), aunque sea otro. Cerrar una caja no toca las estancias abiertas.
 */
class StayRepository(
    private val db: AppDatabase,
    private val time: TimeSource,
    private val outbox: SyncOutbox = SyncOutbox(db, time),
    /** Anulaciones en curso pedidas en otros teléfonos (las informa el servidor). */
    private val pausedElsewhere: StateFlow<Map<String, Long>> = MutableStateFlow(emptyMap()),
) {
    private val stays = db.stayDao()

    /** Trabajador verificado (si lo hay) y turno abierto: quedan en la estancia, el pago, la cola y la auditoría. */
    private suspend fun currentActor() = Actor(db.operatorRef(), db.shiftDao().open()?.uuid)

    /**
     * Todos los vehículos que siguen dentro, sin filtrar por turno: una estancia abierta
     * pasa intacta de un turno al siguiente hasta que se registra su salida.
     */
    val active: Flow<List<StayEntity>> = stays.observeActive()

    /** uuid de estancia → desde cuándo su anulación está en curso (ver [PausedStays]). */
    val pausedSince: Flow<Map<String, Long>> =
        combine(db.authorizationRequestDao().observeOpenStayVoids(), pausedElsewhere) { local, remote -> PausedStays.merge(local, remote) }

    /**
     * [active] sin las anulaciones en pausa, marcando las estancias que empezaron antes del
     * turno abierto. Una en pausa no cuenta como vehículo dentro ni sigue sumando tiempo.
     */
    val activeWithOrigin: Flow<List<ActiveStay>> = combine(stays.observeActive(), db.shiftDao().observeOpen(), pausedSince) { list, open, paused ->
        list.filter { it.uuid !in paused }
            .map { ActiveStay(it, fromEarlierShift = it.entryShiftRef == null || it.entryShiftRef != open?.uuid) }
    }

    /** Vehículos con la anulación pedida: fuera de la lista, con el tiempo detenido. */
    val paused: Flow<List<PausedStay>> = combine(stays.observeActive(), pausedSince) { list, paused ->
        list.mapNotNull { s -> paused[s.uuid]?.let { PausedStay(s, maxOf(it, s.entryAt)) } }
    }

    /** Si la estancia tiene una anulación en curso, desde cuándo; si no, null. */
    suspend fun pausedAt(stay: StayEntity): Long? =
        PausedStays.merge(db.authorizationRequestDao().openStayVoids(), pausedElsewhere.value)[stay.uuid]

    /** Con la anulación pedida no se cobra: queda en pausa hasta que la decidan. */
    private suspend fun pausedError(stay: StayEntity): AppError? =
        if (pausedAt(stay) == null) null else AppError.Conflict(PAUSED_BY_VOID)

    fun observe(id: Long): Flow<StayEntity?> = stays.observeById(id)

    fun observePayments(stayId: Long): Flow<List<PaymentEntity>> = db.paymentDao().observeForStay(stayId)

    suspend fun findByCode(code: String): StayEntity? = stays.getByPublicCode(PublicCode.normalize(code))

    suspend fun searchActiveByPlate(input: String): List<StayEntity> {
        val fragment = Plate.normalize(input)
        if (fragment.isEmpty()) return emptyList()
        val paused = PausedStays.merge(db.authorizationRequestDao().openStayVoids(), pausedElsewhere.value)
        return stays.searchActiveByPlate(fragment).filter { it.uuid !in paused }
    }

    /**
     * Registra un ingreso. [requestId] identifica la petición (una por
     * formulario): repetirla devuelve la estancia ya creada en vez de crear
     * otra, y pasa a ser el UUID de la estancia.
     */
    suspend fun registerEntry(
        plateRaw: String,
        tariffId: Long,
        duplicateReason: String?,
        requestId: String = Uuids.random(),
        vehicleTypeId: Long? = null,
        /** Convenio de cliente exclusivo elegido al entrar (tarifa acordada); queda fijo en la estancia. */
        agreementId: Long? = null,
        /** Atajo usado en la pantalla, solo para la trazabilidad. */
        entryMode: EntryMode = EntryMode.NORMAL,
    ): AppResult<EntryOutcome> {
        val plate = Plate.normalize(plateRaw)
        Plate.validate(plate)?.let { return AppError.Validation(it).err() }
        if (!Uuids.isValid(requestId)) return AppError.Validation("Identificador de petición no válido").err()
        return storageCall("No se pudo registrar el ingreso") {
            db.withTransaction<AppResult<EntryOutcome>> {
                stays.getByUuid(requestId)?.let { previous ->
                    val jobId = db.printJobDao().forStay(previous.id).firstOrNull { it.documentType == PrintDocumentType.ENTRY_TICKET }?.id ?: 0L
                    return@withTransaction EntryOutcome.Created(previous, jobId, replayed = true).ok()
                }
                db.operatingError(Permission.REGISTER_ENTRY)?.let { return@withTransaction it.err() }
                val tariff = db.tariffDao().getById(tariffId)
                    ?: return@withTransaction AppError.NotFound("La tarifa seleccionada no existe").err()
                if (!tariff.active) return@withTransaction AppError.Conflict("La tarifa «${tariff.name}» está desactivada").err()
                val vehicleType = vehicleTypeId?.let {
                    db.vehicleTypeDao().getById(it) ?: return@withTransaction AppError.NotFound("El tipo de vehículo no existe").err()
                }
                if (tariff.vehicleTypeId != null && tariff.vehicleTypeId != vehicleTypeId) {
                    return@withTransaction AppError.Validation("La tarifa «${tariff.name}» es para otro tipo de vehículo").err()
                }
                val entryAgreement = agreementId?.let { id ->
                    val a = db.agreementDao().getById(id) ?: return@withTransaction AppError.NotFound("El convenio no existe").err()
                    if (a.kind != AgreementKind.AGREED_TARIFF || a.agreedTariffId == null) {
                        return@withTransaction AppError.Validation("El convenio «${a.name}» no es de tarifa acordada").err()
                    }
                    AgreementRules.applyError(AgreementCandidate(a.name, a.active, Validity(a.validFrom, a.validTo), a.vehicleTypeId), vehicleTypeId, time.nowMillis())
                        ?.let { return@withTransaction AppError.Validation(it).err() }
                    // La tarifa de la estancia es la del convenio: nunca otra.
                    if (a.agreedTariffId != tariff.id) {
                        return@withTransaction AppError.Validation("La tarifa elegida no es la del convenio «${a.name}»").err()
                    }
                    a
                }
                // Ticket diario solo con su tarifa, y su tarifa solo como ticket diario.
                EntryModeRules.tariffMismatch(entryMode, tariff.quickMode)?.let { return@withTransaction AppError.Validation(it).err() }
                if (entryMode == EntryMode.EXCLUSIVE && entryAgreement == null) {
                    return@withTransaction AppError.Validation("Elige el convenio del cliente exclusivo").err()
                }

                val existing = stays.getActiveByPlate(plate)
                val reason = duplicateReason?.trim()
                if (existing.isNotEmpty() && reason.isNullOrEmpty()) {
                    return@withTransaction EntryOutcome.DuplicatePlate(existing).ok()
                }
                // La excepción (matrícula ya dentro) la autoriza la supervisora o el dueño con su
                // sesión; el servidor la acepta con incidencia para auditoría.
                if (existing.isNotEmpty() && db.permissionError(Permission.AUTHORIZE_DUPLICATE_PLATE) != null) {
                    return@withTransaction AppError.Validation(DUPLICATE_NEEDS_SUPERVISOR).err()
                }

                val code = uniqueCode()
                val now = time.nowMillis()
                val deviceId = outbox.deviceId()
                val actor = currentActor()
                val params = tariff.toParams().copy(vehicleTypeName = vehicleType?.name)
                val stay = StayEntity(
                    publicCode = code, plate = plate, plateRaw = plateRaw.trim(), entryAt = now, exitAt = null,
                    type = if (entryAgreement != null) StayType.AGREEMENT else StayType.NORMAL, status = StayStatus.ACTIVE, tariffId = tariff.id,
                    tariffVersion = tariff.version, tariffSnapshot = TariffSnapshotCodec.encode(params),
                    agreementId = entryAgreement?.id, agreementSnapshot = entryAgreement?.snapshot(), specialTicketId = null,
                    totalMinor = null, paidMinor = 0, balanceMinor = null, chargeBreakdown = null,
                    notes = reason?.takeIf { existing.isNotEmpty() }?.let { "Ingreso con matrícula ya activa: $it" },
                    printStatus = PrintStatus.PENDING, createdAt = now, updatedAt = now,
                    uuid = requestId, deviceId = deviceId, entryUserRef = actor.userRef, entryShiftRef = actor.shiftRef,
                    vehicleTypeId = vehicleType?.id, vehicleTypeName = vehicleType?.name,
                )
                val id = stays.insert(stay)
                val opId = outbox.enqueue(
                    SyncOperationType.STAY_ENTRY_REGISTERED, SyncEntityType.STAY, stay.uuid, stay.uuid,
                    OperationPayloads.stayEntry(
                        stay.uuid, code, plate, stay.plateRaw, now, stay.tariffVersion, stay.tariffSnapshot,
                        reason?.takeIf { existing.isNotEmpty() },
                        entryMode.takeIf { it != EntryMode.NORMAL }?.name, entryAgreement?.name,
                    ),
                    now, deviceId, actor,
                )
                val jobId = db.printJobDao().insert(
                    PrintJobEntity(
                        stayId = id, documentType = PrintDocumentType.ENTRY_TICKET, copyNumber = 1,
                        status = PrintStatus.PENDING, attempts = 0, lastAttemptAt = null, lastError = null,
                        createdAt = now, updatedAt = now,
                    )
                )
                log(
                    OperationType.STAY_CREATED, id, null, now,
                    "codigo=$code;matricula=$plate;original=${plateRaw.trim()};tarifa=${tariff.id}/v${tariff.version}" +
                        (vehicleType?.let { ";vehiculo=${it.name}" } ?: "") +
                        ";modalidad=$entryMode" + (entryAgreement?.let { ";convenio=${it.id};nombre_convenio=${it.name}" } ?: "") +
                        if (existing.isNotEmpty()) ";duplicada_con=${existing.joinToString(",") { it.publicCode }};motivo=$reason" else "",
                    deviceId, opId, actor,
                )
                entryAgreement?.let { a ->
                    log(OperationType.AGREEMENT_APPLIED, id, null, now, "convenio=${a.id};nombre=${a.name};en_ingreso=true;tarifa=${tariff.id}/v${tariff.version}", deviceId, null, actor)
                }
                EntryOutcome.Created(stay.copy(id = id), jobId).ok()
            }
        }
    }

    /** Calcula la deuda para [exitAt] sin modificar nada. */
    suspend fun quote(
        stayId: Long,
        exitAt: Long,
        currency: CurrencySpec = CurrencySpec.CLP,
        choice: PricingChoice = PricingChoice(),
    ): AppResult<CheckoutQuote> = storageCall("No se pudo calcular el importe") {
        val stay = stays.getById(stayId) ?: return@storageCall AppError.NotFound("La estancia no existe").err()
        checkActive(stay)?.let { return@storageCall it.err() }
        pausedError(stay)?.let { return@storageCall it.err() }
        quoteFor(stay, exitAt, currency, choice)
    }

    /**
     * Cobra y cierra. Idempotente por [CheckoutRequest.idempotencyKey]: repetir
     * la misma petición devuelve el resultado ya registrado. Una estancia que no
     * está activa nunca se modifica.
     */
    suspend fun checkout(
        request: CheckoutRequest,
        allowPendingBalance: Boolean,
        currency: CurrencySpec,
    ): AppResult<CheckoutReceipt> =
        storageCall("No se pudo registrar el cobro") {
            db.withTransaction<AppResult<CheckoutReceipt>> {
                db.paymentDao().getByIdempotencyKey(request.idempotencyKey)?.let { previous ->
                    val stay = stays.getById(previous.stayId)!!
                    return@withTransaction CheckoutReceipt(stay, previous, replayed = true).ok()
                }
                db.operatingError(Permission.CHECKOUT)?.let { return@withTransaction it.err() }
                val stay = stays.getById(request.stayId)
                    ?: return@withTransaction AppError.NotFound("La estancia no existe").err()
                checkActive(stay)?.let { return@withTransaction it.err() }
                pausedError(stay)?.let { return@withTransaction it.err() }
                val now = time.nowMillis()
                if (request.exitAt > now + 60_000) {
                    return@withTransaction AppError.Validation("La hora de salida está en el futuro").err()
                }

                val quote = when (val q = quoteFor(stay, request.exitAt, currency, request.choice)) {
                    is AppResult.Ok -> q.value
                    is AppResult.Err -> return@withTransaction AppError.Validation(q.error.message).err()
                }
                val deviceId = outbox.deviceId()
                val actor = currentActor()
                PaymentRules.validate(quote.total, quote.alreadyPaid, request.amount, allowPendingBalance)
                    ?.let { return@withTransaction AppError.Validation(it).err() }
                // Salida con saldo: la hace el dueño, o quien tenga su autorización exacta para esta
                // estancia (de esta persona y este teléfono, sin usar) y con saldo dentro del tope.
                val balance = quote.total - (quote.alreadyPaid + request.amount)
                val exitAuth = if (balance.minor > 0 && db.permissionError(Permission.EXIT_WITH_BALANCE) != null) {
                    val auth = db.authorizationRequestDao().inStates(listOf(AuthorizationState.AUTHORIZED.name)).firstOrNull {
                        it.kind == AuthorizationKind.EXIT_WITH_BALANCE && it.stayId == stay.id &&
                            it.requesterRef == actor.userRef && it.deviceId == deviceId
                    } ?: return@withTransaction AppError.Validation(EXIT_WITH_BALANCE_NEEDS_OWNER).err()
                    // Vence 24 horas después de autorizada (hora del servidor, traducida a este reloj).
                    if (AuthorizationValidity.isExpired(auth.expiresAt, now)) {
                        expireOnUse(db, auth, now, deviceId)
                        return@withTransaction AppError.Validation(AUTHORIZATION_EXPIRED).err()
                    }
                    val max = runCatching { JSONObject(auth.payload).getLong("maxBalanceClp") }.getOrNull()
                        ?: return@withTransaction AppError.Validation("La autorización no trae el saldo máximo").err()
                    if (balance.minor > max) {
                        return@withTransaction AppError.Validation(
                            "El saldo (${currency.format(balance)}) supera lo autorizado por el dueño (${currency.format(Money(max))})",
                        ).err()
                    }
                    auth
                } else {
                    null
                }

                var payment: PaymentEntity? = null
                if (!request.amount.isZero) {
                    val methodId = request.methodId
                        ?: return@withTransaction AppError.Validation("Elige el método de pago").err()
                    val method = db.paymentMethodDao().getById(methodId)
                    if (method == null || !method.active) {
                        return@withTransaction AppError.Validation("El método de pago no está disponible").err()
                    }
                    val p = PaymentEntity(
                        stayId = stay.id, amountMinor = request.amount.minor, methodId = method.id,
                        methodName = method.name, paidAt = now, reference = request.reference?.trim()?.ifEmpty { null },
                        status = PaymentStatus.CONFIRMED, idempotencyKey = request.idempotencyKey, createdAt = now,
                        deviceId = deviceId, userRef = actor.userRef, shiftRef = actor.shiftRef,
                        verification = PaymentVerificationRules.initialFor(method.kind),
                    )
                    payment = p.copy(id = db.paymentDao().insert(p))
                }

                val paid = quote.alreadyPaid + request.amount
                val closed = stay.copy(
                    exitAt = request.exitAt,
                    status = StayStatus.CLOSED,
                    totalMinor = quote.total.minor,
                    paidMinor = paid.minor,
                    balanceMinor = (quote.total - paid).minor,
                    chargeBreakdown = quote.breakdown().joinToString("\n"),
                    updatedAt = now,
                    exitUserRef = actor.userRef, exitShiftRef = actor.shiftRef,
                    pricingSource = quote.priced.source,
                    type = when {
                        quote.ticket != null -> StayType.SPECIAL_TICKET
                        quote.agreement != null -> StayType.AGREEMENT
                        else -> stay.type
                    },
                    agreementId = quote.agreement?.id ?: stay.agreementId,
                    agreementSnapshot = quote.agreement?.snapshot() ?: stay.agreementSnapshot,
                    specialTicketId = quote.ticket?.id ?: stay.specialTicketId,
                )
                stays.update(closed)
                quote.ticket?.let { t ->
                    // Un uso por estancia: el índice único impide contarlo dos veces.
                    val use = SpecialTicketUseEntity(ticketId = t.id, stayId = stay.id, usedAt = now)
                    db.specialTicketDao().insertUse(use)
                    val after = SpecialTicketRules.afterUse(t.issueState())
                    db.specialTicketDao().update(t.copy(usesCount = after.usesCount, status = after.status, updatedAt = now))
                    // v3: el uso viaja al servidor después del ingreso (migración 20261022000200).
                    val useOp = outbox.enqueue(
                        SyncOperationType.SPECIAL_TICKET_USED, SyncEntityType.SPECIAL_TICKET, use.uuid, stay.uuid,
                        OperationPayloads.specialTicketUsed(use.uuid, t.uuid, stay.uuid, now),
                        now, deviceId, actor, causationOperationId = outbox.entryOperationId(stay.uuid),
                    )
                    log(OperationType.SPECIAL_TICKET_USED, stay.id, null, now, "ticket=${t.validationCode};usos=${after.usesCount};uso=${use.uuid}", deviceId, useOp, actor)
                }
                quote.agreement?.let { a ->
                    log(OperationType.AGREEMENT_APPLIED, stay.id, null, now, "convenio=${a.id};nombre=${a.name}", deviceId, null, actor)
                }
                val entryOp = outbox.entryOperationId(stay.uuid)
                payment?.let {
                    val payOp = outbox.enqueue(
                        SyncOperationType.PAYMENT_REGISTERED, SyncEntityType.PAYMENT, it.uuid, stay.uuid,
                        OperationPayloads.payment(
                            it.uuid, stay.uuid, it.amountMinor, it.methodName, method(it.methodId).kind.name,
                            it.verification.name, it.reference, it.paidAt, it.idempotencyKey,
                        ),
                        now, deviceId, actor, causationOperationId = entryOp,
                    )
                    log(OperationType.PAYMENT_REGISTERED, stay.id, it.id, now, "importe=${it.amountMinor};metodo=${it.methodName};verificacion=${it.verification};clave=${it.idempotencyKey}", deviceId, payOp, actor)
                }
                val closeOp = outbox.enqueue(
                    SyncOperationType.STAY_CLOSED, SyncEntityType.STAY, stay.uuid, stay.uuid,
                    OperationPayloads.stayClosed(
                        stay.uuid, request.exitAt, closed.totalMinor!!, closed.paidMinor, closed.balanceMinor!!,
                        closed.chargeBreakdown!!, payment?.uuid, exitAuth?.uuid,
                    ),
                    now, deviceId, actor, causationOperationId = entryOp,
                    authorization = if (exitAuth != null) AuthorizationStatus.AUTHORIZED else AuthorizationStatus.NOT_REQUIRED,
                )
                // La autorización se usa una sola vez: queda aplicada con esta salida.
                exitAuth?.let {
                    db.authorizationRequestDao().update(
                        it.copy(state = AuthorizationState.APPLIED, appliedOperationId = closeOp, lastError = null, updatedAt = now),
                    )
                }
                log(
                    OperationType.STAY_CLOSED, stay.id, payment?.id, now,
                    "salida=${request.exitAt};total=${closed.totalMinor};pagado=${closed.paidMinor};saldo=${closed.balanceMinor};tarifa=v${quote.params.version};origen=${quote.priced.source}",
                    deviceId, closeOp, actor,
                )
                CheckoutReceipt(closed, payment, replayed = false).ok()
            }
        }

    /**
     * Régimen anterior a las autorizaciones: anula en el acto y envía REQUIRED_NOT_REQUESTED
     * (el servidor lo deja en conflicto con incidencia). La app ya no lo ofrece: pide la
     * anulación con [AuthorizationRepository] y la aplica solo autorizada. Queda para las pruebas.
     */
    @VisibleForTesting
    internal suspend fun voidStay(stayId: Long, reason: String): AppResult<StayEntity> {
        db.operatingError(Permission.VOID_STAY)?.let { return it.err() }
        val why = reason.trim()
        if (why.length < 3) return AppError.Validation("Indica el motivo de la anulación").err()
        return storageCall("No se pudo anular la estancia") {
            db.withTransaction<AppResult<StayEntity>> {
                applyVoidStay(stayId, why, currentActor(), AuthorizationStatus.REQUIRED_NOT_REQUESTED, null).map { it.first }
            }
        }
    }

    /**
     * Anula una estancia activa (registro erróneo): no se borra, queda VOIDED con motivo.
     * Llamar dentro de una transacción. Devuelve la estancia y la operación encolada.
     */
    internal suspend fun applyVoidStay(
        stayId: Long, why: String, actor: Actor, authorization: AuthorizationStatus, authorizationRequestId: String?,
    ): AppResult<Pair<StayEntity, String>> {
        val stay = stays.getById(stayId) ?: return AppError.NotFound("La estancia no existe").err()
        checkActive(stay)?.let { return it.err() }
        val now = time.nowMillis()
        val voided = stay.copy(status = StayStatus.VOIDED, exitAt = now, notes = listOfNotNull(stay.notes, "Anulada: $why").joinToString("\n"), updatedAt = now)
        stays.update(voided)
        val deviceId = outbox.deviceId()
        val opId = outbox.enqueue(
            SyncOperationType.STAY_VOIDED, SyncEntityType.STAY, stay.uuid, stay.uuid,
            OperationPayloads.stayVoided(stay.uuid, now, why, authorizationRequestId), now, deviceId, actor,
            causationOperationId = outbox.entryOperationId(stay.uuid),
            authorization = authorization,
        )
        log(OperationType.STAY_VOIDED, stay.id, null, now, "motivo=$why" + (authorizationRequestId?.let { ";autorizacion=$it" } ?: ""), deviceId, opId, actor)
        return (voided to opId).ok()
    }

    /** Régimen anterior (ver [voidStay]): corrige en el acto. Queda para las pruebas. */
    @VisibleForTesting
    internal suspend fun correctPlate(stayId: Long, newPlateRaw: String, reason: String): AppResult<StayEntity> {
        db.operatingError(Permission.CORRECT_PLATE)?.let { return it.err() }
        val plate = Plate.normalize(newPlateRaw)
        Plate.validate(plate)?.let { return AppError.Validation(it).err() }
        val why = reason.trim()
        if (why.length < 3) return AppError.Validation("Indica el motivo de la corrección").err()
        return storageCall("No se pudo corregir la matrícula") {
            db.withTransaction<AppResult<StayEntity>> {
                applyPlateCorrection(stayId, newPlateRaw, why, currentActor(), AuthorizationStatus.REQUIRED_NOT_REQUESTED, null).map { it.first }
            }
        }
    }

    /**
     * Corrige la matrícula de una estancia activa conservando la anterior en auditoría.
     * Llamar dentro de una transacción.
     */
    internal suspend fun applyPlateCorrection(
        stayId: Long, newPlateRaw: String, why: String, actor: Actor, authorization: AuthorizationStatus, authorizationRequestId: String?,
    ): AppResult<Pair<StayEntity, String>> {
        val plate = Plate.normalize(newPlateRaw)
        Plate.validate(plate)?.let { return AppError.Validation(it).err() }
        val stay = stays.getById(stayId) ?: return AppError.NotFound("La estancia no existe").err()
        checkActive(stay)?.let { return it.err() }
        val now = time.nowMillis()
        val corrected = stay.copy(plate = plate, plateRaw = newPlateRaw.trim(), updatedAt = now)
        stays.update(corrected)
        val deviceId = outbox.deviceId()
        val opId = outbox.enqueue(
            SyncOperationType.STAY_PLATE_CORRECTED, SyncEntityType.STAY, stay.uuid, stay.uuid,
            OperationPayloads.plateCorrected(stay.uuid, stay.plate, plate, corrected.plateRaw, why, authorizationRequestId), now, deviceId, actor,
            causationOperationId = outbox.entryOperationId(stay.uuid),
            authorization = authorization,
        )
        log(OperationType.STAY_CORRECTED, stay.id, null, now, "matricula_antes=${stay.plate};matricula_despues=$plate;motivo=$why" + (authorizationRequestId?.let { ";autorizacion=$it" } ?: ""), deviceId, opId, actor)
        return (corrected to opId).ok()
    }

    private suspend fun quoteFor(stay: StayEntity, exitAt: Long, currency: CurrencySpec, choice: PricingChoice): AppResult<CheckoutQuote> {
        val params = TariffSnapshotCodec.decode(stay.tariffSnapshot)
        val paid = Money(db.paymentDao().forStay(stay.id).filter { it.status == PaymentStatus.CONFIRMED }.sumOf { it.amountMinor })
        // Ticket especial: tiene prioridad y anula cualquier convenio pedido.
        val ticket = choice.specialTicketCode?.let { raw ->
            val code = PublicCode.normalize(raw)
            val t = db.specialTicketDao().getByCode(code) ?: return AppError.NotFound("Ticket especial ${PublicCode.display(code)} desconocido").err()
            SpecialTicketRules.useError(t.issueState(), exitAt)?.let { return AppError.Validation(it).err() }
            t
        }
        // Convenio elegido al entrar: su tarifa ya está congelada en la instantánea; no se cambia por otro.
        if (stay.type == StayType.AGREEMENT && stay.agreementId != null && choice.agreementId != null && choice.agreementId != stay.agreementId) {
            return AppError.Validation("Esta estancia entró con un convenio de cliente exclusivo; no se puede aplicar otro").err()
        }
        val entryAgreement = stay.type == StayType.AGREEMENT && stay.agreementId != null
        val agreement = if (ticket != null || entryAgreement) null else choice.agreementId?.let { id ->
            val a = db.agreementDao().getById(id) ?: return AppError.NotFound("El convenio no existe").err()
            AgreementRules.applyError(AgreementCandidate(a.name, a.active, Validity(a.validFrom, a.validTo), a.vehicleTypeId), stay.vehicleTypeId, exitAt)
                ?.let { return AppError.Validation(it).err() }
            a
        }
        val agreedTariff = agreement?.agreedTariffId?.let { db.tariffDao().getById(it)?.toParams() }
        val overtime = ticket?.overtimeTariffId?.let { db.tariffDao().getById(it)?.toParams() }
        val priced = try {
            PricingResolver.price(
                params, stay.entryAt, exitAt, currency,
                agreement = agreement?.let { AgreementTerms(it.name, it.kind, it.value) },
                agreedTariff = agreedTariff,
                ticket = ticket?.let { SpecialTicketTerms(it.name, it.mode, it.priceMinor, it.maxDurationMinutes) },
                overtimeTariff = overtime,
            )
        } catch (e: InvalidStayTimesException) {
            throw e
        } catch (e: IllegalArgumentException) {
            return AppError.Validation(e.message ?: "Condición de cobro no válida").err()
        }
        val source = if (entryAgreement && ticket == null) priced.copy(source = PricingSource.AGREEMENT) else priced
        return CheckoutQuote(stay, params, exitAt, source, paid, agreement, ticket).ok()
    }

    /** Régimen anterior (ver [voidStay]): anula el pago en el acto. Queda para las pruebas. */
    @VisibleForTesting
    internal suspend fun voidPayment(paymentId: Long, reason: String): AppResult<PaymentEntity> = storageCall("No se pudo anular el pago") {
        db.withTransaction<AppResult<PaymentEntity>> {
            db.operatingError(Permission.VOID_PAYMENT)?.let { return@withTransaction it.err() }
            applyPaymentVoid(paymentId, reason, currentActor(), AuthorizationStatus.REQUIRED_NOT_REQUESTED, null).map { it.first }
        }
    }

    /**
     * Anula un pago con motivo. El registro no se borra: queda VOIDED y el pagado y el saldo
     * de la estancia se recalculan con los pagos vigentes. Llamar dentro de una transacción.
     */
    internal suspend fun applyPaymentVoid(
        paymentId: Long, reason: String, actor: Actor, authorization: AuthorizationStatus, authorizationRequestId: String?,
    ): AppResult<Pair<PaymentEntity, String>> {
        val p = db.paymentDao().getById(paymentId) ?: return AppError.NotFound("El pago no existe").err()
        paymentVoidBlock(p)?.let { return it.err() }
        PaymentVoidRules.voidError(p.status == PaymentStatus.VOIDED, reason)?.let { return AppError.Validation(it).err() }
        val why = reason.trim()
        val now = time.nowMillis()
        val voided = p.copy(status = PaymentStatus.VOIDED, voidedAt = now, voidReason = why)
        db.paymentDao().update(voided)
        val stay = stays.getById(p.stayId)!!
        val valid = db.paymentDao().forStay(stay.id).filter { it.status == PaymentStatus.CONFIRMED }.map { Money(it.amountMinor) }
        val total = stay.totalMinor?.let(::Money)
        val (paid, balance) = if (total != null) PaymentVoidRules.recompute(total, valid) else valid.fold(Money.ZERO, Money::plus) to null
        stays.update(stay.copy(paidMinor = paid.minor, balanceMinor = balance?.minor ?: stay.balanceMinor, updatedAt = now))
        val deviceId = outbox.deviceId()
        val opId = outbox.enqueue(
            SyncOperationType.PAYMENT_VOIDED, SyncEntityType.PAYMENT, p.uuid, stay.uuid,
            OperationPayloads.paymentVoided(p.uuid, stay.uuid, p.amountMinor, now, why, authorizationRequestId), now, deviceId, actor,
            causationOperationId = outbox.entryOperationId(stay.uuid),
            authorization = authorization,
        )
        log(OperationType.PAYMENT_VOIDED, stay.id, p.id, now, "importe=${p.amountMinor};metodo=${p.methodName};motivo=$why" + (authorizationRequestId?.let { ";autorizacion=$it" } ?: ""), deviceId, opId, actor)
        return (voided to opId).ok()
    }

    /**
     * Solo se anula un pago de la caja abierta: así la anulación queda en el reporte de esa
     * caja. Un turno cerrado no recibe cambios, y un pago sin caja no saldría en ningún reporte.
     */
    internal suspend fun paymentVoidBlock(p: PaymentEntity): AppError? {
        val open = db.shiftDao().open()
        if (p.shiftRef == null || p.shiftRef != open?.uuid) {
            val why = if (p.shiftRef == null) "se registró antes de existir las cajas" else "pertenece a un turno ya cerrado"
            return AppError.Conflict("El pago $why. No se puede anular desde la app.")
        }
        return null
    }

    /** Historial de estancias por período, con el turno de ingreso y el de salida. */
    suspend fun history(from: Long, to: Long): AppResult<List<HistoryEntry>> {
        db.permissionError(Permission.VIEW_REPORTS)?.let { return it.err() }
        return storageCall("No se pudo leer el historial") { withShifts(stays.between(from, to)).ok() }
    }

    suspend fun searchAllByPlate(input: String): AppResult<List<HistoryEntry>> {
        db.permissionError(Permission.VIEW_REPORTS)?.let { return it.err() }
        val fragment = Plate.normalize(input)
        return storageCall("No se pudo buscar en el historial") {
            withShifts(if (fragment.isEmpty()) emptyList() else stays.searchAllByPlate(fragment)).ok()
        }
    }

    private suspend fun withShifts(list: List<StayEntity>): List<HistoryEntry> {
        val refs = list.flatMap { listOfNotNull(it.entryShiftRef, it.exitShiftRef) }.distinct()
        val shifts = if (refs.isEmpty()) emptyMap() else db.shiftDao().getByUuids(refs).associateBy { it.uuid }
        return list.map { HistoryEntry(it, it.entryShiftRef?.let(shifts::get), it.exitShiftRef?.let(shifts::get)) }
    }

    private fun checkActive(stay: StayEntity): AppError? = when (stay.status) {
        StayStatus.ACTIVE -> null
        StayStatus.CLOSED -> AppError.Conflict(
            "El ticket ${PublicCode.display(stay.publicCode)} (${stay.plate}) ya fue cerrado. No se registró ningún cobro nuevo."
        )
        StayStatus.VOIDED -> AppError.Conflict("El ticket ${PublicCode.display(stay.publicCode)} fue anulado. No se modificó nada.")
    }

    private suspend fun uniqueCode(): String {
        repeat(20) {
            val code = PublicCode.generate()
            if (stays.getByPublicCode(code) == null) return code
        }
        throw IllegalStateException("No se pudo generar un código único")
    }

    private suspend fun method(id: Long) = db.paymentMethodDao().getById(id)!!

    private suspend fun log(
        type: OperationType, stayId: Long?, paymentId: Long?, at: Long, details: String, deviceId: String, operationId: String?, actor: Actor,
    ) {
        db.operationLogDao().insert(
            OperationLogEntity(
                type = type, stayId = stayId, paymentId = paymentId, at = at, details = details,
                actorUserRef = actor.userRef, shiftRef = actor.shiftRef, deviceId = deviceId, operationId = operationId,
            )
        )
    }
}

/** Datos del convenio tal como estaban al aplicarlo. */
private fun AgreementEntity.snapshot(): String =
    jsonObject { put("name", name); put("kind", kind.name); put("value", value); put("entity", entityName); put("agreedTariffId", agreedTariffId) }
