package dev.droidcue.app

import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfirmationManagerTest {
    private fun request(timeoutMs: Long = 60_000) = ConfirmationRequest(
        title = "要发送这条内容吗？",
        targetApp = "OrbDrop",
        action = "点击「发送」",
        objectText = "你好",
        riskLabel = "发送",
        riskNote = "必须由你在手机上手动点击确认",
        timeoutMs = timeoutMs,
    )

    @Test
    fun defaultTimeoutIsSixtySeconds() {
        val default = ConfirmationRequest(
            title = "t",
            targetApp = "app",
            action = "a",
            objectText = "o",
            riskLabel = "r",
            riskNote = "n",
        )
        assertEquals(60_000L, default.timeoutMs)
    }

    @Test
    fun timeoutReturnsTimeoutAndClearsPending() = runBlocking {
        val manager = ConfirmationManager()
        val choice = manager.request(request(timeoutMs = 50))
        assertEquals(ConfirmationChoice.TIMEOUT, choice)
        assertNull(manager.pending.value)
        assertNull(manager.remainingMs())
        assertFalse(manager.hasPending())
    }

    @Test
    fun pendingExposesRequestAndRemainingTimeAndApproveCompletes() = runBlocking {
        val manager = ConfirmationManager()
        val req = request()
        val result = async(Dispatchers.Default) { manager.request(req) }
        val pending = withTimeout(2_000) { manager.pending.first { it != null } }!!
        // Each installed request gets a non-reusable instance id; the rest matches the input.
        assertTrue(pending.instanceId.isNotBlank())
        assertEquals(req.copy(instanceId = pending.instanceId), pending)
        assertTrue(manager.hasPending())
        val remaining = manager.remainingMs()
        assertNotNull(remaining)
        assertTrue(remaining!! in 1..60_000)
        assertFalse(manager.approve())
        assertTrue(manager.approve(instanceId = pending.instanceId))
        assertEquals(ConfirmationChoice.APPROVED, withTimeout(2_000) { result.await() })
        assertNull(manager.pending.value)
        assertNull(manager.remainingMs())
        assertFalse(manager.hasPending())
    }

    @Test
    fun repeatedApproveAndDenyAreIdempotent(): Unit = runBlocking {
        val manager = ConfirmationManager()
        val result = async(Dispatchers.Default) { manager.request(request()) }
        val pending = withTimeout(2_000) { manager.pending.first { it != null } }!!
        assertTrue(manager.approve(instanceId = pending.instanceId))
        assertTrue(!manager.approve(instanceId = pending.instanceId))
        assertFalse(manager.deny(instanceId = pending.instanceId))
        assertFalse(manager.takeOver(instanceId = pending.instanceId))
        assertEquals(ConfirmationChoice.APPROVED, withTimeout(2_000) { result.await() })
        assertNull(manager.pending.value)
        assertFalse(manager.hasPending())
        // Calls without an active request are harmless no-ops.
        assertFalse(manager.approve())
        assertFalse(manager.deny())
    }

    @Test
    fun cancelPendingCompletesCancelledAndClearsPending() = runBlocking {
        val manager = ConfirmationManager()
        val result = async(Dispatchers.Default) { manager.request(request()) }
        withTimeout(2_000) { manager.pending.first { it != null } }
        manager.cancelPending()
        assertEquals(ConfirmationChoice.CANCELLED, withTimeout(2_000) { result.await() })
        assertNull(manager.pending.value)
        assertFalse(manager.hasPending())
    }
}
