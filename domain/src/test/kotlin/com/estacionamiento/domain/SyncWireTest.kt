package com.estacionamiento.domain

import com.estacionamiento.domain.model.SyncState
import com.estacionamiento.domain.sync.MiniJson
import com.estacionamiento.domain.sync.OutboxProgress
import com.estacionamiento.domain.sync.ServerResponse
import com.estacionamiento.domain.sync.SyncCounts
import com.estacionamiento.domain.sync.SyncTransitions
import com.estacionamiento.domain.sync.SyncWire
import com.estacionamiento.domain.sync.SyncWireException
import com.estacionamiento.domain.sync.WireOperation
import com.estacionamiento.domain.sync.WireResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SyncWireTest {
    private fun op(n: Int, payload: String = """{"stayUuid":"s-$n","plate":"AB\"CD"}""") = WireOperation(
        operationId = "op-$n", seq = n.toLong(), type = "STAY_ENTRY_REGISTERED", entityType = "STAY",
        entityUuid = "s-$n", stayUuid = "s-$n", causationOperationId = null, deviceId = "dev-1",
        actorUserRef = null, shiftRef = null, authorization = "NOT_REQUIRED", schemaVersion = 1,
        payload = payload, createdAt = 1_792_500_000_000L + n,
    )

    @Test
    fun batchCarriesExactlyTheContractFieldsInSeqOrder() {
        val json = SyncWire.encodeBatch(listOf(op(1), op(2)))
        val parsed = MiniJson(json).parseDocument() as List<*>
        assertEquals(2, parsed.size)
        val first = parsed[0] as Map<*, *>
        assertEquals(
            listOf(
                "operationId", "seq", "type", "entityType", "entityUuid", "stayUuid", "causationOperationId",
                "deviceId", "actorUserRef", "shiftRef", "authorization", "schemaVersion", "payload", "createdAt",
            ),
            first.keys.toList(),
        )
        assertEquals("op-1", first["operationId"])
        assertEquals(1L, first["seq"])
        assertNull(first["actorUserRef"])
        assertEquals(1_792_500_000_001L, first["createdAt"])
        // El payload viaja como el texto exacto de Room, comillas incluidas.
        assertEquals("""{"stayUuid":"s-1","plate":"AB\"CD"}""", first["payload"])
        assertEquals("op-2", (parsed[1] as Map<*, *>)["operationId"])
    }

    @Test
    fun retryProducesByteIdenticalBatch() {
        // El servidor compara un hash: un reintento debe ser idéntico.
        assertEquals(SyncWire.encodeBatch(listOf(op(1))), SyncWire.encodeBatch(listOf(op(1))))
    }

    @Test
    fun batchSizeIsLimited() {
        expectThrows<IllegalArgumentException> { SyncWire.encodeBatch(emptyList()) }
        expectThrows<IllegalArgumentException> { SyncWire.encodeBatch((1..101).map { op(it) }) }
        SyncWire.encodeBatch((1..100).map { op(it) })
    }

    @Test
    fun decodesTheFiveServerStatuses() {
        val json = """
            [{"operationId":"a","status":"ACCEPTED","note":null},
             {"operationId":"b","status":"DUPLICATE","note":"x"},
             {"operationId":"c","status":"CONFLICT","note":"posible_cobro_doble"},
             {"operationId":"d","status":"REJECTED","note":"mal_formada: é"},
             {"operationId":"e","status":"DEFERRED","note":"estancia_aun_no_recibida"}]
        """.trimIndent()
        val r = SyncWire.decodeResults(json).map(SyncWire::toServerResponse)
        assertEquals(ServerResponse.Accepted("a", null), r[0])
        assertEquals(ServerResponse.Duplicate("b", "x"), r[1])
        assertEquals(ServerResponse.Conflict("c", "posible_cobro_doble"), r[2])
        assertEquals(ServerResponse.Rejected("d", "mal_formada: é"), r[3])
        assertEquals(ServerResponse.Deferred("e", "estancia_aun_no_recibida"), r[4])
    }

    @Test
    fun noteMayBeMissing() {
        assertEquals(listOf(WireResult("a", "ACCEPTED", null)), SyncWire.decodeResults("""[{"operationId":"a","status":"ACCEPTED"}]"""))
    }

    @Test
    fun malformedResponsesAreRejected() {
        listOf(
            "", "{}", "[1]", """[{"status":"ACCEPTED"}]""", """[{"operationId":"a"}]""",
            """[{"operationId":"a","status":"ACCEPTED","note":3}]""", """[{"operationId":"a","status":"ACCEPTED"}""",
            """[] x""", """["\q"]""",
        ).forEach { bad -> expectThrows<SyncWireException>(bad) { SyncWire.decodeResults(bad) } }
        expectThrows<SyncWireException> { SyncWire.toServerResponse(WireResult("a", "OK", null)) }
    }

    @Test
    fun deferredReturnsOperationToQueueWithReason() {
        val sending = SyncTransitions.start(OutboxProgress.NEW, 10)
        val p = SyncTransitions.applyResponse(sending, "a", ServerResponse.Deferred("a", "falta_operacion_previa"), 11)
        assertEquals(SyncState.PENDING, p.state)
        assertEquals(1, p.attempts)
        assertNull(p.acknowledgedAt)
        assertEquals(SyncTransitions.DEFERRED_PREFIX + "falta_operacion_previa", p.lastError)
        // Puede volver a enviarse.
        assertEquals(SyncState.SENDING, SyncTransitions.start(p, 12).state)
    }

    @Test
    fun countsSeparateOperationsFromBeforeActivation() {
        val rows = listOf(
            1L to SyncState.PENDING, 2L to SyncState.SENDING, 3L to SyncState.SYNCED,
            4L to SyncState.PENDING, 5L to SyncState.SENDING, 6L to SyncState.SYNCED,
            7L to SyncState.CONFLICT, 8L to SyncState.REJECTED,
        )
        assertEquals(SyncCounts(pending = 4, synced = 2, conflicts = 1, rejected = 1, excluded = 0), SyncCounts.of(rows, null))
        assertEquals(SyncCounts(pending = 2, synced = 2, conflicts = 1, rejected = 1, excluded = 2), SyncCounts.of(rows, 3))
    }

    private inline fun <reified T : Throwable> expectThrows(label: String = "", block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            assertTrue("$label: se esperaba ${T::class.simpleName}, llegó $t", t is T)
            return
        }
        fail("$label: se esperaba ${T::class.simpleName}")
    }
}
