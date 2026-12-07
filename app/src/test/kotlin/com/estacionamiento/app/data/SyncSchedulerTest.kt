package com.estacionamiento.app.data

import com.estacionamiento.app.data.sync.SyncBackoff
import com.estacionamiento.app.data.sync.SyncScheduler
import com.estacionamiento.app.data.sync.SyncTrigger
import com.estacionamiento.domain.sync.SyncReport
import com.estacionamiento.domain.sync.SyncReport.Outcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Planificador de pasadas con tiempo virtual: no hay red ni esperas reales. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncSchedulerTest {
    private class Script(vararg outcomes: Outcome) {
        val queue = ArrayDeque(outcomes.toList())
        var passes = 0
        val reports = mutableListOf<SyncReport>()
        suspend fun pass(): SyncReport {
            passes++
            return SyncReport(queue.removeFirstOrNull() ?: Outcome.DONE)
        }
    }

    private fun TestScope.scheduler(script: Script, idle: Long = 900_000) =
        SyncScheduler(backgroundScope, script::pass, { script.reports += it }, SyncBackoff(30_000, 120_000), idle)

    @Test
    fun backoffDoublesUpToTheMaximum() {
        val b = SyncBackoff(30_000, 15 * 60_000)
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L), (0..6).map(b::delayFor))
        assertEquals(900_000L, b.delayFor(1_000))
    }

    @Test
    fun runsAtStartThenWaitsForATrigger() = runTest {
        val script = Script()
        val s = scheduler(script)
        s.start()
        runCurrent()
        assertEquals(1, script.passes)
        advanceTimeBy(60_000)
        assertEquals(1, script.passes)
        s.request(SyncTrigger.NEW_OPERATION)
        runCurrent()
        assertEquals(2, script.passes)
    }

    @Test
    fun retriesTransientFailuresWithGrowingDelays() = runTest {
        val script = Script(Outcome.RETRY_LATER, Outcome.RETRY_LATER, Outcome.RETRY_LATER)
        scheduler(script).start()
        runCurrent()
        assertEquals(1, script.passes)
        advanceTimeBy(30_001); assertEquals(2, script.passes)
        advanceTimeBy(60_001); assertEquals(3, script.passes)
        advanceTimeBy(119_000); assertEquals("Espera 120 s, el máximo", 3, script.passes)
        advanceTimeBy(1_001); assertEquals(4, script.passes)
        assertEquals(Outcome.DONE, script.reports.last().outcome)
    }

    @Test
    fun newOperationsDoNotCutTheBackoffButNetworkDoes() = runTest {
        val script = Script(Outcome.RETRY_LATER)
        val s = scheduler(script)
        s.start()
        runCurrent()
        s.request(SyncTrigger.NEW_OPERATION)
        runCurrent()
        assertEquals("Sin red no insiste con cada operación nueva", 1, script.passes)
        s.request(SyncTrigger.NETWORK_AVAILABLE)
        runCurrent()
        assertEquals(2, script.passes)
    }

    @Test
    fun blockedWaitsForManualRetryOrIdleTimeout() = runTest {
        val script = Script(Outcome.BLOCKED, Outcome.BLOCKED)
        val s = scheduler(script, idle = 900_000)
        s.start()
        runCurrent()
        advanceTimeBy(600_000)
        assertEquals(1, script.passes)
        s.request(SyncTrigger.MANUAL)
        runCurrent()
        assertEquals(2, script.passes)
        advanceTimeBy(900_001)
        assertEquals(3, script.passes)
    }

    @Test
    fun unexpectedErrorCountsAsTransientAndDoesNotStopTheLoop() = runTest {
        var calls = 0
        val reports = mutableListOf<SyncReport>()
        val s = SyncScheduler(backgroundScope, {
            calls++
            if (calls == 1) error("disco lleno") else SyncReport(Outcome.DONE)
        }, { reports += it }, SyncBackoff(30_000, 120_000))
        s.start()
        runCurrent()
        assertEquals(Outcome.RETRY_LATER, reports.single().outcome)
        assertTrue(reports.single().error!!.contains("disco lleno"))
        advanceTimeBy(30_001)
        assertEquals(2, calls)
        assertTrue(s.isRunning)
    }

    @Test
    fun burstOfTriggersRunsOnePass() = runTest {
        val script = Script()
        val s = scheduler(script)
        s.start()
        runCurrent()
        repeat(5) { s.request(SyncTrigger.NEW_OPERATION) }
        runCurrent()
        assertEquals(2, script.passes)
    }

    @Test
    fun stopEndsTheLoopAndStartIsIdempotent() = runTest {
        val script = Script()
        val s = scheduler(script)
        s.start(); s.start()
        runCurrent()
        assertEquals(1, script.passes)
        s.stop()
        assertFalse(s.isRunning)
        s.request(SyncTrigger.MANUAL)
        runCurrent()
        assertEquals(1, script.passes)
    }
}
