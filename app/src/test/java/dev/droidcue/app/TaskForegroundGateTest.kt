package dev.droidcue.app

import dev.droidcue.app.service.TaskForegroundGate
import dev.droidcue.app.service.TaskForegroundGate.FinishDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskForegroundGateTest {
    @Test
    fun finishBeforeServiceStartsIsDeferredAndServiceStopsItself() {
        val gate = TaskForegroundGate()
        gate.onStartRequested(1L)

        // Task failed/finished in milliseconds, before onStartCommand ran.
        assertEquals(FinishDecision.DEFER_UNTIL_STARTED, gate.onFinishRequested(1L))
        assertEquals(FinishDecision.DEFER_UNTIL_STARTED, gate.onFinishRequested(1L))

        // Service comes up, calls startForeground(), then must stop itself.
        assertTrue(gate.onServiceStarted(1L))
        // Already stopped; nothing else to do.
        assertEquals(FinishDecision.NOOP, gate.onFinishRequested(1L))
    }

    @Test
    fun normalLifecycleStopsImmediatelyOnFinish() {
        val gate = TaskForegroundGate()
        gate.onStartRequested(1L)
        assertFalse(gate.onServiceStarted(1L))

        assertEquals(FinishDecision.STOP_NOW, gate.onFinishRequested(1L))
        gate.onServiceDestroyed(1L)
        assertEquals(FinishDecision.NOOP, gate.onFinishRequested(1L))
    }

    @Test
    fun finishWithoutAnyStartIsNoop() {
        val gate = TaskForegroundGate()
        assertEquals(FinishDecision.NOOP, gate.onFinishRequested(1L))
    }

    @Test
    fun failedStartIsNotDeferred() {
        val gate = TaskForegroundGate()
        gate.onStartRequested(1L)
        gate.onStartFailed(1L)
        assertEquals(FinishDecision.NOOP, gate.onFinishRequested(1L))
    }

    @Test
    fun nextTaskAfterDeferredStopWorksNormally() {
        val gate = TaskForegroundGate()
        gate.onStartRequested(1L)
        assertEquals(FinishDecision.DEFER_UNTIL_STARTED, gate.onFinishRequested(1L))
        assertTrue(gate.onServiceStarted(1L))
        gate.onServiceDestroyed(1L)

        gate.onStartRequested(2L)
        assertFalse(gate.onServiceStarted(2L))
        assertEquals(FinishDecision.STOP_NOW, gate.onFinishRequested(2L))
    }

    @Test
    fun serviceDestroyedBeforeStartClearsDeferredFinish() {
        val gate = TaskForegroundGate()
        gate.onStartRequested(1L)
        gate.onFinishRequested(1L)
        gate.onServiceDestroyed(1L)
        assertEquals(FinishDecision.NOOP, gate.onFinishRequested(1L))

        gate.onStartRequested(2L)
        assertFalse(gate.onServiceStarted(2L))
    }

    @Test
    fun unboundServiceDestroyBetweenStartsDoesNotClearSuccessorGate() {
        val gate = TaskForegroundGate()
        // Successor B has already requested start; an old instance that never received a
        // matching START token destroys itself with token=null.
        gate.onStartRequested(1L)
        gate.onServiceDestroyed(null)
        gate.onStartRequested(2L)
        // Old unbound destroy must not clear B's pending start/finish state.
        gate.onServiceDestroyed(null)
        assertEquals(FinishDecision.DEFER_UNTIL_STARTED, gate.onFinishRequested(2L))
        assertTrue("B deferred stop must still trigger when its START arrives", gate.onServiceStarted(2L))
        assertEquals(FinishDecision.NOOP, gate.onFinishRequested(2L))
        // A mismatched token also leaves the active owner untouched.
        gate.onStartRequested(3L)
        gate.onServiceDestroyed(1L)
        assertFalse(gate.onServiceStarted(3L))
        assertEquals(FinishDecision.STOP_NOW, gate.onFinishRequested(3L))
        gate.reset()
        assertEquals(FinishDecision.NOOP, gate.onFinishRequested(3L))
    }
}
