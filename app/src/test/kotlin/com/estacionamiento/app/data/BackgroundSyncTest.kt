package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.BackgroundSync
import com.estacionamiento.app.data.sync.RoomOutboxStore
import com.estacionamiento.app.data.sync.SyncController
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.app.data.sync.SyncSettings
import com.estacionamiento.app.data.sync.WorkManagerBackgroundSync
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.sync.SyncReport
import com.estacionamiento.domain.sync.SyncTransport
import com.estacionamiento.domain.tariff.TariffParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** Envío con la app cerrada (WorkManager): mismo motor, mismo candado y solo con el envío activado. */
@RunWith(RobolectricTestRunner::class)
class BackgroundSyncTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "background-sync-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var settings: SyncSettings
    private lateinit var stays: StayRepository
    private lateinit var outbox: SyncOutbox
    private var tariffId = 0L

    private class FakeTransport : SyncTransport {
        var failWith: Exception? = null
        var slowMillis = 1_000L
        @Volatile var calls = 0
        val batches = mutableListOf<List<String>>()
        override suspend fun hasSession() = true
        override suspend fun registerDevice(deviceId: String) = Unit
        override suspend fun ingest(deviceId: String, batchJson: String): String {
            // Una respuesta lenta: deja tiempo a que llegue otra pasada en paralelo.
            calls++
            delay(slowMillis)
            failWith?.let { throw it }
            val ids = Regex("\"operationId\":\"([^\"]+)\"").findAll(batchJson).map { it.groupValues[1] }.toList()
            batches += ids
            return ids.joinToString(",", "[", "]") { """{"operationId":"$it","status":"ACCEPTED","note":null}""" }
        }
    }

    private class CountingBackground : BackgroundSync {
        var scheduled = 0
        var cancelled = 0
        override fun schedule() { scheduled++ }
        override fun cancel() { cancelled++ }
    }

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        TestSession.signInWithOpenShift(db, clock)
        outbox = SyncOutbox(db, clock)
        settings = SyncSettings(db, clock)
        stays = StayRepository(db, clock, outbox)
        tariffId = (TariffRepository(db, clock).save(
            null,
            TariffParams(0, 0, "Prueba", TariffMode.PER_MINUTE, Money(10), 1, 1, 0, GraceMode.ALWAYS_DEDUCTED, null, null, 1, AmountRounding.UP),
        ) as AppResult.Ok).value
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private fun controller(
        scope: CoroutineScope,
        transport: SyncTransport?,
        background: BackgroundSync = BackgroundSync.NONE,
        alwaysOn: Boolean = false,
    ) = SyncController(
        scope = scope,
        settings = settings,
        store = RoomOutboxStore(db, outbox, settings),
        unsentCount = outbox.unsentCount,
        isConfigured = transport != null,
        transportFactory = { transport },
        background = background,
        mainDispatcher = Dispatchers.Unconfined,
        alwaysOn = alwaysOn,
    )

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random()) as AppResult.Ok).value as EntryOutcome.Created).stay

    @Test
    fun turningSendingOnAndOffSchedulesAndCancelsTheBackgroundWork() = runTest {
        val background = CountingBackground()
        val c = controller(backgroundScope, transport = null, background = background)
        c.setEnabled(true)
        assertEquals(1, background.scheduled)
        c.setEnabled(false)
        assertEquals(1, background.cancelled)
        // Al abrir la app con el envío apagado no se programa nada.
        c.applySetting()
        assertEquals(1, background.scheduled)
    }

    @Test
    fun mandatorySendingTurnsItselfOnAndCannotBeTurnedOff() = runTest {
        val background = CountingBackground()
        val c = controller(backgroundScope, FakeTransport(), background, alwaysOn = true)
        c.applySetting()
        assertTrue(settings.isEnabled())
        assertEquals(0L, settings.baselineSeq())
        c.setEnabled(false)
        assertTrue(settings.isEnabled())
        assertEquals(0, background.cancelled)
    }

    @Test
    fun mandatoryBackgroundPassSendsEverythingEvenIfNeverTurnedOn() = runTest {
        enter("FOND12")
        val t = FakeTransport()
        assertNotNull(controller(backgroundScope, t, alwaysOn = true).runBackgroundPass())
        assertTrue(settings.isEnabled())
        // Lo registrado antes de activar también sale (p. ej. una caja abierta en la versión anterior).
        assertTrue(t.batches.flatten().isNotEmpty())
    }

    @Test
    fun backgroundPassDoesNothingWhileSendingIsOff() = runTest {
        enter("FOND10")
        val t = FakeTransport()
        assertNull(controller(backgroundScope, t).runBackgroundPass())
        assertTrue(t.batches.isEmpty())
        assertNull(controller(backgroundScope, transport = null).runBackgroundPass())
    }

    @Test
    fun backgroundPassSendsOnceAndSavesTheResult() = runTest {
        settings.enable()
        val stay = enter("FOND11")
        val t = FakeTransport()
        val c = controller(backgroundScope, t)
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 1), c.runBackgroundPass())
        assertEquals(SyncState.SYNCED, db.syncOperationDao().forStay(stay.uuid).single().state)
        assertEquals(SyncReport.Outcome.DONE, settings.lastSync.first()!!.outcome)
        // Otra pasada no vuelve a enviar lo ya confirmado.
        assertEquals(SyncReport(SyncReport.Outcome.DONE), c.runBackgroundPass())
        assertEquals(1, t.batches.size)
    }

    @Test
    fun twoPassesAtOnceNeverSendTheSameOperationTwice() = runTest {
        settings.enable()
        enter("FOND12")
        enter("FOND13")
        val t = FakeTransport()
        val c = controller(backgroundScope, t)
        val reports = listOf(async { c.runBackgroundPass() }, async { c.runBackgroundPass() }).awaitAll()
        assertEquals(listOf(2, 0), reports.map { it!!.synced }.sortedDescending())
        assertEquals(1, t.batches.size)
        assertEquals(2, t.batches.single().size)
    }

    @Test
    fun aNetworkFailureAsksTheSystemToRetryAndLosesNothing() = runTest {
        settings.enable()
        val stay = enter("FOND14")
        val t = FakeTransport().apply { failWith = IOException("timeout") }
        val c = controller(backgroundScope, t)
        assertEquals(SyncReport.Outcome.RETRY_LATER, c.runBackgroundPass()!!.outcome)
        assertEquals(SyncState.PENDING, db.syncOperationDao().forStay(stay.uuid).single().state)
        t.failWith = null
        assertEquals(1, c.runBackgroundPass()!!.synced)
    }

    @Test
    fun changingTheSessionCutsASlowPassInsteadOfWaitingAndLosesNothing() = runTest {
        settings.enable()
        val stay = enter("FOND15")
        // Mala señal: el servidor tarda mucho en responder.
        val t = FakeTransport().apply { slowMillis = 60_000 }
        val c = controller(backgroundScope, t)
        val pass = async { c.runBackgroundPass() }
        // Hasta que la pasada esté esperando al servidor (Room corre en sus propios hilos).
        while (t.calls == 0) { Thread.sleep(5); delay(10) }
        val before = testScheduler.currentTime
        c.exclusive { }
        // Quien desbloquea con su PIN no espera el minuto de la pasada.
        assertTrue(testScheduler.currentTime - before < 1_000)
        val report = pass.await()!!
        assertEquals(SyncReport.Outcome.RETRY_LATER, report.outcome)
        assertEquals(SyncController.INTERRUPTED, report.error)
        // La siguiente pasada retoma lo que quedó a medio enviar, una sola vez.
        t.slowMillis = 1_000
        assertEquals(1, c.runBackgroundPass()!!.synced)
        assertEquals(SyncState.SYNCED, db.syncOperationDao().forStay(stay.uuid).single().state)
        assertEquals(1, t.batches.size)
    }

    @Test
    fun theWorkRunsEvery15MinutesAndOnlyWithNetwork() {
        val spec = WorkManagerBackgroundSync.request().workSpec
        assertEquals(PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS, spec.intervalDuration)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
    }
}
