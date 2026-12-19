package com.estacionamiento.app.data.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.account.SharedStaysGateway
import com.estacionamiento.app.account.parseActiveRefs
import com.estacionamiento.app.account.parseInstant
import com.estacionamiento.app.account.parsePausedStays
import com.estacionamiento.app.account.parseRemoteStays
import com.estacionamiento.app.data.TestSession
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.app.data.repository.CheckoutRequest
import com.estacionamiento.app.data.repository.EntryOutcome
import com.estacionamiento.app.data.repository.PaymentMethodRepository
import com.estacionamiento.app.data.repository.StayRepository
import com.estacionamiento.app.data.repository.TariffRepository
import com.estacionamiento.core.AppResult
import com.estacionamiento.core.CurrencySpec
import com.estacionamiento.core.Money
import com.estacionamiento.core.TimeSource
import com.estacionamiento.core.Uuids
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.StayStatus
import com.estacionamiento.domain.model.SyncOperationType
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.sync.ServerResponse
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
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
import java.time.Instant

/** Dos teléfonos operando a la vez: lo que entra por uno se ve y se cobra en el otro. */
@RunWith(RobolectricTestRunner::class)
class SharedStaysTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "shared-stays-test.db"
    private var now = 1_700_000_000_000L
    private val clock = TimeSource { now }
    private lateinit var db: AppDatabase
    private lateinit var outbox: SyncOutbox
    private lateinit var stays: StayRepository
    private lateinit var shared: SharedStays
    private val server = FakeServer()
    private var tariffId = 0L
    private var methodId = 0L
    private val otherPhone = "d0000000-0000-4000-8000-0000000000b2"
    private val params = TariffParams(0, 1, "Prueba", TariffMode.PER_MINUTE, Money(10), 1, 1, 0, GraceMode.ALWAYS_DEDUCTED, null, null, 1, AmountRounding.UP)

    /** Servidor simulado: filas de `public.stay` tal como las devuelve PostgREST. */
    private class FakeServer : SharedStaysGateway {
        val rows = linkedMapOf<String, Map<String, Any?>>()
        /** Ids que RLS no deja ver en la consulta detallada. */
        val hidden = mutableSetOf<String>()
        var detailCalls = 0

        override suspend fun fetchActiveIdsJson(): String =
            rows.values.filter { it["status"] == "ACTIVE" }.joinToString(",", "[", "]") {
                """{"id":"${it["id"]}","entry_device_id":"${it["entry_device_id"]}"}"""
            }

        override suspend fun fetchStaysJson(uuids: List<String>): String {
            detailCalls++
            return uuids.filter { it !in hidden }.mapNotNull { rows[it] }.joinToString(",", "[", "]") { row ->
                row.entries.joinToString(",", "{", "}") { (k, v) ->
                    "\"$k\":" + when (v) {
                        null -> "null"
                        is Number -> v.toString()
                        else -> "\"" + v.toString().replace("\n", "\\n") + "\""
                    }
                }
            }
        }
    }

    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString().replace("Z", "+00:00")

    private fun remoteRow(
        id: String = Uuids.random(), code: String = "ABCDEFGH", plate: String = "XXYY11", device: String = otherPhone,
        status: String = "ACTIVE", entryAt: Long = now - 30 * 60_000, exitAt: Long? = null, total: Long? = null,
    ) = mapOf(
        "id" to id, "public_code" to code, "plate" to plate, "plate_raw" to plate, "entry_at" to iso(entryAt),
        "exit_at" to exitAt?.let(::iso), "type" to "NORMAL", "status" to status, "tariff_version" to 1,
        "tariff_snapshot" to TariffSnapshotCodec.encode(params), "total_clp" to total, "paid_clp" to (total ?: 0),
        "balance_clp" to total?.let { 0 }, "charge_breakdown" to total?.let { "Total" },
        "entry_device_id" to device, "entry_user_id" to null, "entry_shift_ref" to null,
    )

    @Before
    fun setUp() = runTest {
        context.deleteDatabase(dbName)
        db = AppDatabase.build(context, dbName)
        outbox = SyncOutbox(db, clock)
        stays = StayRepository(db, clock, outbox)
        shared = SharedStays(db, outbox, clock) { server }
        TestSession.signInWithOpenShift(db, clock)
        tariffId = (TariffRepository(db, clock).save(null, params) as AppResult.Ok).value
        methodId = (PaymentMethodRepository(db, clock).add("Efectivo") as AppResult.Ok).value
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun enter(plate: String) =
        ((stays.registerEntry(plate, tariffId, null, Uuids.random()) as AppResult.Ok).value as EntryOutcome.Created).stay

    /** El servidor aceptó todo lo de esta estancia (como tras una pasada de envío). */
    private suspend fun acceptAll(stayUuid: String) {
        db.syncOperationDao().forStay(stayUuid).forEach {
            outbox.beginAttempt(it.operationId)
            outbox.applyResponse(it.operationId, ServerResponse.Accepted(it.operationId, null))
        }
    }

    @Test
    fun parsesPostgrestRows() {
        val row = remoteRow(id = "11111111-1111-4111-8111-111111111111", total = 500, status = "CLOSED", exitAt = now)
        server.rows[row["id"] as String] = row
        val parsed = parseRemoteStays(kotlinx.coroutines.runBlocking { server.fetchStaysJson(listOf(row["id"] as String)) }).single()
        assertEquals(now - 30 * 60_000, parsed.entryAt)
        assertEquals(now, parsed.exitAt)
        assertEquals(500L, parsed.totalClp)
        assertEquals(otherPhone, parsed.entryDeviceId)
        // Formato con espacio y microsegundos, por si acaso.
        assertEquals(1_700_000_000_123L, parseInstant("2023-11-14 22:13:20.123456+00:00"))
        assertEquals(listOf("a" to "b"), parseActiveRefs("""[{"id":"a","entry_device_id":"b"},{"id":"c"}]""").map { it.uuid to it.entryDeviceId })
        assertEquals(
            mapOf("a" to 1_700_000_000_123L),
            parsePausedStays("""[{"stay_id":"a","requested_at":"2023-11-14T22:13:20.123+00:00"},{"stay_id":"b"}]"""),
        )
    }

    @Test
    fun vehicleFromOtherPhoneAppearsAndCanBeChargedHere() = runTest {
        val row = remoteRow(code = "QRSTUVWX", plate = "KLMN22")
        server.rows[row["id"] as String] = row

        assertEquals(SharedStaysReport(imported = 1), shared.runOnce())
        val copy = stays.findByCode("QRSTUVWX")
        assertNotNull(copy)
        assertEquals(StayStatus.ACTIVE, copy!!.status)
        assertEquals(otherPhone, copy.deviceId)
        assertEquals(1, stays.searchActiveByPlate("KLMN22").size)
        // Copiar no crea nada que enviar.
        assertTrue(db.syncOperationDao().forStay(copy.uuid).isEmpty())
        // Una segunda pasada no duplica.
        assertEquals(SharedStaysReport(), shared.runOnce())

        val r = stays.checkout(CheckoutRequest(copy.id, now, Money(300), methodId, null, "cobro-1"), false, CurrencySpec.CLP)
        assertTrue(r is AppResult.Ok)
        val ops = db.syncOperationDao().forStay(copy.uuid)
        assertEquals(listOf(SyncOperationType.PAYMENT_REGISTERED, SyncOperationType.STAY_CLOSED), ops.map { it.type })
        // El ingreso no está en este teléfono: viaja sin operación previa y el servidor lo acepta igual.
        assertTrue(ops.all { it.causationOperationId == null })
        assertEquals(StayStatus.CLOSED, db.stayDao().getByUuid(copy.uuid)!!.status)
    }

    @Test
    fun ownVehicleChargedOnOtherPhoneClosesHere() = runTest {
        val mine = enter("ABCD12")
        acceptAll(mine.uuid)
        val myDevice = outbox.deviceId()
        server.rows[mine.uuid] = remoteRow(id = mine.uuid, code = mine.publicCode, plate = mine.plate, device = myDevice)
        assertEquals(SharedStaysReport(), shared.runOnce())

        // El otro teléfono cobró la salida.
        server.rows[mine.uuid] = remoteRow(
            id = mine.uuid, code = mine.publicCode, plate = mine.plate, device = myDevice,
            entryAt = mine.entryAt, status = "CLOSED", exitAt = now + 60_000, total = 800,
        )
        assertEquals(SharedStaysReport(closedElsewhere = 1), shared.runOnce())
        val after = db.stayDao().getById(mine.id)!!
        assertEquals(StayStatus.CLOSED, after.status)
        assertEquals(800L, after.totalMinor)
        assertEquals(now + 60_000, after.exitAt)
        assertTrue(after.notes!!.contains(SharedStays.CLOSED_ELSEWHERE))
        // Nada nuevo que enviar por esto.
        assertEquals(1, db.syncOperationDao().forStay(mine.uuid).size)
    }

    @Test
    fun ownVehicleNotYetOnServerIsNeverTouched() = runTest {
        val mine = enter("ABCD13") // su ingreso aún no se envía
        assertEquals(SharedStaysReport(), shared.runOnce())
        assertEquals(SharedStaysReport(), shared.runOnce())
        assertEquals(StayStatus.ACTIVE, db.stayDao().getById(mine.id)!!.status)
        assertEquals(0, server.detailCalls)
    }

    @Test
    fun copyThatLeftThroughAnotherPhoneIsRemoved() = runTest {
        val row = remoteRow(code = "HJKLMNPQ")
        val id = row["id"] as String
        server.rows[id] = row
        shared.runOnce()
        assertNotNull(db.stayDao().getByUuid(id))

        // Salió por el teléfono de origen y aquí se ve cerrada: se quita enseguida.
        server.rows[id] = row + mapOf("status" to "CLOSED", "exit_at" to iso(now), "total_clp" to 500, "balance_clp" to 0)
        assertEquals(SharedStaysReport(removed = 1), shared.runOnce())
        assertNull(db.stayDao().getByUuid(id))
    }

    @Test
    fun hiddenCopyIsRemovedOnlyAfterTwoPasses() = runTest {
        val row = remoteRow(code = "RSTUVWXY")
        val id = row["id"] as String
        server.rows[id] = row
        shared.runOnce()

        server.rows[id] = row + mapOf("status" to "CLOSED")
        server.hidden += id
        assertEquals(SharedStaysReport(), shared.runOnce())
        assertNotNull(db.stayDao().getByUuid(id))
        assertEquals(SharedStaysReport(removed = 1), shared.runOnce())
        assertNull(db.stayDao().getByUuid(id))
    }

    @Test
    fun repeatedCodeIsSkippedAndNotAskedAgain() = runTest {
        val mine = enter("ABCD14")
        acceptAll(mine.uuid)
        server.rows[mine.uuid] = remoteRow(id = mine.uuid, code = mine.publicCode, device = outbox.deviceId())
        val clash = remoteRow(code = mine.publicCode, plate = "ZZZZ99")
        server.rows[clash["id"] as String] = clash

        assertEquals(SharedStaysReport(), shared.runOnce())
        val calls = server.detailCalls
        shared.runOnce()
        assertEquals(calls, server.detailCalls)
        assertNull(db.stayDao().getByUuid(clash["id"] as String))
    }
}
