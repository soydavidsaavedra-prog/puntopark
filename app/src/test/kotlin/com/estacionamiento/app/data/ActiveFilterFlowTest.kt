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
import com.estacionamiento.app.feature.active.ActiveFilter
import com.estacionamiento.app.feature.active.filterActive
import com.estacionamiento.core.Money
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.pricing.EntryMode
import com.estacionamiento.domain.tariff.ConfirmedDefaults
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Filtros de «Vehículos activos» sobre Room real y sin red: la modalidad sale de la
 * instantánea guardada al entrar, y cobrar desde la lista filtrada sigue igual.
 */
@RunWith(RobolectricTestRunner::class)
class ActiveFilterFlowTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "active-filter-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private val currency = CurrencySpec("CLP", 0)
    private lateinit var db: AppDatabase
    private lateinit var stays: StayRepository
    private var methodId = 0L

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        TestSession.signInWithOpenShift(db, clock)
        stays = StayRepository(db, clock, SyncOutbox(db, clock))
        methodId = ok(PaymentMethodRepository(db, clock).add("Efectivo"))
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private fun <T> ok(r: AppResult<T>): T = (r as AppResult.Ok).value

    private suspend fun enter(plate: String, tariffId: Long, vehicleTypeId: Long? = null, mode: EntryMode = EntryMode.NORMAL) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random(), vehicleTypeId, null, mode) as AppResult.Ok).value as EntryOutcome.Created).stay

    private suspend fun shown(filter: ActiveFilter, query: String = "") =
        filterActive(stays.activeWithOrigin.first(), filter, query).map { it.stay.plate }.sorted()

    @Test
    fun filtersFollowTheSavedModeAndCheckoutStillWorks() = runTest {
        val tariffs = TariffRepository(db, clock)
        val truckType = db.vehicleTypeDao().getByName("Camión")!!.id
        val general = ok(tariffs.save(null, ConfirmedDefaults.GENERAL))
        // Precios fijos de la prueba (no los del cliente, que puede no usar Camión ni Ticket diario).
        val truck = ok(tariffs.save(null, ConfirmedDefaults.TRUCK.copy(vehicleTypeId = truckType, unitPrice = Money(1500), unitMinutes = 30, fractionMinutes = 30)))
        val daily = ok(tariffs.save(null, ConfirmedDefaults.DAILY.copy(unitPrice = Money(4000))))
        // Tarifa sin modalidad, como las creadas a mano antes de la v6: su estancia solo sale en «Todos».
        val vanType = db.vehicleTypeDao().getByName("Camioneta")!!.id
        val legacy = ok(tariffs.save(null, ConfirmedDefaults.TRUCK.copy(name = "Camioneta antigua", vehicleTypeId = vanType, quickMode = null)))

        enter("GENE11", general)
        val truckStay = enter("CAMI11", truck, truckType, EntryMode.TRUCK)
        val dailyStay = enter("DIAR11", daily, mode = EntryMode.DAILY)
        enter("VIEJ11", legacy, vanType)
        val total = db.stayDao().countAll()

        assertEquals(listOf("CAMI11", "DIAR11", "GENE11", "VIEJ11"), shown(ActiveFilter.ALL))
        assertEquals(listOf("CAMI11"), shown(ActiveFilter.TRUCK))
        assertEquals(listOf("DIAR11"), shown(ActiveFilter.DAILY))
        assertEquals(emptyList<String>(), shown(ActiveFilter.DAILY, "CAMI"))
        // Mirar los filtros no cambia nada en Room.
        assertEquals(total, db.stayDao().countAll())
        assertEquals(listOf("CAMI11", "DIAR11", "GENE11", "VIEJ11"), shown(ActiveFilter.ALL))

        // Cobro y salida desde la lista filtrada, con el importe de su propia tarifa.
        now += 45 * 60_000
        val truckQuote = ok(stays.quote(truckStay.id, now, currency))
        assertEquals(3000L, truckQuote.total.minor)
        ok(stays.checkout(CheckoutRequest(truckStay.id, now, truckQuote.total, methodId, null, "k-camion"), false, currency))
        val dailyQuote = ok(stays.quote(dailyStay.id, now, currency))
        assertEquals(4000L, dailyQuote.total.minor)
        ok(stays.checkout(CheckoutRequest(dailyStay.id, now, dailyQuote.total, methodId, null, "k-diario"), false, currency))

        assertEquals(emptyList<String>(), shown(ActiveFilter.TRUCK))
        assertEquals(emptyList<String>(), shown(ActiveFilter.DAILY))
        assertEquals(listOf("GENE11", "VIEJ11"), shown(ActiveFilter.ALL))
        // Las que salieron siguen guardadas, cerradas con su total.
        assertEquals(StayStatus.CLOSED, db.stayDao().getById(truckStay.id)!!.status)
        assertEquals(4000L, db.stayDao().getById(dailyStay.id)!!.totalMinor)
    }
}
