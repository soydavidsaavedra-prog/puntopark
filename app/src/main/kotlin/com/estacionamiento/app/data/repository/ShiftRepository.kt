package com.estacionamiento.app.data.repository

import androidx.room.withTransaction
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.CashMovementEntity
import com.estacionamiento.app.data.db.MovementWithSync
import com.estacionamiento.app.data.db.ShiftEntity
import com.estacionamiento.app.data.sync.Actor
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.core.err
import com.estacionamiento.core.ok
import com.estacionamiento.domain.access.OperatingRules
import com.estacionamiento.domain.access.Operator
import com.estacionamiento.domain.access.Permission
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.cash.CashMove
import com.estacionamiento.domain.cash.MoveState
import com.estacionamiento.domain.cash.MoveStates
import com.estacionamiento.domain.cash.MovementLine
import com.estacionamiento.domain.cash.ShiftCalculator
import com.estacionamiento.domain.cash.ShiftCloseReport
import com.estacionamiento.domain.cash.ShiftPayment
import com.estacionamiento.domain.cash.ShiftReportCodec
import com.estacionamiento.domain.cash.ShiftSummary
import com.estacionamiento.domain.cash.VoidLine
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.OperationType
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.PricingSource
import com.estacionamiento.domain.model.ShiftStatus
import com.estacionamiento.domain.model.SyncEntityType
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.sync.CardCount
import com.estacionamiento.domain.sync.OperationPayloads
import com.estacionamiento.domain.sync.ReviewLookup
import com.estacionamiento.domain.sync.SyncCompatibility
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/** Movimiento de caja con su estado frente a la supervisión (ver [MoveState]). */
data class MovementView(val movement: CashMovementEntity, val state: MoveState)

/** Turno abierto con su cuadratura al momento. */
data class ShiftView(val shift: ShiftEntity, val summary: ShiftSummary, val movements: List<MovementView>)

/**
 * Turnos de caja de este teléfono: apertura con fondo, movimientos con motivo y
 * cierre con arqueo y reporte congelado.
 *
 * - Un solo turno abierto por teléfono; abrir con uno abierto no crea otro.
 * - Abre y opera solo una cuenta verificada (ver [OperatingRules]).
 * - El cierre es condicional (`status = 'OPEN'`): un segundo cierre no modifica nada.
 * - El reporte de cierre se guarda al cerrar: después se lee, nunca se recalcula.
 * - No existe la reapertura de un turno cerrado.
 */
class ShiftRepository(
    private val db: AppDatabase,
    private val time: TimeSource,
    private val outbox: SyncOutbox,
    /** El servidor recibe gastos (ver [SyncCompatibility.acceptsCashExpenses]); las pruebas lo cambian. */
    private val acceptsExpenses: Boolean = SyncCompatibility.acceptsCashExpenses,
    /** Revisiones del servidor de envíos de esta cuenta (`my_operation_reviews`); sin servidor, no hay. */
    private val reviews: suspend (List<String>) -> ReviewLookup = { ReviewLookup.Unavailable("Sin servidor") },
) {
    private val dao = db.shiftDao()

    val open: Flow<ShiftEntity?> = dao.observeOpen()

    /** UUID de quien abrió la caja abierta de este teléfono (para marcarlo en Equipo). */
    fun openUserRef(): Flow<String?> = open.map { it?.userRef }

    /**
     * Cierres anteriores que quien opera puede ver: el empleado solo los suyos; supervisora
     * y dueño, todos. El filtro está aquí, no en la pantalla.
     */
    val closed: Flow<List<ShiftEntity>> = combine(dao.observeClosed(100), db.settingDao().observeAll()) { list, _ ->
        val operator = db.currentOperator()
        list.filter { OperatingRules.canViewClose(operator, it.userRef) }
    }

    /**
     * Cuadratura en vivo de la caja abierta, solo para quien puede operarla. De un turno
     * cerrado no hay cuadratura en vivo: se lee su reporte congelado ([closeReport]).
     */
    suspend fun view(shiftId: Long): ShiftView? {
        val s = dao.getById(shiftId) ?: return null
        if (s.status != ShiftStatus.OPEN || db.operatingError(Permission.OPERATE_SHIFT) != null) return null
        val moves = movementViews(s)
        return ShiftView(s, ShiftCalculator.summarize(Money(s.openingFloatMinor), shiftPayments(s), moves.map { it.toCashMove() }), moves)
    }

    /** Estado de cada movimiento con lo que el teléfono sabe: quién lo registró, el envío y la última revisión. */
    private suspend fun movementViews(s: ShiftEntity): List<MovementView> = dao.movementsWithSync(s.id).map { MovementView(it.movement, stateOf(it)) }

    private fun stateOf(m: MovementWithSync): MoveState = MoveStates.resolve(
        type = m.movement.type,
        registeredByStaff = m.movement.registeredByStaff,
        serverResult = when (m.syncState) {
            SyncState.SYNCED -> "ACCEPTED"
            SyncState.CONFLICT -> "CONFLICT"
            SyncState.REJECTED -> "REJECTED"
            else -> null
        },
        reviewDecision = m.movement.reviewDecision,
        executed = m.movement.executed == true,
    )

    private fun MovementView.toCashMove() = CashMove(movement.type, Money(movement.amountMinor), state)

    /**
     * Trae del servidor la revisión de los retiros y gastos de la caja abierta que quedaron en
     * revisión y la guarda en el teléfono. Sin red o sin sesión no cambia nada: el arqueo sigue
     * con lo último que se supo. Devuelve cuántos movimientos actualizó, o el motivo si no pudo.
     */
    suspend fun refreshReviews(): AppResult<Int> = storageCall("No se pudo actualizar la revisión de los movimientos") {
        val s = dao.open() ?: return@storageCall 0.ok()
        // En revisión o autorizados sin ejecución: los aceptados (del personal) también esperan
        // que el panel confirme la salida.
        val inReview = dao.movementsWithSync(s.id).filter {
            it.operationId != null && stateOf(it).let { st -> st == MoveState.PENDING_REVIEW || st == MoveState.APPROVED_PENDING_EXECUTION } &&
                (it.syncState == SyncState.CONFLICT || it.syncState == SyncState.SYNCED)
        }
        if (inReview.isEmpty()) return@storageCall 0.ok()
        when (val r = reviews(inReview.map { it.operationId!! })) {
            is ReviewLookup.Unavailable -> AppError.Conflict(r.reason).err()
            is ReviewLookup.Found -> {
                var n = 0
                inReview.forEach { m ->
                    val rv = r.byOperation[m.operationId] ?: return@forEach
                    n += dao.saveReview(m.movement.uuid, rv.reviewDecision, rv.reviewNote, rv.executed)
                }
                n.ok()
            }
        }
    }

    private suspend fun shiftPayments(s: ShiftEntity): List<ShiftPayment> = db.paymentDao().forShift(s.uuid).map {
        ShiftPayment(Money(it.payment.amountMinor), it.payment.methodName, it.methodKind, it.payment.status == PaymentStatus.VOIDED)
    }

    private suspend fun summarize(s: ShiftEntity): ShiftSummary =
        ShiftCalculator.summarize(Money(s.openingFloatMinor), shiftPayments(s), movementViews(s).map { it.toCashMove() })

    /** Arma el reporte del turno [s] como quedaría al cerrar ahora con [counted] contado. */
    private suspend fun buildReport(
        s: ShiftEntity, closedAt: Long, closedByName: String, counted: Money, note: String?, countedCard: Money? = null,
    ): ShiftCloseReport {
        val rows = db.paymentDao().forShift(s.uuid)
        val payments = rows.map { ShiftPayment(Money(it.payment.amountMinor), it.payment.methodName, it.methodKind, it.payment.status == PaymentStatus.VOIDED) }
        val movements = movementViews(s)
        val summary = ShiftCalculator.summarize(Money(s.openingFloatMinor), payments, movements.map { it.toCashMove() })
        val voids = rows.filter { it.payment.status == PaymentStatus.VOIDED }.map {
            val p = it.payment
            VoidLine(p.voidedAt, p.methodName, p.amountMinor, p.voidReason, db.stayDao().getById(p.stayId)?.publicCode, p.paidAt, p.uuid)
        }
        val paidStays = rows.filter { it.payment.status != PaymentStatus.VOIDED }.map { it.payment.stayId }.distinct()
            .mapNotNull { db.stayDao().getById(it) }
        val order = db.paymentMethodDao().getAll().sortedBy { it.sortOrder }.map { it.name }
        return ShiftCloseReport.build(
            businessName = Branding.NAME, currency = Branding.CURRENCY, shiftUuid = s.uuid,
            openedAt = s.openedAt, closedAt = closedAt,
            openedByName = s.openedByName?.takeIf { it.isNotBlank() } ?: "Sin nombre registrado",
            closedByName = closedByName, summary = summary, payments = payments,
            movements = movements.map { MovementLine(it.movement.at, it.movement.type, it.movement.amountMinor, it.movement.reason, it.state, it.movement.reviewNote) },
            voids = voids,
            agreementExits = paidStays.count { it.pricingSource == PricingSource.AGREEMENT },
            ticketExits = paidStays.count { it.pricingSource == PricingSource.SPECIAL_TICKET },
            countedCash = counted, note = note, methodOrder = order, countedCard = countedCard,
        )
    }

    /**
     * Resumen previo al cierre (se muestra antes de confirmar). No guarda nada.
     * Sin efectivo contado todavía, usa el esperado para mostrar diferencia 0.
     */
    suspend fun preview(counted: Money?, note: String?, countedCard: Money? = null): AppResult<ShiftCloseReport> = storageCall("No se pudo preparar el cierre") {
        val s = dao.open() ?: return@storageCall AppError.Conflict("No hay un turno abierto").err()
        val operator = db.currentOperator()
        OperatingRules.closeDenial(operator, db.openShiftRef())?.let { return@storageCall AppError.Validation(it).err() }
        val name = (operator as Operator.Member).displayName
        buildReport(s, time.nowMillis(), name, counted ?: summarize(s).expectedCash, note, countedCard).ok()
    }

    suspend fun openShift(openingFloat: Money?): AppResult<ShiftEntity> = storageCall("No se pudo abrir el turno") {
        db.withTransaction<AppResult<ShiftEntity>> {
            val operator = db.currentOperator()
            OperatingRules.openDenial(operator, db.openShiftRef())?.let { return@withTransaction AppError.Validation(it).err() }
            ShiftCalculator.openError(openingFloat, alreadyOpen = false)?.let { return@withTransaction AppError.Validation(it).err() }
            val member = operator as Operator.Member
            val now = time.nowMillis()
            val deviceId = outbox.deviceId()
            val s = ShiftEntity(
                uuid = Uuids.random(), deviceId = deviceId, status = ShiftStatus.OPEN, openedAt = now,
                openingFloatMinor = openingFloat!!.minor, closedAt = null, expectedCashMinor = null,
                declaredCashMinor = null, differenceMinor = null, closeNote = null,
                userRef = member.userId, openedByName = member.displayName,
            )
            val saved = s.copy(id = dao.insert(s))
            val opId = outbox.enqueue(
                SyncOperationType.SHIFT_OPENED, SyncEntityType.SHIFT, saved.uuid, null,
                OperationPayloads.shiftOpened(saved.uuid, now, saved.openingFloatMinor), now, deviceId, Actor(member.userId, saved.uuid),
            )
            db.audit(OperationType.SHIFT_OPENED, now, "turno=${saved.uuid};fondo=${saved.openingFloatMinor};abre=${member.userId}", deviceId, opId, saved.uuid)
            saved.ok()
        }
    }

    suspend fun addMovement(type: CashMovementType, amount: Money?, reason: String): AppResult<Unit> = storageCall("No se pudo registrar el movimiento") {
        db.withTransaction<AppResult<Unit>> {
            db.operatingError(Permission.OPERATE_SHIFT)?.let { return@withTransaction it.err() }
            if (type == CashMovementType.EXPENSE && !acceptsExpenses) {
                return@withTransaction AppError.Validation(EXPENSES_NOT_YET).err()
            }
            val s = dao.open() ?: return@withTransaction AppError.Conflict(OperatingRules.NO_SHIFT).err()
            ShiftCalculator.movementError(type, amount, reason)?.let { return@withTransaction AppError.Validation(it).err() }
            val now = time.nowMillis()
            // Lo que decidirá el servidor (P17): el de supervisora o dueño se acepta; el del empleado queda en revisión.
            val staff = (db.currentOperator() as? Operator.Member)?.role.let { it == StaffRole.SUPERVISOR || it == StaffRole.OWNER }
            val m = CashMovementEntity(
                uuid = Uuids.random(), shiftId = s.id, type = type, amountMinor = amount!!.minor, reason = reason.trim(), at = now,
                registeredByStaff = staff,
            )
            dao.insertMovement(m)
            val deviceId = outbox.deviceId()
            val opId = outbox.enqueue(
                SyncOperationType.CASH_MOVEMENT_REGISTERED, SyncEntityType.CASH_MOVEMENT, m.uuid, null,
                OperationPayloads.cashMovement(m.uuid, s.uuid, type.name, m.amountMinor, m.reason, now), now, deviceId, Actor(db.operatorRef(), s.uuid),
            )
            db.audit(OperationType.CASH_MOVEMENT, now, "turno=${s.uuid};tipo=$type;importe=${m.amountMinor};motivo=${m.reason}", deviceId, opId, s.uuid)
            Unit.ok()
        }
    }

    /**
     * Cierra el turno abierto con el efectivo contado. La diferencia queda registrada tal
     * cual (no se ajusta sola) y exige explicación. Guarda el reporte de cierre congelado.
     * [cardMachine]: total del cierre de la máquina de tarjeta; la pantalla de cierre siempre lo
     * pide (null solo en cierres sin arqueo de tarjeta, como los de versiones anteriores).
     */
    suspend fun closeShift(declaredCash: Money?, note: String?, cardMachine: Money? = null): AppResult<ShiftEntity> = storageCall("No se pudo cerrar el turno") {
        db.withTransaction<AppResult<ShiftEntity>> {
            val s = dao.open() ?: return@withTransaction AppError.Conflict("No hay un turno abierto").err()
            val operator = db.currentOperator()
            OperatingRules.closeDenial(operator, db.openShiftRef())?.let { return@withTransaction AppError.Validation(it).err() }
            val member = operator as Operator.Member
            val summary = summarize(s)
            val error = if (cardMachine != null) ShiftCalculator.closeError(summary, declaredCash, cardMachine, note)
                else ShiftCalculator.closeError(summary, declaredCash, note)
            error?.let { return@withTransaction AppError.Validation(it).err() }
            val now = time.nowMillis()
            val report = buildReport(s, now, member.displayName, declaredCash!!, note, cardMachine)
            val changed = dao.closeIfOpen(
                id = s.id, closedAt = now, expected = report.expectedCashMinor, declared = report.countedCashMinor,
                difference = report.differenceMinor, note = report.note, byRef = member.userId, byName = member.displayName,
                report = ShiftReportCodec.encode(report),
            )
            if (changed != 1) return@withTransaction AppError.Conflict("El turno ya estaba cerrado").err()
            val deviceId = outbox.deviceId()
            val opId = outbox.enqueue(
                SyncOperationType.SHIFT_CLOSED, SyncEntityType.SHIFT, s.uuid, null,
                OperationPayloads.shiftClosed(
                    s.uuid, now, report.expectedCashMinor, report.countedCashMinor, report.differenceMinor, report.note,
                    report.countedCardMinor?.let { CardCount(report.electronicSalesMinor, it) },
                ),
                now, deviceId, Actor(member.userId, s.uuid),
            )
            db.audit(
                OperationType.SHIFT_CLOSED, now,
                "turno=${s.uuid};esperado=${report.expectedCashMinor};contado=${report.countedCashMinor};" +
                    "diferencia=${report.differenceMinor};recaudado=${report.totalCollectedMinor};cierra=${member.userId}" +
                    (report.countedCardMinor?.let { ";tarjeta_sistema=${report.electronicSalesMinor};tarjeta_maquina=$it" } ?: ""),
                deviceId, opId, s.uuid,
            )
            dao.getById(s.id)!!.ok()
        }
    }

    /**
     * Reporte guardado de un turno cerrado, si quien consulta puede verlo. Nunca se arma
     * un reporte definitivo de un turno abierto o inexistente.
     */
    suspend fun closeReport(shiftId: Long): AppResult<ShiftCloseReport> = storageCall("No se pudo leer el reporte de cierre") {
        val s = dao.getById(shiftId) ?: return@storageCall AppError.NotFound("El turno no existe").err()
        if (s.status != ShiftStatus.CLOSED) return@storageCall AppError.Conflict("El turno sigue abierto: el reporte existe solo después del cierre.").err()
        if (!OperatingRules.canViewClose(db.currentOperator(), s.userRef)) {
            return@storageCall AppError.Validation("Tu rol solo permite ver tus propios cierres.").err()
        }
        val stored = s.closeReport ?: return@storageCall AppError.NotFound(
            "Este turno se cerró antes de que existieran los reportes de cierre: no tiene reporte guardado."
        ).err()
        ShiftReportCodec.decode(stored).ok()
    }
}

/** Por qué esta versión aún no registra gastos. */
const val EXPENSES_NOT_YET = "Esta versión no registra gastos: el servidor aún no los recibe"
