package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.DashboardRepository
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.ReportRepository
import com.estacionamiento.app.data.repository.ShiftRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.model.ShiftStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.tariff.TariffParams
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Cambio de turno sobre Room real: cada caja tiene su propio dinero y su propio reporte;
 * los vehículos que siguen dentro pasan intactos al turno siguiente y su cobro es del turno
 * que procesa la salida. Solo datos sintéticos de PRUEBA, en una base temporal.
 */
@RunWith(RobolectricTestRunner::class)
class ShiftContinuityRoomTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "shift-continuity-test.db"
    private val t0 = 1_700_000_000_000L
    private var now = t0
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox
    private lateinit var stays: StayRepository
    private lateinit var shifts: ShiftRepository
    private var tariffId = 0L
    private var cashId = 0L

    private val ana = "e0000000-0000-4000-8000-0000000000d1"
    private val beto = "e0000000-0000-4000-8000-0000000000d2"
    private val carla = "e0000000-0000-4000-8000-0000000000d3"

    private val hourly = TariffParams(
        tariffId = 0, version = 0, name = "Prueba hora", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(1000), unitMinutes = 60, fractionMinutes = 60,
        graceMinutes = 0, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
    )

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        open()
        TestSession.signIn(db, clock)
        tariffId = (TariffRepository(db, clock).save(null, hourly) as AppResult.Ok).value
        cashId = (PaymentMethodRepository(db, clock).add("Efectivo", PaymentMethodKind.CASH) as AppResult.Ok).value
    }

    private fun open() {
        db = AppDatabase.build(context, dbName)
        outbox = SyncOutbox(db, clock)
        stays = StayRepository(db, clock, outbox)
        shifts = ShiftRepository(db, clock, outbox)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun signIn(id: String, name: String, role: StaffRole = StaffRole.EMPLOYEE) = TestSession.signIn(db, clock, id, name, role)

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random(), null) as AppResult.Ok).value as EntryOutcome.Created).stay

    private suspend fun due(stayId: Long) = (stays.quote(stayId, now) as AppResult.Ok).value.due

    private suspend fun ops(type: SyncOperationType) = db.syncOperationDao().nextPending(1000).filter { it.type == type }

    @Test
    fun aVehicleEnteredInShiftAIsChargedInShiftBWithoutTouchingA() = runTest {
        // 1. Ana abre su caja con 10.000.
        signIn(ana, "Ana PRUEBA")
        val shiftA = (shifts.openShift(Money(10_000)) as AppResult.Ok).value
        // 2. Registra un ingreso que se queda dentro, y cobra otro en su turno.
        val parked = enter("PRB100")
        val quick = enter("PRB101")
        now += 30 * 60_000
        assertTrue(stays.checkout(CheckoutRequest(quick.id, now, Money(1000), cashId, null, Uuids.random()), false, CurrencySpec.CLP) is AppResult.Ok)

        // 3. Ana no cierra su caja: la supervisora la cierra con el vehículo todavía dentro.
        assertTrue(shifts.closeShift(Money(11_000), null) is AppResult.Err)
        signIn(carla, "Carla PRUEBA", StaffRole.SUPERVISOR)
        assertTrue(shifts.closeShift(Money(11_000), null) is AppResult.Ok)
        val closedA = db.shiftDao().getById(shiftA.id)!!
        val frozenA = closedA.closeReport!!
        val stillInside = db.stayDao().getById(parked.id)!!
        assertEquals(StayStatus.ACTIVE, stillInside.status)
        assertEquals(parked.entryAt, stillInside.entryAt)
        assertNull(stillInside.exitAt)
        assertEquals(shiftA.uuid, stillInside.entryShiftRef)
        assertEquals(parked.tariffSnapshot, stillInside.tariffSnapshot)

        // El dueño sube el precio entre turnos: la estancia abierta conserva su tarifa.
        TestSession.signIn(db, clock)
        assertTrue(TariffRepository(db, clock).save(tariffId, hourly.copy(unitPrice = Money(5000))) is AppResult.Ok)

        // 4. Beto inicia sesión: no ve la caja ni el reporte de Ana, y abre la suya.
        now = t0 + 2 * 60 * 60_000
        signIn(beto, "Beto PRUEBA")
        assertTrue(shifts.closed.first().isEmpty())
        assertTrue(shifts.closeReport(shiftA.id) is AppResult.Err)
        assertNull(shifts.view(shiftA.id))
        val shiftB = (shifts.openShift(Money(5_000)) as AppResult.Ok).value
        assertNotEquals(shiftA.uuid, shiftB.uuid)
        assertEquals(beto, shiftB.userRef)
        assertEquals(5_000L, shiftB.openingFloatMinor)
        // Su caja empieza en su propio fondo, sin lo cobrado por Ana.
        val fresh = shifts.view(shiftB.id)!!.summary
        assertEquals(5_000L, fresh.expectedCash.minor)
        val stats = DashboardRepository(db).observe().first()
        assertEquals(0L, stats.collectedInShift.minor)
        assertEquals(0, stats.entriesInShift)
        assertEquals(0, stats.exitsInShift)

        // 5. El vehículo de Ana aparece entre los activos, con su hora de ingreso original.
        assertEquals(1, stats.activeVehicles)
        assertEquals(1, stats.fromEarlierShifts)
        val active = stays.activeWithOrigin.first().single()
        assertEquals(parked.id, active.stay.id)
        assertTrue(active.fromEarlierShift)
        assertEquals(parked.entryAt, active.stay.entryAt)
        assertEquals(2, db.stayDao().countAll()) // ninguna estancia nueva: solo PRB100 y PRB101

        // 6. Beto procesa la salida: 2 h 30 min desde el ingreso original, a 1.000 la hora = 3.000.
        now = t0 + 150 * 60_000
        assertEquals(3_000L, due(parked.id).minor)
        val key = Uuids.random()
        val request = CheckoutRequest(parked.id, now, Money(3_000), cashId, null, key)
        val receipt = (stays.checkout(request, false, CurrencySpec.CLP) as AppResult.Ok).value
        // Un reintento no duplica el pago ni la salida.
        assertTrue((stays.checkout(request, false, CurrencySpec.CLP) as AppResult.Ok).value.replayed)
        assertTrue(stays.checkout(request.copy(idempotencyKey = Uuids.random()), false, CurrencySpec.CLP) is AppResult.Err)

        val exited = db.stayDao().getById(parked.id)!!
        assertEquals(StayStatus.CLOSED, exited.status)
        assertEquals(parked.entryAt, exited.entryAt)
        assertEquals(now, exited.exitAt)
        assertEquals(shiftA.uuid, exited.entryShiftRef)
        assertEquals(shiftB.uuid, exited.exitShiftRef)
        val payments = db.paymentDao().forStay(parked.id)
        assertEquals(1, payments.size)
        assertEquals(shiftB.uuid, payments.single().shiftRef)
        assertEquals(receipt.payment!!.uuid, payments.single().uuid)

        // 7. El reporte de Ana no cambió y no incluye el cobro de Beto.
        TestSession.signIn(db, clock)
        assertEquals(frozenA, db.shiftDao().getById(shiftA.id)!!.closeReport)
        val reportA = (shifts.closeReport(shiftA.id) as AppResult.Ok).value
        assertEquals(1_000L, reportA.totalCollectedMinor)
        assertEquals(11_000L, reportA.expectedCashMinor)
        assertEquals(1, db.paymentDao().forShift(shiftA.uuid).size)

        // 8. El reporte de Beto incluye el cobro y lo concilia con su caja: 5.000 + 3.000.
        signIn(beto, "Beto PRUEBA")
        assertEquals(3_000L, DashboardRepository(db).observe().first().collectedInShift.minor)
        assertEquals(1, DashboardRepository(db).observe().first().exitsInShift)
        signIn(carla, "Carla PRUEBA", StaffRole.SUPERVISOR)
        assertTrue(shifts.closeShift(Money(8_000), null) is AppResult.Ok)
        val reportB = (shifts.closeReport(shiftB.id) as AppResult.Ok).value
        assertEquals(3_000L, reportB.totalCollectedMinor)
        assertEquals(8_000L, reportB.expectedCashMinor)
        assertEquals(0L, reportB.differenceMinor)
        // Beto ve su cierre, no el de Ana.
        signIn(beto, "Beto PRUEBA")
        assertEquals(listOf(shiftB.uuid), shifts.closed.first().map { it.uuid })

        // 9. La estancia se cerró una vez y ya no está entre los activos.
        assertTrue(stays.activeWithOrigin.first().isEmpty())
        assertEquals(1, ops(SyncOperationType.STAY_CLOSED).count { it.stayUuid == parked.uuid })

        // El historial muestra la caja de ingreso y la de salida.
        TestSession.signIn(db, clock)
        val entry = (stays.history(t0, now + 1) as AppResult.Ok).value.single { it.stay.id == parked.id }
        assertEquals("Ana PRUEBA", entry.entryShift!!.openedByName)
        assertEquals("Beto PRUEBA", entry.exitShift!!.openedByName)

        // 10. Tras reiniciar y repetir el cobro, nada se duplica y los vínculos siguen.
        val queued = db.syncOperationDao().countAll()
        db.close(); open()
        signIn(beto, "Beto PRUEBA")
        assertTrue((stays.checkout(request, false, CurrencySpec.CLP) as AppResult.Ok).value.replayed)
        assertEquals(queued, db.syncOperationDao().countAll())
        assertEquals(2, db.stayDao().countAll())
        assertEquals(2, db.paymentDao().countAll())
        val after = db.stayDao().getById(parked.id)!!
        assertEquals(shiftA.uuid, after.entryShiftRef)
        assertEquals(shiftB.uuid, after.exitShiftRef)
        assertEquals(shiftB.uuid, db.paymentDao().forStay(parked.id).single().shiftRef)
        assertEquals(frozenA, db.shiftDao().getById(shiftA.id)!!.closeReport)
        // Cola: un ingreso, un pago y una salida de esa estancia; un cierre por caja. Cada
        // operación lleva el turno que la hizo, y ninguna se repite.
        val entryOp = ops(SyncOperationType.STAY_ENTRY_REGISTERED).single { it.stayUuid == parked.uuid }
        val payOp = ops(SyncOperationType.PAYMENT_REGISTERED).single { it.stayUuid == parked.uuid }
        val closeOp = ops(SyncOperationType.STAY_CLOSED).single { it.stayUuid == parked.uuid }
        assertEquals(shiftA.uuid, entryOp.shiftRef)
        assertEquals(ana, entryOp.actorUserRef)
        assertEquals(shiftB.uuid, payOp.shiftRef)
        assertEquals(shiftB.uuid, closeOp.shiftRef)
        assertEquals(beto, closeOp.actorUserRef)
        assertEquals(listOf(shiftA.uuid, shiftB.uuid), ops(SyncOperationType.SHIFT_CLOSED).map { it.entityUuid })
        val all = db.syncOperationDao().nextPending(1000)
        assertEquals(all.size, all.map { it.operationId }.distinct().size)
        assertEquals(ShiftStatus.CLOSED, db.shiftDao().getById(shiftB.id)!!.status)
    }

    @Test
    fun everyVehicleStillInsideFromEarlierShiftsIsListedAsActive() = runTest {
        signIn(ana, "Ana PRUEBA")
        assertTrue(shifts.openShift(Money(0)) is AppResult.Ok)
        val a1 = enter("PRB201"); val a2 = enter("PRB202")
        now += 10 * 60_000
        signIn(carla, "Carla PRUEBA", StaffRole.SUPERVISOR)
        assertTrue(shifts.closeShift(Money(0), null) is AppResult.Ok)

        now += 60 * 60_000
        signIn(beto, "Beto PRUEBA")
        assertTrue(shifts.openShift(Money(0)) is AppResult.Ok)
        val b1 = enter("PRB203")
        val leaves = enter("PRB204")
        now += 60 * 60_000
        assertTrue(stays.checkout(CheckoutRequest(leaves.id, now, due(leaves.id), cashId, null, Uuids.random()), false, CurrencySpec.CLP) is AppResult.Ok)
        signIn(carla, "Carla PRUEBA", StaffRole.SUPERVISOR)
        assertTrue(shifts.closeShift(Money(1_000), null) is AppResult.Ok)

        now += 60 * 60_000
        signIn(carla, "Carla PRUEBA", StaffRole.SUPERVISOR)
        val shiftC = (shifts.openShift(Money(2_000)) as AppResult.Ok).value
        val c1 = enter("PRB205")

        val active = stays.activeWithOrigin.first()
        assertEquals(setOf(a1.id, a2.id, b1.id, c1.id), active.map { it.stay.id }.toSet())
        assertEquals(setOf(a1.id, a2.id, b1.id), active.filter { it.fromEarlierShift }.map { it.stay.id }.toSet())
        // Cada uno conserva su hora de ingreso; nada se duplicó al cambiar de caja.
        assertEquals(listOf(a1, a2, b1).map { it.entryAt }, listOf(a1, a2, b1).map { db.stayDao().getById(it.id)!!.entryAt })
        assertEquals(5, db.stayDao().countAll())
        val stats = DashboardRepository(db).observe().first()
        assertEquals(4, stats.activeVehicles)
        assertEquals(3, stats.fromEarlierShifts)
        assertEquals(1, stats.entriesInShift)
        assertEquals(0L, stats.collectedInShift.minor)
        assertEquals(2_000L, shifts.view(shiftC.id)!!.summary.expectedCash.minor)
        // La supervisora ve los cierres de Ana y Beto (matriz de permisos).
        assertEquals(2, shifts.closed.first().size)
    }

    @Test
    fun historyAndPeriodReportsStayWithAuthorizedRoles() = runTest {
        signIn(ana, "Ana PRUEBA")
        assertTrue(stays.history(t0, t0 + 1) is AppResult.Err)
        assertTrue(stays.searchAllByPlate("PRB") is AppResult.Err)
        assertTrue(ReportRepository(db, clock).report(t0, t0 + 1) is AppResult.Err)
        assertTrue(ReportRepository(db, clock).latestAudit(10) is AppResult.Err)
        signIn(carla, "Carla PRUEBA", StaffRole.SUPERVISOR)
        assertTrue(stays.history(t0, t0 + 1) is AppResult.Ok)
        assertTrue(ReportRepository(db, clock).report(t0, t0 + 1) is AppResult.Ok)
        assertTrue(ReportRepository(db, clock).latestAudit(10) is AppResult.Ok)
        // Sin caja abierta, el panel no muestra cifras de turno.
        val stats = DashboardRepository(db).observe().first()
        assertEquals(0L, stats.collectedInShift.minor)
    }
}
