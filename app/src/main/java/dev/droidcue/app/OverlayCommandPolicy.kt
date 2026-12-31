package dev.droidcue.app

/** Routing priority for text submitted from the floating overlay input sheet. */
enum class OverlayCommandTarget {
    REALTIME,
    WEB_LIVE,
    PHONE_LIVE,
    ACTIVE_TASK,
    IDLE,
}

object OverlayCommandPolicy {
    fun target(
        realtimeActive: Boolean,
        webLiveActive: Boolean,
        phoneLive: Boolean,
        taskActive: Boolean,
    ): OverlayCommandTarget = when {
        realtimeActive -> OverlayCommandTarget.REALTIME
        webLiveActive -> OverlayCommandTarget.WEB_LIVE
        phoneLive -> OverlayCommandTarget.PHONE_LIVE
        taskActive -> OverlayCommandTarget.ACTIVE_TASK
        else -> OverlayCommandTarget.IDLE
    }
}
