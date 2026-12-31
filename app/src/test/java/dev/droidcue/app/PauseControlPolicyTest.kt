package dev.droidcue.app

import dev.droidcue.app.agent.AgentTaskBudget
import dev.droidcue.app.context.ContextIntent
import dev.droidcue.app.context.ContextIntentHeuristics
import dev.droidcue.app.task.TaskPauseGate
import dev.droidcue.app.voice.VoiceCommandRouter
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/** Pure JVM policy tests for pause/resume/budget semantics (no Android runtime needed). */
class PauseControlPolicyTest {
    @Test
    fun budgetDeadlineAndRemainingTimeFreezeForTheWholePause() {
        val now = AtomicLong(0L)
        val gate = TaskPauseGate(clock = { now.get() })
        val budget = AgentTaskBudget(
            maxDurationMs = 10_000L,
            maxActions = 30,
            clock = { now.get() },
            pauseGate = gate,
        )
        now.set(6_000L)
        assertEquals(4_000L, budget.remainingMs())
        assertTrue(gate.pause())
        // Pause far longer than the original remaining time.
        now.set(60_000L)
        assertFalse("paused task must not expire", budget.expired())
        assertEquals("remaining time is frozen while paused", 4_000L, budget.remainingMs())
        assertEquals(
            "confirmation timeout is derived from the frozen remaining time",
            4_000L,
            budget.confirmationTimeoutMs(60_000L),
        )
        // Active (pause-excluded) clock does not advance during the pause either.
        val activeBeforeResume = budget.activeNowMs()
        assertEquals(6_000L, activeBeforeResume)
        assertTrue(gate.resume())
        assertEquals("deadline shifted by the full 54s pause", 64_000L, budget.deadlineElapsedMs)
        now.set(63_000L)
        assertFalse(budget.expired())
        assertEquals(1_000L, budget.remainingMs())
        now.set(64_001L)
        assertTrue("budget still expires once active time runs out after resume", budget.expired())
    }

    @Test
    fun awaitingPauseGateSuspendsUntilResumeAndCancelWakesWithoutResuming() = runBlocking {
        val now = AtomicLong(0L)
        val gate = TaskPauseGate(clock = { now.get() })
        assertFalse(gate.isPaused)
        assertTrue(gate.pause())
        assertFalse("pause is idempotent", gate.pause())
        now.set(1_500L)
        assertEquals(1_500L, gate.pausedMs())
        var resumedAt = -1L
        val waiter = coroutineScope {
            val job = launch {
                gate.awaitResumed()
                resumedAt = now.get()
            }
            delay(30)
            assertEquals("still suspended while paused", -1L, resumedAt)
            now.set(2_000L)
            assertTrue(gate.resume())
            job.join()
            resumedAt
        }
        assertEquals(2_000L, waiter)
        assertEquals(2_000L, gate.pausedMs())
        // Cancellation path: wake() releases the waiter without consuming pause time.
        assertTrue(gate.pause())
        withTimeout(2_000L) {
            val job = launch { gate.awaitResumed() }
            delay(20)
            gate.wake()
            job.join()
        }
        assertFalse(gate.isPaused)
        // Reset clears accumulated pause time for a new task instance.
        gate.reset()
        assertEquals(0L, gate.pausedMs())
    }

    @Test
    fun resumeWordsKeepContextContinueSemanticsWhenNoTaskIsPaused() {
        for (phrase in listOf("继续", "接着来", "好了", "恢复")) {
            assertEquals(
                "idle/ended resume word should map to CONTEXT CONTINUE: $phrase",
                ContextIntent.CONTINUE_TASK,
                ContextIntentHeuristics.decide(phrase),
            )
        }
        // Instructions carrying new content stay out of CONTEXT CONTINUE.
        assertNull(ContextIntentHeuristics.decide("继续往下滑"))
        assertEquals(
            VoiceCommandRouter.ControlCommand.RESUME,
            VoiceCommandRouter.classify("好了", isFinal = true),
        )
        assertNotNull(VoiceCommandRouter.classify("暂停", isFinal = true))
    }
}
