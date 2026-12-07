package com.estacionamiento.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.app.data.sync.LastSync
import com.estacionamiento.app.data.sync.RoomOutboxStore
import com.estacionamiento.app.data.sync.SyncOutbox
import com.estacionamiento.app.data.sync.SyncSettings
import com.estacionamiento.app.data.sync.toWire
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.access.StaffRole
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.sync.SyncCounts
import com.estacionamiento.domain.sync.SyncEngine
import com.estacionamiento.domain.sync.SyncReport
import com.estacionamiento.domain.sync.SyncTransport
import com.estacionamiento.domain.sync.SyncWire
import com.estacionamiento.domain.tariff.TariffParams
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
import java.io.IOException

/** Envío de la cola de Room con el motor y un servidor simulado (sin red). */
@RunWith(RobolectricTestRunner::class)
class RoomSyncTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "room-sync-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox
    private lateinit var settings: SyncSettings
    private lateinit var store: RoomOutboxStore
    private lateinit var stays: StayRepository
    private var tariffId = 0L
    private var methodId = 0L

    /** Servidor simulado: guarda los lotes y responde con [status] a cada operación. */
    private class FakeTransport : SyncTransport {
        var status = "ACCEPTED"
        var statusOf: (operationId: String) -> String = { status }
        var failWith: Exception? = null
        val registered = mutableListOf<String>()
        val batches = mutableListOf<List<String>>()
        val rawBatches = mutableListOf<String>()
        override suspend fun hasSession() = true
        override suspend fun registerDevice(deviceId: String) { registered += deviceId }
        override suspend fun ingest(deviceId: String, batchJson: String): String {
            rawBatches += batchJson
            val ids = Regex("\"operationId\":\"([^\"]+)\"").findAll(batchJson).map { it.groupValues[1] }.toList()
            batches += ids
            failWith?.let { throw it }
            return ids.joinToString(",", "[", "]") { """{"operationId":"$it","status":"${statusOf(it)}","note":null}""" }
        }
    }

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        open()
        TestSession.signInWithOpenShift(db, clock)
        tariffId = (TariffRepository(db, clock).save(
            null,
            TariffParams(0, 0, "Prueba", TariffMode.PER_MINUTE, Money(10), 1, 1, 0, GraceMode.ALWAYS_DEDUCTED, null, null, 1, AmountRounding.UP),
        ) as AppResult.Ok).value
        methodId = (PaymentMethodRepository(db, clock).add("Metodo A") as AppResult.Ok).value
    }

    private fun open() {
        db = AppDatabase.build(context, dbName)
        outbox = SyncOutbox(db, clock)
        settings = SyncSettings(db, clock)
        store = RoomOutboxStore(db, outbox, settings)
        stays = StayRepository(db, clock, outbox)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random()) as AppResult.Ok).value as EntryOutcome.Created).stay

    private suspend fun pass(t: FakeTransport) = SyncEngine(store, t).runOnce()

    @Test
    fun nothingIsSentUntilEnabled() = runTest {
        enter("ZZZZ10")
        val t = FakeTransport()
        assertFalse(settings.isEnabled())
        assertEquals(SyncReport(SyncReport.Outcome.DONE), pass(t))
        assertTrue(t.batches.isEmpty())
        assertEquals(SyncCounts(pending = 1, synced = 0, conflicts = 0, rejected = 0, excluded = 0), settings.counts.first())
    }

    @Test
    fun operationsBeforeActivationAreNeverSent() = runTest {
        val old = enter("ZZZZ10")
        settings.enable()
        val fresh = enter("ZZZZ11")
        val t = FakeTransport()
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 1), pass(t))
        assertEquals(listOf(db.syncOperationDao().forStay(fresh.uuid).single().operationId), t.batches.single())
        assertEquals(SyncState.PENDING, db.syncOperationDao().forStay(old.uuid).single().state)
        assertEquals(SyncCounts(pending = 0, synced = 1, conflicts = 0, rejected = 0, excluded = 1), settings.counts.first())

        // Desactivar y volver a activar no mueve la línea base.
        settings.disable()
        settings.enable()
        assertEquals(SyncReport(SyncReport.Outcome.DONE), pass(t))
        assertEquals(1, t.batches.size)
    }

    @Test
    fun entryPaymentAndExitTravelInOrderWithTheirStoredContent() = runTest {
        settings.enable()
        val stay = enter("ZZZZ12")
        now += 30 * 60_000
        stays.checkout(CheckoutRequest(stay.id, now, Money(300), methodId, null, "cobro-1"), false, CurrencySpec.CLP)
        val ops = db.syncOperationDao().forStay(stay.uuid)
        val t = FakeTransport()

        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 3), pass(t))
        assertEquals(listOf(outbox.deviceId()), t.registered)
        assertEquals(ops.map { it.operationId }, t.batches.single())
        // Viaja exactamente lo guardado en Room, payload incluido.
        assertEquals(SyncWire.encodeBatch(ops.map { it.toWire() }), t.rawBatches.single())
        assertTrue(db.syncOperationDao().forStay(stay.uuid).all { it.state == SyncState.SYNCED && it.acknowledgedAt == now })
        // Enviar no cambia la estancia.
        assertEquals(stay.plate, db.stayDao().getById(stay.id)!!.plate)
    }

    @Test
    fun outageAndRestartLoseNothingAndResendUsesSameIds() = runTest {
        settings.enable()
        enter("ZZZZ13")
        enter("ZZZZ14")
        val t = FakeTransport().apply { failWith = IOException("timeout") }
        assertEquals(SyncReport.Outcome.RETRY_LATER, pass(t).outcome)
        val firstIds = t.batches.single()

        db.close() // la app se cierra
        open()

        t.failWith = null
        t.status = "DUPLICATE" // el servidor ya las tenía
        assertEquals(SyncReport(SyncReport.Outcome.DONE, synced = 2), pass(t))
        assertEquals(firstIds, t.batches[1])
        assertEquals("El teléfono se registra una sola vez", 1, t.registered.size)
        assertEquals(SyncCounts(pending = 0, synced = 2, conflicts = 0, rejected = 0, excluded = 0), settings.counts.first())
    }

    @Test
    fun aDeferredOperationDoesNotHoldBackTheNextOnes() = runTest {
        settings.enable()
        val first = db.syncOperationDao().forStay(enter("ZZZZ16").uuid).single().operationId
        val second = db.syncOperationDao().forStay(enter("ZZZZ17").uuid).single().operationId
        val t = FakeTransport().apply { statusOf = { if (it == first) "DEFERRED" else "ACCEPTED" } }
        // Lotes de uno: la segunda sale aunque la primera quede en espera, y ninguna se repite.
        val report = SyncEngine(store, t, batchSize = 1).runOnce()
        assertEquals(SyncReport(SyncReport.Outcome.RETRY_LATER, synced = 1, retrying = 1), report)
        assertEquals(listOf(listOf(first), listOf(second)), t.batches)
        assertEquals(SyncState.PENDING, db.syncOperationDao().getByOperationId(first)!!.state)
        assertEquals(SyncState.SYNCED, db.syncOperationDao().getByOperationId(second)!!.state)
    }

    @Test
    fun unsentOperationsAreCountedPerAuthorFromTheBaseline() = runTest {
        enter("ZZZZ18") // anterior a la activación: nunca saldrá, no cuenta
        settings.enable()
        now += 60_000
        enter("ZZZZ19")
        TestSession.handOver(db, clock, "a0000000-0000-4000-8000-0000000000a2", "Ana PRUEBA", StaffRole.EMPLOYEE)
        now += 60_000
        val anaFirst = now
        enter("ZZZZ20")
        now += 60_000
        enter("ZZZZ21")
        val rows = settings.unsentByActor.first().associateBy { it.actorUserRef }
        assertEquals(setOf(TestSession.OWNER, "a0000000-0000-4000-8000-0000000000a2"), rows.keys)
        assertEquals(1, rows[TestSession.OWNER]!!.count)
        val ana = rows["a0000000-0000-4000-8000-0000000000a2"]!!
        assertEquals(2, ana.count)
        assertTrue(ana.oldestAt <= anaFirst)

        // Lo enviado deja de contar.
        SyncEngine(store, object : SyncTransport by FakeTransport() {
            override suspend fun sessionUserId() = TestSession.OWNER
        }).runOnce()
        assertNull(settings.unsentByActor.first().firstOrNull { it.actorUserRef == TestSession.OWNER })
        assertEquals(2, settings.unsentByActor.first().single().count)
    }

    @Test
    fun conflictsAndRejectionsAreFinalAndCounted() = runTest {
        settings.enable()
        enter("ZZZZ15")
        val t = FakeTransport().apply { status = "CONFLICT" }
        assertEquals(SyncReport(SyncReport.Outcome.DONE, conflicts = 1), pass(t))
        assertEquals(SyncReport(SyncReport.Outcome.DONE), pass(t))
        assertEquals(1, t.batches.size)
        assertEquals(1, settings.counts.first().conflicts)
    }

    @Test
    fun lastReportIsKept() = runTest {
        assertNull(settings.lastSync.first())
        settings.saveReport(SyncReport(SyncReport.Outcome.BLOCKED, error = "El servidor respondió 403: Cuenta sin acceso"))
        assertEquals(LastSync(now, SyncReport.Outcome.BLOCKED, "El servidor respondió 403: Cuenta sin acceso"), settings.lastSync.first())
        settings.saveReport(SyncReport(SyncReport.Outcome.DONE))
        assertEquals(LastSync(now, SyncReport.Outcome.DONE, null), settings.lastSync.first())
    }
}
