package dev.droidcue.app

import dev.droidcue.app.service.OverlayRect
import dev.droidcue.app.service.ReentrantSuppressGate
import dev.droidcue.app.service.withReentrantSuppression
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayAutomationSuppressionTest {
    @Test
    fun suppressesOnceRestoresAfterOutermostAndAllowsReentrancy() = runBlocking {
        val gate = ReentrantSuppressGate()
        val events = mutableListOf<String>()
        val result = withReentrantSuppression(
            gate = gate,
            shouldApply = { true },
            apply = { events += "apply" },
            restore = { events += "restore" },
            settle = { events += "settle" },
            block = {
                events += "outer-start"
                val inner = withReentrantSuppression(
                    gate = gate,
                    shouldApply = { true },
                    apply = { events += "inner-apply" },
                    restore = { events += "inner-restore" },
                    settle = { events += "inner-settle" },
                    block = {
                        events += "inner-block"
                        "inner-result"
                    },
                )
                assertEquals("inner-result", inner)
                assertEquals(1, gate.depth)
                assertTrue(gate.isActive)
                events += "outer-end"
                "outer-result"
            },
        )
        assertEquals("outer-result", result)
        assertEquals(listOf("apply", "settle", "outer-start", "inner-block", "outer-end", "restore"), events)
        assertEquals(0, gate.depth)
        assertFalse(gate.isActive)
        assertFalse(gate.isApplied)
    }

    @Test
    fun hiddenOverlayIsNoOp() = runBlocking {
        val gate = ReentrantSuppressGate()
        var applied = 0
        var restored = 0
        var settled = 0
        val result = withReentrantSuppression(
            gate = gate,
            shouldApply = { false },
            apply = { applied++ },
            restore = { restored++ },
            settle = { settled++ },
            block = { "ran" },
        )
        assertEquals("ran", result)
        assertEquals(0, applied)
        assertEquals(0, restored)
        assertEquals(0, settled)
        assertEquals(0, gate.depth)
        assertFalse(gate.isApplied)
    }

    @Test
    fun exceptionInsideBlockRestoresExactlyOnce() = runBlocking {
        val gate = ReentrantSuppressGate()
        var applied = 0
        var restored = 0
        runCatching {
            withReentrantSuppression(
                gate = gate,
                shouldApply = { true },
                apply = { applied++ },
                restore = { restored++ },
                settle = {},
                block = { throw IllegalStateException("boom") },
            )
        }
        assertEquals(1, applied)
        assertEquals(1, restored)
        assertEquals(0, gate.depth)
        assertFalse(gate.isApplied)
    }

    @Test
    fun cancellationDuringSettleRestoresAndClearsGate() = runBlocking {
        val gate = ReentrantSuppressGate()
        var applied = 0
        var restored = 0
        val job = launch {
            withReentrantSuppression(
                gate = gate,
                shouldApply = { true },
                apply = { applied++ },
                restore = { restored++ },
                settle = { delay(10_000) },
                block = { "never" },
            )
        }
        yield()
        delay(20)
        assertEquals(1, applied)
        assertEquals(0, restored)
        job.cancelAndJoin()
        assertEquals(1, restored)
        assertEquals(0, gate.depth)
        assertFalse(gate.isApplied)
    }

    @Test
    fun rectHitTestingAndIntersection() {
        val overlay = OverlayRect(180, 240, 900, 384)
        assertTrue(overlay.contains(540f, 312f))
        assertTrue(overlay.contains(180f, 240f))
        assertFalse(overlay.contains(900f, 384f))
        assertFalse(overlay.contains(954f, 384f))
        assertFalse(overlay.contains(100f, 300f))
        val wlanRow = OverlayRect(0, 312, 1080, 456)
        assertTrue(overlay.intersects(wlanRow))
        assertFalse(overlay.intersects(OverlayRect(0, 500, 1080, 650)))
    }
}
