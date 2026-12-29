package dev.droidcue.app

import dev.droidcue.app.realtime.LiveEndReason
import dev.droidcue.app.realtime.LiveSessionStatus
import dev.droidcue.app.realtime.RealtimeSessionStateMachine
import dev.droidcue.app.realtime.ReconnectTransition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

class RealtimeSessionStateMachineTest {
    private var now = 0L
    private val ended = mutableListOf<Pair<LiveEndReason, String?>>()

    private fun machine(
        timeoutMs: Long = 10 * 60 * 1000L,
        maxReconnects: Int = 2,
    ) = RealtimeSessionStateMachine(
        timeoutMs = timeoutMs,
        maxReconnects = maxReconnects,
        reconnectDelayMs = { attempt -> 1_000L * attempt },
        now = { now },
        onEnded = { reason, message -> ended += reason to message },
    )

    @Test
    fun connectTransitionsToActiveAndTracksElapsed() {
        val m = machine()
        assertEquals(LiveSessionStatus.IDLE, m.state.value.status)
        assertFalse(m.onConnected())
        assertTrue(m.start())
        assertEquals(LiveSessionStatus.CONNECTING, m.state.value.status)
        assertFalse(m.start())
        assertTrue(m.onConnected())
        assertEquals(LiveSessionStatus.ACTIVE, m.state.value.status)
        now = 5_000L
        assertEquals(5_000L, m.elapsedMs())
        assertTrue(m.isActive)
    }

    @Test
    fun stopEndsSessionAndFreezesElapsed() {
        val m = machine()
        m.start()
        m.onConnected()
        now = 5_000L
        assertTrue(m.stop(LiveEndReason.USER_STOP))
        assertEquals(LiveSessionStatus.ENDED, m.state.value.status)
        assertEquals(LiveEndReason.USER_STOP, m.state.value.endReason)
        assertFalse(m.isActive)
        assertFalse(m.stop())
        now = 30_000L
        assertEquals(5_000L, m.elapsedMs())
        assertEquals(listOf<Pair<LiveEndReason, String?>>(LiveEndReason.USER_STOP to null), ended)
    }

    @Test
    fun stopBeforeConnectedEndsReturnToAppSession() {
        val m = machine()
        m.start()
        assertTrue(m.stop(LiveEndReason.RETURN_TO_APP))
        assertEquals(LiveSessionStatus.ENDED, m.state.value.status)
        assertEquals(LiveEndReason.RETURN_TO_APP, m.state.value.endReason)
        assertFalse(m.onConnected())
    }

    @Test
    fun disconnectSchedulesBoundedReconnectsThenFails() {
        val m = machine(maxReconnects = 2)
        m.start()
        m.onConnected()

        val first = m.onDisconnected("网络断开") as ReconnectTransition.Reconnect
        assertEquals(1, first.attempt)
        assertEquals(1_000L, first.delayMs)
        assertEquals(LiveSessionStatus.RECONNECTING, m.state.value.status)
        assertTrue(m.isActive)

        // Reconnect succeeds -> attempts reset.
        assertTrue(m.onConnected())
        assertEquals(LiveSessionStatus.ACTIVE, m.state.value.status)
        assertEquals(0, m.state.value.reconnectAttempt)

        assertEquals(1, (m.onDisconnected("超时 1") as ReconnectTransition.Reconnect).attempt)
        val second = m.onDisconnected("超时 2") as ReconnectTransition.Reconnect
        assertEquals(2, second.attempt)
        assertEquals(2_000L, second.delayMs)
        val endedTransition = m.onDisconnected("超时 3") as ReconnectTransition.Ended
        assertTrue(endedTransition.failed)
        assertEquals(LiveEndReason.DISCONNECTED, endedTransition.reason)
        assertEquals(LiveSessionStatus.FAILED, m.state.value.status)
        assertEquals(LiveEndReason.DISCONNECTED, m.state.value.endReason)
        assertFalse(m.isActive)
        assertEquals(listOf<Pair<LiveEndReason, String?>>(LiveEndReason.DISCONNECTED to "超时 3"), ended)
    }

    @Test
    fun timeoutEndsActiveOrConnectingSessionAtTenMinutes() {
        val m = machine(timeoutMs = 10 * 60 * 1000L)
        m.start()
        m.onConnected()
        now = 599_999L
        assertFalse(m.checkTimeout())
        assertEquals(LiveSessionStatus.ACTIVE, m.state.value.status)
        now = 600_000L
        assertTrue(m.checkTimeout())
        assertEquals(LiveSessionStatus.ENDED, m.state.value.status)
        assertEquals(LiveEndReason.TIMEOUT, m.state.value.endReason)
        assertFalse(m.isActive)
        assertFalse(m.checkTimeout())
        assertEquals(600_000L, m.elapsedMs())
        assertEquals(listOf<Pair<LiveEndReason, String?>>(LiveEndReason.TIMEOUT to null), ended)
    }

    @Test
    fun timeoutAlsoAppliesWhileStillConnecting() {
        val m = machine(timeoutMs = 1_000L)
        m.start()
        now = 1_000L
        assertTrue(m.checkTimeout())
        assertEquals(LiveSessionStatus.ENDED, m.state.value.status)
        assertEquals(LiveEndReason.TIMEOUT, m.state.value.endReason)
    }

    @Test
    fun concurrentConnectAndStopNeverLeavesActiveState() {
        repeat(100) {
            val m = machine()
            m.start()
            val gate = CountDownLatch(1)
            val connect = Thread { gate.await(); m.onConnected() }
            val stop = Thread { gate.await(); m.stop(LiveEndReason.USER_STOP) }
            connect.start()
            stop.start()
            gate.countDown()
            connect.join(2_000)
            stop.join(2_000)
            assertEquals(LiveSessionStatus.ENDED, m.state.value.status)
            assertFalse(m.isActive)
        }
    }

    @Test
    fun failMarksFailedWithMessage() {
        val m = machine()
        m.start()
        assertTrue(m.fail(LiveEndReason.ERROR, "麦克风不可用"))
        assertEquals(LiveSessionStatus.FAILED, m.state.value.status)
        assertEquals(LiveEndReason.ERROR, m.state.value.endReason)
        assertEquals("麦克风不可用", m.state.value.error)
        assertFalse(m.isActive)
        assertFalse(m.fail())
        assertNull(m.onDisconnected("ignored").let { if (it == ReconnectTransition.None) null else it })
    }
}
