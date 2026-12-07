package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.EXPENSES_NOT_YET
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.cash.MoveState
import com.estacionamiento.domain.model.CashMovementType
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.sync.OperationReview
import com.estacionamiento.domain.sync.ReviewLookup
import com.estacionamiento.domain.sync.ServerResponse
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Gastos separados de los retiros, sobre Room real con datos de PRUEBA, y la lista de envíos con problemas. */
@RunWith(RobolectricTestRunner::class)
class ExpensesRoomTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "expenses-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox

    private val employee = "e0000000-0000-4000-8000-0000000000e1"
    private val supervisor = "e0000000-0000-4000-8000-0000000000e2"

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        outbox = SyncOutbox(db, clock)
        TestSession.signIn(db, clock)
        PaymentMethodRepository(db, clock).add("Efectivo", PaymentMethodKind.CASH)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun asEmployee() = TestSession.signIn(db, clock, employee, "Empleado PRUEBA", StaffRole.EMPLOYEE)
    private suspend fun asSupervisor() = TestSession.signIn(db, clock, supervisor, "Supervisora PRUEBA", StaffRole.SUPERVISOR)

    private suspend fun cashOps() = db.syncOperationDao().nextPending(1000).filter { it.type == SyncOperationType.CASH_MOVEMENT_REGISTERED }

    @Test
    fun whileTheServerDoesNotAcceptExpensesNoneIsRecordedOrQueued() = runTest {
        val shifts = ShiftRepository(db, clock, outbox, acceptsExpenses = false)
        asEmployee()
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)
        val r = shifts.addMovement(CashMovementType.EXPENSE, Money(500), "Aseo PRUEBA")
        assertEquals(EXPENSES_NOT_YET, ((r as AppResult.Err).error as AppError.Validation).message)
        assertTrue(cashOps().isEmpty())
        // Los retiros siguen como hoy.
        assertTrue(shifts.addMovement(CashMovementType.WITHDRAWAL, Money(500), "Banco PRUEBA") is AppResult.Ok)
        assertEquals(1, cashOps().size)
    }

    @Test
    fun anEmployeeWithdrawalOrExpenseStaysApartFromConfirmedCashUntilApprovedAndExecuted() = runTest {
        // Reglas del dueño del 28-10-2026: lo pendiente o rechazado no altera el efectivo confirmado.
        var answer: ReviewLookup = ReviewLookup.Unavailable("Sin red")
        val asked = mutableListOf<List<String>>()
        val shifts = ShiftRepository(db, clock, outbox, acceptsExpenses = true, reviews = { ids -> asked += ids; answer })
        asEmployee()
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)
        val shiftId = db.shiftDao().open()!!.id
        assertTrue(shifts.addMovement(CashMovementType.WITHDRAWAL, Money(1_000), "Banco PRUEBA") is AppResult.Ok)
        assertTrue(shifts.addMovement(CashMovementType.EXPENSE, Money(400), "Aseo PRUEBA") is AppResult.Ok)
        assertTrue(shifts.addMovement(CashMovementType.EXPENSE, Money(-1), "Negativo PRUEBA") is AppResult.Err)

        // Viaja como movimiento de caja de tipo EXPENSE, igual que los demás movimientos.
        val ops = cashOps()
        assertEquals(2, ops.size)
        assertTrue(ops[1].payload.contains("\"type\":\"EXPENSE\""))
        assertTrue(ops[0].payload.contains("\"type\":\"WITHDRAWAL\""))

        // Sin conexión: el retiro y el gasto del empleado quedan en revisión, aparte.
        // (La caja abierta la ve quien la abrió: el empleado.)
        val offline = shifts.view(shiftId)!!
        assertEquals(listOf(MoveState.PENDING_REVIEW, MoveState.PENDING_REVIEW), offline.movements.map { it.state })
        assertEquals(10_000L, offline.summary.expectedCash.minor)
        assertEquals(1_400L, offline.summary.pendingReview.minor)
        // Aún sin respuesta del servidor: no hay nada que consultar y no cambia nada.
        assertEquals(0, (shifts.refreshReviews() as AppResult.Ok).value)
        assertTrue(asked.isEmpty())

        // El servidor los deja en CONFLICT; luego aprueba el retiro (sin ejecutar) y rechaza el gasto.
        ops.forEach {
            outbox.beginAttempt(it.operationId)
            outbox.applyResponse(it.operationId, ServerResponse.Conflict(it.operationId, "retiro_sin_permiso"))
        }
        answer = ReviewLookup.Found(
            mapOf(
                ops[0].operationId to OperationReview(ops[0].operationId, "CONFLICT", "retiro_sin_permiso", null, "OPEN", "APPROVED", "Para depósito", executed = false),
                ops[1].operationId to OperationReview(ops[1].operationId, "CONFLICT", "gasto_sin_permiso", null, "OPEN", "REJECTED", "Sin boleta"),
            ),
        )
        assertEquals(2, (shifts.refreshReviews() as AppResult.Ok).value)
        assertEquals(listOf(ops.map { it.operationId }), asked)
        val reviewed = shifts.view(shiftId)!!
        assertEquals(listOf(MoveState.APPROVED_PENDING_EXECUTION, MoveState.REJECTED), reviewed.movements.map { it.state })
        // Aprobar no ejecuta: el efectivo confirmado no cambia.
        assertEquals(10_000L, reviewed.summary.expectedCash.minor)
        assertEquals(1_000L, reviewed.summary.approvedPendingExecution.minor)
        // El rechazado se conserva con importe y motivo, sin descuento.
        assertEquals(400L, reviewed.summary.rejected.minor)
        assertEquals("Sin boleta", reviewed.movements[1].movement.reviewNote)
        assertEquals(400L, reviewed.movements[1].movement.amountMinor)

        // Se confirma la ejecución del retiro: recién ahí resta del efectivo.
        answer = ReviewLookup.Found(
            mapOf(ops[0].operationId to OperationReview(ops[0].operationId, "CONFLICT", "retiro_sin_permiso", null, "RESOLVED", "APPROVED", "Para depósito", executed = true)),
        )
        shifts.refreshReviews()
        val executed = shifts.view(shiftId)!!
        assertEquals(MoveState.CONFIRMED, executed.movements[0].state)
        assertEquals(9_000L, executed.summary.expectedCash.minor)
        assertEquals(1_000L, executed.summary.withdrawals.minor)
        assertEquals(0L, executed.summary.expenses.minor)

        // Cierre: contado 8.600 (salió todo lo registrado). La diferencia es contra lo confirmado y
        // pide nota; el reporte muestra lo no aprobado aparte y que no explica nada más.
        // Cierra la supervisora, como en el resto de las pruebas de cierre.
        asSupervisor()
        assertTrue(shifts.closeShift(Money(8_600), null) is AppResult.Err)
        assertTrue(shifts.closeShift(Money(8_600), "Gasto no aprobado: se conversa") is AppResult.Ok)
        val report = (shifts.closeReport(shiftId) as AppResult.Ok).value
        assertEquals(9_000L, report.expectedCashMinor)
        assertEquals(-400L, report.differenceMinor)
        assertEquals(400L, report.rejectedMinor)
        assertEquals(0L, report.unexplainedDifferenceMinor)
        assertEquals(listOf(MoveState.CONFIRMED, MoveState.REJECTED), report.movements.map { it.state })
        assertEquals("Sin boleta", report.movements[1].reviewNote)
    }

    @Test
    fun aSupervisorWithdrawalAlsoWaitsForItsExecution() = runTest {
        // Registrarlo la supervisora lo autoriza, pero no demuestra que el dinero salió.
        var answer: ReviewLookup = ReviewLookup.Unavailable("Sin red")
        val shifts = ShiftRepository(db, clock, outbox, acceptsExpenses = true, reviews = { answer })
        asSupervisor()
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)
        assertTrue(shifts.addMovement(CashMovementType.WITHDRAWAL, Money(1_000), "Banco PRUEBA") is AppResult.Ok)
        val shiftId = db.shiftDao().open()!!.id
        val v = shifts.view(shiftId)!!
        assertEquals(MoveState.APPROVED_PENDING_EXECUTION, v.movements.single().state)
        assertEquals(10_000L, v.summary.expectedCash.minor)
        assertEquals(1_000L, v.summary.approvedPendingExecution.minor)

        // El servidor lo acepta y el panel confirma la ejecución: recién ahí resta.
        val op = cashOps().single()
        outbox.beginAttempt(op.operationId)
        outbox.applyResponse(op.operationId, ServerResponse.Accepted(op.operationId, null))
        assertEquals(MoveState.APPROVED_PENDING_EXECUTION, shifts.view(shiftId)!!.movements.single().state)
        answer = ReviewLookup.Found(
            mapOf(op.operationId to OperationReview(op.operationId, "ACCEPTED", null, null, null, null, null, executed = true)),
        )
        assertEquals(1, (shifts.refreshReviews() as AppResult.Ok).value)
        val done = shifts.view(shiftId)!!
        assertEquals(MoveState.CONFIRMED, done.movements.single().state)
        assertEquals(9_000L, done.summary.expectedCash.minor)
        assertTrue(done.summary.unconfirmedOut.isZero)
    }

    @Test
    fun conflictsAndRejectionsAreListedWithTheServerReason() = runTest {
        val shifts = ShiftRepository(db, clock, outbox, acceptsExpenses = false)
        asEmployee()
        assertTrue(shifts.openShift(Money(10_000)) is AppResult.Ok)
        assertTrue(shifts.addMovement(CashMovementType.WITHDRAWAL, Money(500), "Banco PRUEBA") is AppResult.Ok)
        val ops = db.syncOperationDao().nextPending(1000)
        val opened = ops.first { it.type == SyncOperationType.SHIFT_OPENED }
        val withdrawal = ops.first { it.type == SyncOperationType.CASH_MOVEMENT_REGISTERED }
        assertTrue(db.syncOperationDao().observeProblems(20).first().isEmpty())

        outbox.beginAttempt(opened.operationId)
        outbox.applyResponse(opened.operationId, ServerResponse.Accepted(opened.operationId, null))
        outbox.beginAttempt(withdrawal.operationId)
        outbox.applyResponse(withdrawal.operationId, ServerResponse.Conflict(withdrawal.operationId, "retiro_sin_permiso"))

        val problems = db.syncOperationDao().observeProblems(20).first()
        assertEquals(listOf(withdrawal.operationId), problems.map { it.operationId })
        assertEquals(SyncState.CONFLICT, problems.single().state)
        assertEquals("retiro_sin_permiso", problems.single().serverNote)
    }
}
