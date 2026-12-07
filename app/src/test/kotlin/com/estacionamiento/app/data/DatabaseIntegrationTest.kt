package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.PaymentEntity
import com.estacionamiento.app.data.db.PaymentMethodEntity
import com.estacionamiento.app.data.db.StayEntity
import com.estacionamiento.app.data.db.TariffEntity
import com.estacionamiento.app.data.db.SettingEntity
import com.estacionamiento.app.data.repository.Branding
import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.app.data.repository.SettingsRepository
import com.estacionamiento.core.AppError
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.PaymentStatus
import com.estacionamiento.domain.model.PrintStatus
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.StayType
import com.estacionamiento.domain.model.TariffMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DatabaseIntegrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "integration-test.db"
    private val time = TimeSource { 1_700_000_000_000L }
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun settingsAndStaysSurviveRestart() = runTest {
        val tariffId = db.tariffDao().insert(tariff())
        val code = PublicCode.generate()
        db.stayDao().insert(stay(code, tariffId))

        // Simula cerrar la app o reiniciar el teléfono: se cierra y reabre el archivo.
        db.close()
        db = AppDatabase.build(context, dbName)

        val settings = SettingsRepository(db, time).settings.first()
        assertEquals(Branding.NAME, settings.parkingName)
        assertEquals("CLP", settings.currency.code)
        val restored = db.stayDao().getByPublicCode(code)
        assertEquals(StayStatus.ACTIVE, restored?.status)
        assertEquals(ENTRY_AT, restored?.entryAt)
        assertEquals(1, db.stayDao().observeActiveCount().first())
    }

    @Test
    fun publicCodeIsUnique() = runTest {
        val tariffId = db.tariffDao().insert(tariff())
        val code = PublicCode.generate()
        db.stayDao().insert(stay(code, tariffId))
        try {
            db.stayDao().insert(stay(code, tariffId, plate = "OTRA1"))
            fail("Se permitió un código público duplicado")
        } catch (expected: SQLiteConstraintException) {
        }
        assertEquals(1, db.stayDao().countAll())
    }

    @Test
    fun paymentIdempotencyKeyIsUnique() = runTest {
        val tariffId = db.tariffDao().insert(tariff())
        val stayId = db.stayDao().insert(stay(PublicCode.generate(), tariffId))
        val methodId = db.paymentMethodDao().insert(PaymentMethodEntity(name = "Metodo A", active = true, sortOrder = 0, createdAt = 0))
        val payment = PaymentEntity(
            stayId = stayId, amountMinor = 500, methodId = methodId, methodName = "Metodo A",
            paidAt = ENTRY_AT + 60_000, reference = null, status = PaymentStatus.CONFIRMED,
            idempotencyKey = "pago-1", createdAt = ENTRY_AT + 60_000,
        )
        db.paymentDao().insert(payment)
        try {
            db.paymentDao().insert(payment)
            fail("Se registró dos veces el mismo pago")
        } catch (expected: SQLiteConstraintException) {
        }
        assertEquals(1, db.paymentDao().countAll())
        assertEquals(500L, db.paymentDao().observeCollectedBetween(ENTRY_AT, ENTRY_AT + 86_400_000).first())
    }

    @Test
    fun stayRequiresExistingTariff() = runTest {
        try {
            db.stayDao().insert(stay(PublicCode.generate(), tariffId = 999))
            fail("Se permitió una estancia con una tarifa inexistente")
        } catch (expected: SQLiteConstraintException) {
        }
    }

    @Test
    fun aNewInstallNeedsNoSetupAndAlwaysUsesClp() = runTest {
        // Pruebas 1 y 2: sin datos guardados ya hay identidad y moneda; no hay nada que configurar.
        val fresh = SettingsRepository(db, time).settings.first()
        assertEquals(Branding.NAME, fresh.parkingName)
        assertEquals(CurrencySpec("CLP", 0), fresh.currency)
        assertEquals("CLP 10.000", fresh.currency.format(Money(10_000)))
        assertFalse(fresh.legacyCurrencyConflict)
        // Las claves que guardaron versiones anteriores no cambian la moneda ni el nombre.
        db.settingDao().upsertAll(
            listOf(
                SettingEntity(ParkingSettings.KEY_PARKING_NAME, "Nombre viejo", 1),
                SettingEntity(ParkingSettings.KEY_CURRENCY_CODE, "CLP", 1),
                SettingEntity(ParkingSettings.KEY_CURRENCY_DECIMALS, "0", 1),
                SettingEntity(ParkingSettings.KEY_SETUP_COMPLETED, "true", 1),
            )
        )
        val legacy = SettingsRepository(db, time).settings.first()
        assertEquals(Branding.NAME, legacy.parkingName)
        assertEquals(CurrencySpec.CLP, legacy.currency)
        assertFalse(legacy.legacyCurrencyConflict)
        // Importes guardados en otra moneda: no se reinterpretan como CLP; la app no opera.
        db.settingDao().upsertAll(listOf(SettingEntity(ParkingSettings.KEY_CURRENCY_DECIMALS, "2", 2)))
        assertTrue(SettingsRepository(db, time).settings.first().legacyCurrencyConflict)
    }

    @Test
    fun onlyTheOwnerChangesOperationSettings() = runTest {
        val repo = SettingsRepository(db, time)
        assertTrue(repo.setAllowPendingBalance(true) is AppResult.Err)
        TestSession.signIn(db, time, "e0000000-0000-4000-8000-0000000000b2", "Empleado PRUEBA", StaffRole.EMPLOYEE)
        assertTrue(repo.setAllowPendingBalance(true) is AppResult.Err)
        TestSession.signIn(db, time)
        assertTrue(repo.setAllowPendingBalance(true) is AppResult.Ok)
        assertTrue(repo.settings.first().allowPendingBalance)
    }

    private fun tariff() = TariffEntity(
        name = "Tarifa de prueba (no real)", mode = TariffMode.PER_MINUTE, unitPriceMinor = 1, unitMinutes = 1,
        fractionMinutes = 1, graceMinutes = 0, graceMode = GraceMode.ALWAYS_DEDUCTED, maxAmountMinor = null,
        maxWindowMinutes = null, roundingStep = 1, rounding = AmountRounding.UP, validFrom = 0, validTo = null,
        active = true, version = 1, createdAt = 0, updatedAt = 0,
    )

    private fun stay(code: String, tariffId: Long, plate: String = "AB1234") = StayEntity(
        publicCode = code, plate = plate, plateRaw = plate, entryAt = ENTRY_AT, exitAt = null,
        type = StayType.NORMAL, status = StayStatus.ACTIVE, tariffId = tariffId, tariffVersion = 1,
        tariffSnapshot = "v=1", agreementId = null, agreementSnapshot = null, specialTicketId = null,
        totalMinor = null, paidMinor = 0, balanceMinor = null, chargeBreakdown = null, notes = null,
        printStatus = PrintStatus.PENDING, createdAt = ENTRY_AT, updatedAt = ENTRY_AT,
    )

    private companion object {
        const val ENTRY_AT = 1_700_000_000_000L
    }
}
