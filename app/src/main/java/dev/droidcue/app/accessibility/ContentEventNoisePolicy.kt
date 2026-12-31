package dev.droidcue.app.accessibility

import android.view.accessibility.AccessibilityEvent

/**
 * Distinguishes meaningful accessibility content events from continuous background animation
 * streams (e.g. auto-playing banners or rotating placeholder text) so a constantly animated but
 * structurally stable foreground page can still be observed consistently.
 *
 * Safety-relevant events (window state/list changes and real text/title input) always bump the
 * content version and reset any animation burst. Only high-frequency subtree/scroll/description
 * noise from the SAME foreground package can enter a burst; events from other (background)
 * packages are filtered by the service before reaching this policy.
 */
class ContentEventNoisePolicy(
    private val burstThreshold: Int = 3,
    private val burstWindowMs: Long = 2_000L,
    private val burstHoldMs: Long = 3_000L,
) {
    data class Decision(val bumpContentVersion: Boolean, val inBurst: Boolean)

    private class PackageState {
        val recentNoise = ArrayDeque<Long>()
        var burstUntilMs: Long = 0L
        var lastNoiseAtMs: Long = 0L
    }

    private val states = HashMap<String, PackageState>()

    @Synchronized
    fun onEvent(packageName: String?, eventType: Int, contentChangeTypes: Int, nowMs: Long): Decision {
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: return Decision(true, false)
        val significant = isAlwaysSignificant(eventType, contentChangeTypes)
        val noise = isNoiseCapable(eventType, contentChangeTypes)
        if (!significant && !noise) return Decision(true, isBurstActive(pkg, nowMs))
        val state = states.getOrPut(pkg) { PackageState() }
        if (significant) {
            state.burstUntilMs = 0L
            state.recentNoise.clear()
            return Decision(true, false)
        }
        state.lastNoiseAtMs = nowMs
        while (state.recentNoise.isNotEmpty() && nowMs - state.recentNoise.first() > burstWindowMs) {
            state.recentNoise.removeFirst()
        }
        if (nowMs < state.burstUntilMs) {
            state.burstUntilMs = nowMs + burstHoldMs
            return Decision(false, true)
        }
        state.recentNoise.addLast(nowMs)
        if (state.recentNoise.size >= burstThreshold) {
            state.burstUntilMs = nowMs + burstHoldMs
            state.recentNoise.clear()
            return Decision(false, true)
        }
        pruneStates(nowMs)
        return Decision(true, false)
    }

    /**
     * True when any non-significant foreground animation/noise event was seen within [windowMs]
     * (or a sustained burst is still active). This is the low-threshold pre-signal for the
     * snapshot motion policy: a single content/scroll event can already indicate an in-flight
     * transition even before the three-event burst threshold is reached.
     */
    @Synchronized
    fun isRecentlyActive(
        packageName: String?,
        nowMs: Long,
        windowMs: Long = RECENT_ACTIVITY_WINDOW_MS,
    ): Boolean {
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: return false
        val state = states[pkg] ?: return false
        if (isBurstActive(pkg, nowMs)) return true
        return state.lastNoiseAtMs > 0L && nowMs - state.lastNoiseAtMs <= windowMs
    }

    @Synchronized
    fun isBurstActive(packageName: String?, nowMs: Long): Boolean {
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: return false
        val state = states[pkg] ?: return false
        if (nowMs < state.burstUntilMs && nowMs - state.lastNoiseAtMs <= burstHoldMs) return true
        if (nowMs >= state.burstUntilMs) {
            state.burstUntilMs = 0L
            state.recentNoise.clear()
        }
        return false
    }

    @Synchronized
    fun reset(packageName: String? = null) {
        if (packageName == null) {
            states.clear()
        } else {
            states.remove(packageName)
        }
    }

    private fun pruneStates(nowMs: Long) {
        if (states.size <= 16) return
        val iterator = states.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value.lastNoiseAtMs > burstHoldMs * 2) iterator.remove()
        }
    }

    companion object {
        const val RECENT_ACTIVITY_WINDOW_MS: Long = 1_200L
        private val CONTENT_TEXT_MASK =
            AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT or
                AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE

        fun isAlwaysSignificant(eventType: Int, contentChangeTypes: Int): Boolean = when (eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            -> true
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ->
                (contentChangeTypes and CONTENT_TEXT_MASK) != 0
            else -> false
        }

        fun isNoiseCapable(eventType: Int, contentChangeTypes: Int): Boolean = when (eventType) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> !isAlwaysSignificant(eventType, contentChangeTypes)
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> true
            else -> false
        }
    }
}
