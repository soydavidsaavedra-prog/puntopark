package com.estacionamiento.app.printer

import com.estacionamiento.printer.escpos.EscPos
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PrinterSessionTest {

    private class FakeLink(val id: Int, val events: MutableList<String>) : PrinterLink {
        override val description = "falsa-$id"
        val closed = CompletableDeferred<Unit>()
        var failWrites = false
        var response: ByteArray? = null
        private var onBytes: ((ByteArray) -> Unit)? = null

        override suspend fun write(data: ByteArray) {
            if (failWrites) throw IOException("Broken pipe")
            val tag = String(data)
            events += "inicio:$tag"
            delay(50) // envío en bloques: otra escritura no debe intercalarse
            events += "fin:$tag"
            response?.let { r -> onBytes?.invoke(r) }
        }

        override suspend fun readUntilClosed(onBytes: (ByteArray) -> Unit) {
            this.onBytes = onBytes
            closed.await()
        }

        override fun close() { closed.complete(Unit) }

        /** Simula que la impresora se apaga o se aleja. */
        fun drop() { closed.complete(Unit) }
    }

    private class FakeFactory {
        val events = mutableListOf<String>()
        val links = mutableListOf<FakeLink>()
        var opens = 0
        var available = true
        val factory = PrinterLinkFactory {
            opens++
            if (!available) throw IOException("read failed, socket might closed or timeout")
            FakeLink(opens, events).also { links += it }
        }
    }

    private fun TestScope.session(f: FakeFactory) = PrinterSession(f.factory, backgroundScope, log = {})

    @Test
    fun connectsAndReportsState() = runTest {
        val f = FakeFactory()
        val s = session(f)
        assertTrue(s.connect())
        assertEquals(LinkState.Connected("falsa-1"), s.state.value)
    }

    @Test
    fun autoReconnectsWithBackoffAfterDrop() = runTest {
        val f = FakeFactory()
        val s = session(f)
        s.connect()
        f.links.last().drop()
        runCurrent()
        assertEquals(LinkState.Reconnecting(1, 5), s.state.value)
        advanceTimeBy(999); runCurrent()
        assertEquals(1, f.opens) // aún esperando el primer intervalo
        advanceTimeBy(2); runCurrent()
        assertEquals(2, f.opens)
        assertEquals(LinkState.Connected("falsa-2"), s.state.value)
    }

    @Test
    fun reconnectStopsAfterMaxAttempts() = runTest {
        val f = FakeFactory()
        val s = session(f)
        s.connect()
        f.available = false
        f.links.last().drop()
        // advanceUntilIdle() no espera a backgroundScope: se avanza el reloj virtual.
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1 + 5, f.opens)
        assertTrue(s.state.value is LinkState.Failed)
        // Reconexión manual cuando vuelve la impresora.
        f.available = true
        assertTrue(s.connect())
        assertTrue(s.isConnected)
    }

    @Test
    fun manualDisconnectDoesNotReconnect() = runTest {
        val f = FakeFactory()
        val s = session(f)
        s.connect()
        s.disconnect()
        // advanceUntilIdle() no espera a backgroundScope: se avanza el reloj virtual.
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, f.opens)
        assertEquals(LinkState.Disconnected, s.state.value)
    }

    @Test
    fun concurrentSendsAreSerialized() = runTest {
        val f = FakeFactory()
        val s = session(f)
        s.connect()
        val a = launch { s.send("A".toByteArray()) }
        val b = launch { s.send("B".toByteArray()) }
        a.join(); b.join()
        assertEquals(listOf("inicio:A", "fin:A", "inicio:B", "fin:B"), f.events)
    }

    @Test
    fun sendConnectsOnDemandAndReportsWriteErrors() = runTest {
        val f = FakeFactory()
        val s = session(f)
        assertNull(s.send("X".toByteArray())) // conecta y envía
        assertEquals(1, f.opens)
        f.links.last().failWrites = true
        val error = s.send("Y".toByteArray())
        assertNotNull(error)
        assertTrue(error!!.contains("Broken pipe"))
        advanceTimeBy(1_001); runCurrent()
        assertTrue(s.isConnected) // reconectó automáticamente
    }

    @Test
    fun leavingTheScreenDoesNotCutTheTicket() = runTest {
        val f = FakeFactory()
        val s = session(f)
        s.connect()
        val screen = launch { s.send("A".toByteArray()) }
        runCurrent()
        assertEquals(listOf("inicio:A"), f.events)
        screen.cancel() // «Volver al panel» a mitad del envío
        assertNull(s.send("B".toByteArray()))
        assertEquals(listOf("inicio:A", "fin:A", "inicio:B", "fin:B"), f.events)
    }

    @Test
    fun cleansThePrinterAfterAnIncompleteSend() = runTest {
        val f = FakeFactory()
        val s = session(f)
        val clean = "inicio:" + String(EscPos.finishPendingImage())
        s.connect()
        f.links.last().failWrites = true
        assertNotNull(s.send("A".toByteArray()))
        assertNull(s.send("B".toByteArray()))
        assertNull(s.send("C".toByteArray()))
        assertEquals(listOf(clean, "inicio:B", "inicio:C"), f.events.filter { it.startsWith("inicio") })
        f.events.clear()
        s.markIncomplete() // la app se cerró a mitad de un ticket
        s.query(byteArrayOf(0x10, 0x04, 0x04), timeoutMillis = 100)
        assertEquals(clean, f.events.first())
    }

    @Test
    fun sendWhenPrinterUnavailableFailsWithoutThrowing() = runTest {
        val f = FakeFactory()
        f.available = false
        val s = session(f)
        assertEquals("Impresora no conectada", s.send("X".toByteArray()))
    }

    @Test
    fun statusQueryReturnsResponse() = runTest {
        val f = FakeFactory()
        val s = session(f)
        s.connect()
        f.links.last().response = byteArrayOf(0x12)
        val r = s.query(byteArrayOf(0x10, 0x04, 0x04))
        assertEquals(listOf<Byte>(0x12), r?.toList())
        f.links.last().response = null
        assertNull(s.query(byteArrayOf(0x10, 0x04, 0x04), timeoutMillis = 100))
    }
}
