package dev.droidcue.app.safety

/**
 * H13/高危5: one shared scroll/swipe fallback gesture definition used by BOTH risk assessment
 * (AgentEngine repair scroll evaluation/signature) and the actual accessibility dispatch. The
 * evaluated path and the dispatched path can never diverge (70%→30% / 300ms on both sides).
 */
data class SwipeGesture(
    val x1Norm: Double,
    val y1Norm: Double,
    val x2Norm: Double,
    val y2Norm: Double,
    val durationMs: Long,
)

/** H13: pure scroll execution decisions shared with the accessibility service. */
object ScrollExecutionPolicy {
    /** Targeted scroll (elementId/selector) may never degrade to a screen-center gesture. */
    fun allowsScreenGestureFallback(targeted: Boolean): Boolean = !targeted
    /** Un-targeted scroll only uses a node action when exactly one visible scrollable exists. */
    fun uniqueScrollableIndex(count: Int): Int? = if (count == 1) 0 else null
}

object ScrollGesturePolicy {
    const val NORMALIZED_X: Double = 500.0
    const val DOWN_START_Y: Double = 700.0
    const val DOWN_END_Y: Double = 300.0
    const val DURATION_MS: Long = 300L

    fun gesture(direction: String): SwipeGesture {
        val down = direction != "up" && direction != "back"
        return if (down) {
            SwipeGesture(NORMALIZED_X, DOWN_START_Y, NORMALIZED_X, DOWN_END_Y, DURATION_MS)
        } else {
            SwipeGesture(NORMALIZED_X, DOWN_END_Y, NORMALIZED_X, DOWN_START_Y, DURATION_MS)
        }
    }
}

/** Identity of a control touched by a swipe path, stable across separate live scans. */
data class SwipeTargetIdentity(
    val label: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val checkable: Boolean,
    val clickable: Boolean,
) {
    companion object {
        fun of(target: RiskTarget): SwipeTargetIdentity = SwipeTargetIdentity(
            label = target.label.replace('\n', ' ').trim(),
            left = target.left,
            top = target.top,
            right = target.right,
            bottom = target.bottom,
            checkable = target.checkable,
            clickable = target.clickable,
        )
    }
}

/**
 * B3: binds a repair swipe's evaluated touched-control set to the final dispatch boundary.
 * Empty expected set means "path must stay unidentified"; otherwise every live touched control
 * must still match an approved evaluated control.
 */
object SwipePathPolicy {
    fun matches(expected: List<SwipeTargetIdentity>, live: List<RiskTarget>): Boolean {
        val liveIds = live.map(SwipeTargetIdentity::of).toSet()
        val expectedIds = expected.toSet()
        if (expectedIds.isEmpty()) return liveIds.isEmpty()
        return liveIds.isNotEmpty() && liveIds.all { it in expectedIds } &&
            expectedIds.all { it in liveIds }
    }

    fun identities(targets: List<RiskTarget>): List<SwipeTargetIdentity> =
        targets.map(SwipeTargetIdentity::of).distinct()
}
