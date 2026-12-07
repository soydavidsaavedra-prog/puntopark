package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.db.SettingEntity
import com.estacionamiento.app.data.repository.OperatorRepository
import com.estacionamiento.app.data.repository.ParkingSettings
import com.estacionamiento.app.data.repository.SettingsRepository
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.TimeSource
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.model.OperationType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Estado de la configuración inicial guardado en Room real (tabla de ajustes, sin red). */
@RunWith(RobolectricTestRunner::class)
class SetupStateRoomTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "setup-state-test.db"
    private val clock = TimeSource { 1_700_000_000_000L }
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
    fun freshPhoneIsPendingAndFinishingSurvivesRestart() = runTest {
        TestSession.signIn(db, clock, role = StaffRole.EMPLOYEE)
        val repo = SettingsRepository(db, clock)
        assertTrue(repo.settings.first().setupPending)
        assertTrue(repo.setPrinterAddress("00:11:22:33:44:55", "MPT-II") is AppResult.Ok)

        assertTrue(repo.markSetupDone() is AppResult.Ok)
        assertFalse(repo.settings.first().setupPending)

        // Cerrar y reabrir la app: sigue terminada y la impresora elegida no cambia.
        db.close()
        db = AppDatabase.build(context, dbName)
        val after = SettingsRepository(db, clock).settings.first()
        assertFalse(after.setupPending)
        assertEquals(ParkingSettings.SETUP_VERSION, after.setupVersion)
        assertEquals("00:11:22:33:44:55", after.printerAddress)
        val log = db.operationLogDao().latest(10)
        assertTrue(log.any { it.type == OperationType.SETTINGS_CHANGED && it.details == "configuracion_inicial=v1" })
    }

    @Test
    fun leavingWithoutFinishingKeepsItPending() = runTest {
        TestSession.signIn(db, clock)
        val repo = SettingsRepository(db, clock)
        // Elegir impresora no es terminar la guía.
        assertTrue(repo.setPrinterAddress("00:11:22:33:44:55", "MPT-II") is AppResult.Ok)
        db.close()
        db = AppDatabase.build(context, dbName)
        assertTrue(SettingsRepository(db, clock).settings.first().setupPending)
    }

    @Test
    fun legacyCompletedKeyIsIgnored() = runTest {
        db.settingDao().upsertAll(listOf(SettingEntity(ParkingSettings.KEY_SETUP_COMPLETED, "true", clock.nowMillis())))
        assertTrue(SettingsRepository(db, clock).settings.first().setupPending)
    }

    @Test
    fun withoutSessionItCannotBeMarkedDone() = runTest {
        val repo = SettingsRepository(db, clock)
        assertTrue(repo.markSetupDone() is AppResult.Err)
        assertTrue(repo.settings.first().setupPending)
    }

    @Test
    fun anonymousSessionCannotMarkItDone() = runTest {
        TestSession.signIn(db, clock)
        OperatorRepository(db, clock).clear("prueba")
        val repo = SettingsRepository(db, clock)
        assertTrue(repo.markSetupDone() is AppResult.Err)
        assertTrue(repo.settings.first().setupPending)
    }
}
