package dev.droidcue.app

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayCommandPolicyTest {
    @Test
    fun realtimeSessionTakesPriorityOverOtherActiveModes() {
        assertEquals(
            OverlayCommandTarget.REALTIME,
            OverlayCommandPolicy.target(
                realtimeActive = true,
                webLiveActive = true,
                phoneLive = true,
                taskActive = true,
            ),
        )
    }

    @Test
    fun liveSessionsTakePriorityOverPlainTask() {
        assertEquals(
            OverlayCommandTarget.WEB_LIVE,
            OverlayCommandPolicy.target(
                realtimeActive = false,
                webLiveActive = true,
                phoneLive = true,
                taskActive = true,
            ),
        )
        assertEquals(
            OverlayCommandTarget.PHONE_LIVE,
            OverlayCommandPolicy.target(
                realtimeActive = false,
                webLiveActive = false,
                phoneLive = true,
                taskActive = true,
            ),
        )
    }

    @Test
    fun activeTaskAndIdleStatesRouteSeparately() {
        assertEquals(
            OverlayCommandTarget.ACTIVE_TASK,
            OverlayCommandPolicy.target(
                realtimeActive = false,
                webLiveActive = false,
                phoneLive = false,
                taskActive = true,
            ),
        )
        assertEquals(
            OverlayCommandTarget.IDLE,
            OverlayCommandPolicy.target(
                realtimeActive = false,
                webLiveActive = false,
                phoneLive = false,
                taskActive = false,
            ),
        )
    }
}
