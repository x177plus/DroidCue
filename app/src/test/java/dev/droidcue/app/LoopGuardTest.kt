package dev.droidcue.app

import dev.droidcue.app.agent.LoopGuard
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopGuardTest {
    private fun tap(id: Int, snapshotId: String = "s1"): JsonObject = buildJsonObject {
        put("elementId", id)
        put("snapshotId", snapshotId)
    }

    private fun type(elementId: Int, text: String, snapshotId: String = "s1"): JsonObject = buildJsonObject {
        put("elementId", elementId)
        put("text", text)
        put("snapshotId", snapshotId)
    }

    private fun scroll(direction: String = "down"): JsonObject = buildJsonObject {
        put("direction", direction)
    }

    @Test
    fun sameTapThreeTimesTriggersLoop() {
        val guard = LoopGuard()
        val a = tap(1)
        val verdicts = (1..3).map { guard.observe("tap", a, success = true, screenChanged = true) }
        assertTrue(verdicts.any { it.stop })
        assertTrue(verdicts.last().message.orEmpty().contains("重复"))
    }

    @Test
    fun alternatingPatternTriggersLoop() {
        val guard = LoopGuard()
        val a = tap(1)
        val b = tap(2)
        assertFalse(guard.observe("tap", a, success = true, screenChanged = true).stop)
        assertFalse(guard.observe("tap", b, success = true, screenChanged = true).stop)
        assertFalse(guard.observe("tap", a, success = true, screenChanged = true).stop)
        val verdict = guard.observe("tap", b, success = true, screenChanged = true)
        assertTrue(verdict.stop)
        assertTrue(verdict.message.orEmpty().contains("循环"))
    }

    @Test
    fun threeDistinctMutatingActionsWithoutScreenChangeTrigger() {
        val guard = LoopGuard()
        assertFalse(guard.observe("tap", tap(1), success = true, screenChanged = false).stop)
        assertFalse(guard.observe("tap", tap(2), success = true, screenChanged = false).stop)
        val verdict = guard.observe("type", type(3, "abc"), success = true, screenChanged = false)
        assertTrue(verdict.stop)
        assertTrue(verdict.message.orEmpty().contains("界面没有变化"))
    }

    @Test
    fun continuousScrollWithChangesDoesNotTrigger() {
        val guard = LoopGuard()
        repeat(10) {
            val verdict = guard.observe("scroll", scroll(), success = true, screenChanged = true)
            assertFalse(verdict.stop)
        }
    }

    @Test
    fun scrollWithoutChangeTriggersOnFourth() {
        val guard = LoopGuard()
        repeat(3) {
            assertFalse(guard.observe("scroll", scroll(), success = true, screenChanged = false).stop)
        }
        val verdict = guard.observe("scroll", scroll(), success = true, screenChanged = false)
        assertTrue(verdict.stop)
        assertTrue(verdict.message.orEmpty().contains("界面没有变化"))
    }

    @Test
    fun failedStepClearsNoProgressAndCycleWindows() {
        val guard = LoopGuard()
        val a = tap(1)
        val b = tap(2)
        assertFalse(guard.observe("tap", a, success = true, screenChanged = true).stop)
        assertFalse(guard.observe("tap", b, success = true, screenChanged = true).stop)
        assertFalse(guard.observe("tap", a, success = true, screenChanged = true).stop) // A B A, no cycle yet
        assertFalse(guard.observe("tap", b, success = false, screenChanged = false).stop) // failure resets
        // Without the reset, this B then A would complete A B A B.
        assertFalse(guard.observe("tap", b, success = true, screenChanged = true).stop)
        assertFalse(guard.observe("tap", a, success = true, screenChanged = true).stop)
        // No-progress window was also cleared.
        assertFalse(guard.observe("tap", tap(8), success = true, screenChanged = false).stop)
        assertFalse(guard.observe("tap", tap(9), success = true, screenChanged = false).stop)
    }

    @Test
    fun waitForAndLaunchAppAreNotCountedAsNoProgress() {
        val guard = LoopGuard()
        val waitArgs = buildJsonObject { put("text", "加载完成") }
        val launchArgs = buildJsonObject { put("package", "com.example.app") }
        repeat(6) {
            assertFalse(guard.observe("wait_for", waitArgs, success = true, screenChanged = false).stop)
            assertFalse(guard.observe("launch_app", launchArgs, success = true, screenChanged = false).stop)
        }
        assertFalse(guard.observe("tap", tap(1), success = true, screenChanged = false).stop)
        assertFalse(guard.observe("tap", tap(2), success = true, screenChanged = false).stop)
        repeat(3) {
            assertFalse(guard.observe("wait_for", waitArgs, success = true, screenChanged = false).stop)
        }
        val verdict = guard.observe("tap", tap(3), success = true, screenChanged = false)
        assertTrue(verdict.stop)
        assertTrue(verdict.message.orEmpty().contains("界面没有变化"))
    }

    @Test
    fun differentTextInputsWithScreenChangesDoNotTrigger() {
        val guard = LoopGuard()
        listOf("你", "你好", "你好呀").forEachIndexed { index, text ->
            val verdict = guard.observe("type", type(5, text), success = true, screenChanged = true)
            assertFalse("input #$index should not trigger", verdict.stop)
        }
    }

    @Test
    fun signatureIgnoresSnapshotIdAndArgumentOrder() {
        val first = buildJsonObject {
            put("elementId", 7)
            put("snapshotId", "s1")
        }
        val second = buildJsonObject {
            put("snapshotId", "s2")
            put("elementId", 7)
        }
        assertEquals(LoopGuard.signature("tap", first), LoopGuard.signature("tap", second))
        val guard = LoopGuard()
        assertFalse(guard.observe("tap", first, success = true, screenChanged = true).stop)
        val verdict = guard.observe("tap", second, success = true, screenChanged = true)
        assertTrue(verdict.stop)
        assertTrue(verdict.message.orEmpty().contains("重复"))
    }

    @Test
    fun pressKeyRepeatsDoNotParticipateInSignatureCycle() {
        val guard = LoopGuard()
        val back = buildJsonObject { put("key", "back") }
        repeat(6) {
            assertFalse(guard.observe("press_key", back, success = true, screenChanged = true).stop)
        }
    }

    @Test
    fun waitDoesNotCountAsNoProgressOrSignatureCycle() {
        assertFalse("wait" in LoopGuard.MUTATING_TOOLS)
        assertFalse("wait" in LoopGuard.SCROLL_TOOLS)
        val guard = LoopGuard()
        val waitArgs = buildJsonObject { put("ms", 300) }
        repeat(10) {
            assertFalse(guard.observe("wait", waitArgs, success = true, screenChanged = false).stop)
        }
        assertFalse(guard.observe("tap", tap(1), success = true, screenChanged = false).stop)
        assertFalse(guard.observe("tap", tap(2), success = true, screenChanged = false).stop)
        val verdict = guard.observe("tap", tap(3), success = true, screenChanged = false)
        assertTrue(verdict.stop)
        assertTrue(verdict.message.orEmpty().contains("界面没有变化"))
    }
}
