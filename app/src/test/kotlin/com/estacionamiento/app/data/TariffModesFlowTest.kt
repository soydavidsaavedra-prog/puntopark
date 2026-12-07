package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.pricing.EntryMode
import com.estacionamiento.domain.tariff.DailyTicket
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Modalidades General, Camión y Ticket diario sobre Room real y sin red, con los
 * precios confirmados: $900 y $1.500 por bloque de 30 min y $4.000 por 24 h.
 */
@RunWith(RobolectricTestRunner::class)
class TariffModesFlowTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "tariff-modes-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private val currency = CurrencySpec("CLP", 0)
    private lateinit var db: AppDatabase
    private lateinit var stays: StayRepository
    private lateinit var tariffs: TariffRepository
    private var generalId = 0L
    private var truckId = 0L
    private var dailyId = 0L
    private var truckTypeId = 0L
    private var methodId = 0L

    private val general = TariffParams(
        tariffId = 0, version = 0, name = "General", mode = TariffMode.PER_BLOCK,
        unitPrice = Money(900), unitMinutes = 30, fractionMinutes = 30,
        graceMinutes = 0, graceMode = GraceMode.ALWAYS_DEDUCTED,
        maxAmount = null, maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP,
        quickMode = TariffQuickMode.GENERAL,
    )
    private val daily = general.copy(name = "Ticket diario", unitPrice = Money(4000), unitMinutes = 1440, fractionMinutes = 1440, quickMode = TariffQuickMode.DAILY)

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        open()
        TestSession.signInWithOpenShift(db, clock)
        truckTypeId = db.vehicleTypeDao().getByName("Camión")!!.id
        generalId = ok(tariffs.save(null, general))
        truckId = ok(tariffs.save(null, general.copy(name = "Camión", unitPrice = Money(1500), vehicleTypeId = truckTypeId, quickMode = TariffQuickMode.TRUCK)))
        dailyId = ok(tariffs.save(null, daily))
        methodId = ok(PaymentMethodRepository(db, clock).add("Efectivo"))
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private fun open() {
        db = AppDatabase.build(context, dbName)
        stays = StayRepository(db, clock, SyncOutbox(db, clock))
        tariffs = TariffRepository(db, clock)
    }

    private fun <T> ok(r: AppResult<T>): T = (r as AppResult.Ok).value

    private suspend fun enter(plate: String, tariffId: Long, mode: EntryMode, vehicleTypeId: Long? = null) =
        stays.registerEntry(plate, tariffId, null, Uuids.random(), vehicleTypeId, null, mode)

    private fun created(r: AppResult<EntryOutcome>) = ((r as AppResult.Ok).value as EntryOutcome.Created).stay

    private suspend fun quoteAt(stayId: Long, minutes: Long, entryAt: Long) = stays.quote(stayId, entryAt + minutes * 60_000, currency)

    @Test
    fun generalAndTruckChargeByBlocksOfCompleteMinutes() = runTest {
        val g = created(enter("GENE11", generalId, EntryMode.NORMAL))
        val t = created(enter("CAMI11", truckId, EntryMode.TRUCK, truckTypeId))
        assertEquals(Money(900), ok(quoteAt(g.id, 30, g.entryAt)).total)
        assertEquals(Money(2700), ok(quoteAt(g.id, 61, g.entryAt)).total)
        assertEquals(Money(4500), ok(quoteAt(t.id, 61, t.entryAt)).total)
        // 30 min y 59 s siguen siendo 30 minutos completos: un bloque.
        assertEquals(Money(900), ok(stays.quote(g.id, g.entryAt + 30 * 60_000 + 59_000, currency)).total)
    }

    @Test
    fun dailyTicketCoversTheFirstTwentyFourHoursAndKeepsItsModeInTheSnapshot() = runTest {
        val stay = created(enter("DIAR11", dailyId, EntryMode.DAILY))
        assertEquals(TariffQuickMode.DAILY, TariffSnapshotCodec.decode(stay.tariffSnapshot).quickMode)
        assertEquals(Money(4000), ok(quoteAt(stay.id, 1, stay.entryAt)).total)
        assertEquals(Money(4000), ok(quoteAt(stay.id, 1440, stay.entryAt)).total)
        assertTrue(db.operationLogDao().forStay(stay.id).single().details.contains("modalidad=DAILY"))
    }

    @Test
    fun dailyTicketBeyondTwentyFourHoursIsNotChargedAndStaysOpen() = runTest {
        val stay = created(enter("DIAR22", dailyId, EntryMode.DAILY))
        val q = quoteAt(stay.id, 1441, stay.entryAt)
        assertTrue(q is AppResult.Err && q.error.message == DailyTicket.EXCESS_PENDING_MESSAGE)
        now = stay.entryAt + 49 * 60 * 60_000L
        val r = stays.checkout(CheckoutRequest(stay.id, now, Money(8000), methodId, null, Uuids.random()), allowPendingBalance = false, currency = currency)
        assertTrue(r is AppResult.Err)
        val after = stays.findByCode(stay.publicCode)!!
        assertEquals(StayStatus.ACTIVE, after.status)
        assertTrue(db.paymentDao().forStay(stay.id).isEmpty())
    }

    @Test
    fun dailyTariffAndDailyModeCannotBeMixed() = runTest {
        assertTrue(enter("MEZC11", generalId, EntryMode.DAILY) is AppResult.Err)
        assertTrue(enter("MEZC22", dailyId, EntryMode.NORMAL) is AppResult.Err)
        assertTrue(db.stayDao().getActiveByPlate("MEZC11").isEmpty())
        assertTrue(db.stayDao().getActiveByPlate("MEZC22").isEmpty())
    }

    @Test
    fun editingATariffDoesNotChangeOpenStays() = runTest {
        val g = created(enter("HIST11", generalId, EntryMode.NORMAL))
        val d = created(enter("HIST22", dailyId, EntryMode.DAILY))
        ok(tariffs.save(generalId, general.copy(unitPrice = Money(1000), graceMinutes = 10)))
        ok(tariffs.save(dailyId, daily.copy(unitPrice = Money(4500))))
        assertEquals(Money(1800), ok(quoteAt(g.id, 60, g.entryAt)).total)
        assertEquals(Money(4000), ok(quoteAt(d.id, 600, d.entryAt)).total)
        // Los ingresos nuevos usan la versión nueva.
        val newer = created(enter("HIST33", dailyId, EntryMode.DAILY))
        assertEquals(Money(4500), ok(quoteAt(newer.id, 600, newer.entryAt)).total)
    }

    @Test
    fun theModeSurvivesARestart() = runTest {
        val stay = created(enter("REIN11", dailyId, EntryMode.DAILY))
        db.close()
        open()
        assertEquals(TariffQuickMode.DAILY, db.tariffDao().getById(dailyId)!!.quickMode)
        val restored = stays.findByCode(stay.publicCode)!!
        assertEquals(StayStatus.ACTIVE, restored.status)
        assertEquals(Money(4000), ok(quoteAt(restored.id, 300, restored.entryAt)).total)
    }

    @Test
    fun aSecondTariffForTheSameModeIsRefused() = runTest {
        assertTrue(tariffs.save(null, daily.copy(name = "Otro diario")) is AppResult.Err)
        assertTrue(tariffs.save(null, general.copy(name = "Otra general")) is AppResult.Err)
        // Sin modalidad se puede crear como antes.
        assertTrue(tariffs.save(null, general.copy(name = "Manual", quickMode = null)) is AppResult.Ok)
        assertNull(db.tariffDao().getAll().first { it.name == "Manual" }.quickMode)
    }
}
