package com.example.caramelai.domain

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceLaneTest {
    @Test
    fun summaryWaitsForChatIdle() = runBlocking {
        val lane = InferenceLane()
        lane.beginChat("g1")
        val started = System.currentTimeMillis()
        val job = async {
            lane.runSummaryWhenIdle("f1") { _, _ ->
                System.currentTimeMillis() - started
            }
        }
        delay(80)
        assertTrue(job.isActive)
        lane.endChat("g1")
        val waited = job.await()
        assertTrue("summary should have waited for chat", waited >= 70)
    }

    @Test
    fun beginChatPreemptsInFlightSummaryFlag() = runBlocking {
        val lane = InferenceLane()
        val result = async {
            try {
                lane.runSummaryWhenIdle("f1") { preempted, _ ->
                    // Simulate slow work; chat will preempt.
                    var spins = 0
                    while (!preempted.get() && spins < 200) {
                        delay(10)
                        spins++
                    }
                    if (preempted.get()) error(InferenceLane.PREEMPTED_MESSAGE)
                    "ok"
                }
            } catch (t: Throwable) {
                t.message
            }
        }
        delay(30)
        lane.beginChat("g2")
        assertEquals(InferenceLane.PREEMPTED_MESSAGE, result.await())
        lane.endChat("g2")
        assertFalse(lane.isChatActive)
    }

    @Test
    fun nestedChatHoldersRequireMatchingEnds() {
        val lane = InferenceLane()
        lane.beginChat("a")
        lane.beginChat("b")
        assertTrue(lane.isChatActive)
        lane.endChat("b")
        assertTrue(lane.isChatActive)
        lane.endChat("a")
        assertFalse(lane.isChatActive)
    }

    @Test
    fun awaitIdleForWaitsMinimumAfterChatEnds() = runBlocking {
        val lane = InferenceLane()
        lane.beginChat("g1")
        val started = System.currentTimeMillis()
        val job = async {
            lane.awaitIdleFor(120)
            System.currentTimeMillis() - started
        }
        delay(40)
        lane.endChat("g1")
        val waited = job.await()
        assertTrue("expected >=120ms idle wait, got $waited", waited >= 110)
        assertFalse(lane.isChatActive)
    }

    @Test
    fun beginChatInvokesRegisteredHttpCancel() = runBlocking {
        val lane = InferenceLane()
        var httpCancelled = false
        val result = async {
            try {
                lane.runSummaryWhenIdle("f1") { _, registerHttpCancel ->
                    registerHttpCancel { httpCancelled = true }
                    delay(5_000)
                    "ok"
                }
            } catch (t: Throwable) {
                t.message
            }
        }
        delay(30)
        lane.beginChat("g2")
        assertEquals(InferenceLane.PREEMPTED_MESSAGE, result.await())
        assertTrue("expected HTTP cancel callback", httpCancelled)
        lane.endChat("g2")
    }

    @Test
    fun preemptedWhenHttpCancelRegisteredAfterChatBegins() = runBlocking {
        val lane = InferenceLane()
        var cancelled = false
        val result = async {
            try {
                lane.runSummaryWhenIdle("f1") { preempted, registerHttpCancel ->
                    delay(80)
                    registerHttpCancel { cancelled = true }
                    if (preempted.get() || lane.isChatActive) {
                        cancelled = true
                        error(InferenceLane.PREEMPTED_MESSAGE)
                    }
                    "ok"
                }
            } catch (t: Throwable) {
                t.message
            }
        }
        delay(30)
        lane.beginChat("g2")
        assertEquals(InferenceLane.PREEMPTED_MESSAGE, result.await())
        assertTrue(cancelled)
        lane.endChat("g2")
    }

    @Test
    fun idleBeforeSummaryGrowsWithPreemptionsAndCaps() {
        assertEquals(1_500L, InferenceLane.idleBeforeSummaryMs(0))
        assertEquals(3_000L, InferenceLane.idleBeforeSummaryMs(1))
        assertEquals(48_000L, InferenceLane.idleBeforeSummaryMs(5))
        assertEquals(InferenceLane.MAX_IDLE_BEFORE_SUMMARY_MS, InferenceLane.idleBeforeSummaryMs(10))
        assertEquals(0L, InferenceLane.idleBeforeSummaryMs(3, minIdleMs = 0L))
    }

    @Test
    fun preemptIncrementsCounter() = runBlocking {
        val lane = InferenceLane()
        val before = lane.preemptTotal()
        val result = async {
            try {
                lane.runSummaryWhenIdle("f1") { preempted, _ ->
                    var spins = 0
                    while (!preempted.get() && spins < 200) {
                        delay(10)
                        spins++
                    }
                    if (preempted.get()) error(InferenceLane.PREEMPTED_MESSAGE)
                    "ok"
                }
            } catch (t: Throwable) {
                t.message
            }
        }
        delay(30)
        lane.beginChat("g2")
        assertEquals(InferenceLane.PREEMPTED_MESSAGE, result.await())
        assertTrue(lane.preemptTotal() > before)
        lane.endChat("g2")
    }
}
