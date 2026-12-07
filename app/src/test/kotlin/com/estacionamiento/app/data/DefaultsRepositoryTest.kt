package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.DefaultsRepository
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.repository.toParams
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.cliente.Cliente
import com.estacionamiento.domain.model.PaymentMethodKind
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.model.TariffQuickMode
import com.estacionamiento.domain.tariff.ConfirmedDefaults
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Carga de las tarifas y métodos confirmados sobre Room real: idempotente y sin pisar ediciones. */
@RunWith(RobolectricTestRunner::class)
class DefaultsRepositoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "defaults-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var tariffs: TariffRepository
    private lateinit var methods: PaymentMethodRepository
    private lateinit var defaults: DefaultsRepository

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        open()
        TestSession.signInWithOpenShift(db, clock)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private fun open() {
        db = AppDatabase.build(context, dbName)
        tariffs = TariffRepository(db, clock)
        methods = PaymentMethodRepository(db, clock)
        defaults = DefaultsRepository(db, clock, tariffs, methods)
    }

    private fun <T> ok(r: AppResult<T>): T = (r as AppResult.Ok).value

    @Test
    fun loadingTwiceCreatesTheClientTariffsAndTheMethodsOnce() = runTest {
        val first = ok(defaults.loadConfirmed())
        assertTrue(first.ran)
        assertEquals(ConfirmedDefaults.BASES.map { it.name }, first.createdTariffs)
        assertEquals(Cliente.MEDIOS_PAGO.map { it.first }, first.createdMethods)
        assertTrue(defaults.loaded.first())

        val second = ok(defaults.loadConfirmed())
        assertFalse(second.ran)
        assertEquals(ConfirmedDefaults.BASES.size, db.tariffDao().getAll().size)
        assertEquals(Cliente.MEDIOS_PAGO.size, db.paymentMethodDao().getAll().size)

        val byMode = db.tariffDao().getAll().associateBy { it.quickMode }
        assertEquals(Cliente.PRECIO_GENERAL, byMode[TariffQuickMode.GENERAL]!!.unitPriceMinor)
        assertEquals(ConfirmedDefaults.GENERAL.tiers, byMode[TariffQuickMode.GENERAL]!!.toParams().tiers)
        if (Cliente.USA_CAMION) {
            assertEquals(Cliente.PRECIO_CAMION, byMode[TariffQuickMode.TRUCK]!!.unitPriceMinor)
            assertEquals(db.vehicleTypeDao().getByName("Camión")!!.id, byMode[TariffQuickMode.TRUCK]!!.vehicleTypeId)
        } else {
            assertNull(byMode[TariffQuickMode.TRUCK])
        }
        if (Cliente.USA_DIARIO) assertEquals(Cliente.PRECIO_DIARIO, byMode[TariffQuickMode.DAILY]!!.unitPriceMinor)
        else assertNull(byMode[TariffQuickMode.DAILY])
        for ((name, kind) in Cliente.MEDIOS_PAGO) assertEquals(kind, db.paymentMethodDao().getByName(name)!!.kind)
    }

    @Test
    fun adminEditsSurviveAndTheMarkSurvivesARestart() = runTest {
        ok(defaults.loadConfirmed())
        val general = db.tariffDao().getAll().first { it.quickMode == TariffQuickMode.GENERAL }
        ok(tariffs.save(general.id, general.toParams().copy(unitPrice = Money(1000), graceMinutes = 5)))
        db.close()
        open()
        assertFalse(ok(defaults.loadConfirmed()).ran)
        val after = db.tariffDao().getById(general.id)!!
        assertEquals(1000L, after.unitPriceMinor)
        assertEquals(5, after.graceMinutes)
        assertEquals(ConfirmedDefaults.BASES.size, db.tariffDao().getAll().size)
    }

    @Test
    fun existingConfigurationIsNotTouched() = runTest {
        // El medio de efectivo del cliente ya existe, escrito en minúsculas.
        val cashName = Cliente.MEDIOS_PAGO.first { it.second == PaymentMethodKind.CASH }.first
        val cashId = ok(methods.add(cashName.lowercase(), PaymentMethodKind.UNSPECIFIED))
        ok(tariffs.save(null, ConfirmedDefaults.DAILY.copy(name = "Diario de la casa", unitPrice = Money(3500))))
        val r = ok(defaults.loadConfirmed())
        assertEquals(listOfNotNull("General", "Camión".takeIf { Cliente.USA_CAMION }), r.createdTariffs)
        assertEquals(Cliente.MEDIOS_PAGO.map { it.first } - cashName, r.createdMethods)
        assertEquals(if (Cliente.USA_DIARIO) 2 else 1, r.skipped.size)
        // El método existente conserva su nombre y su clase; el diario, su precio.
        val cash = db.paymentMethodDao().getById(cashId)!!
        assertEquals(cashName.lowercase(), cash.name)
        assertEquals(PaymentMethodKind.UNSPECIFIED, cash.kind)
        assertEquals(3500L, db.tariffDao().getAll().single { it.quickMode == TariffQuickMode.DAILY }.unitPriceMinor)
    }

    @Test
    fun employeesCannotLoadAndNothingIsWritten() = runTest {
        TestSession.handOver(db, clock, "a0000000-0000-4000-8000-0000000000a2", "Ana PRUEBA", StaffRole.EMPLOYEE)
        assertTrue(defaults.loadConfirmed() is AppResult.Err)
        assertTrue(db.tariffDao().getAll().isEmpty())
        assertNull(db.settingDao().getValue(ConfirmedDefaults.SEED_MARK_KEY))
    }
}
