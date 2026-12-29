package dev.droidcue.app.service

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Re-entrant gate around temporary overlay suppression. The first entrant decides whether the
 * overlay actually needs to change; only the last leaver restores it.
 */
internal class ReentrantSuppressGate {
    var depth: Int = 0
        private set
    var isApplied: Boolean = false
        private set

    val isActive: Boolean get() = depth > 0

    /** Returns true only for the outermost active entrant that should apply suppression. */
    fun enter(shouldApply: Boolean): Boolean {
        depth++
        if (depth == 1 && shouldApply) {
            isApplied = true
            return true
        }
        return false
    }

    /** Returns true only when the outermost suppressed block has fully exited. */
    fun exit(): Boolean {
        if (depth <= 0) return false
        depth--
        if (depth == 0 && isApplied) {
            isApplied = false
            return true
        }
        return false
    }
}

/**
 * Runs [block] while the overlay is made non-touchable (when [shouldApply] is true). Guarantees
 * [restore] runs once after the outermost entrant, including exception and cancellation paths.
 */
internal suspend fun <T> withReentrantSuppression(
    gate: ReentrantSuppressGate,
    shouldApply: () -> Boolean,
    apply: () -> Unit,
    restore: () -> Unit,
    settle: suspend () -> Unit,
    block: suspend () -> T,
): T {
    var entered = false
    try {
        val applyNow = gate.enter(shouldApply())
        entered = true
        if (applyNow) {
            apply()
            settle()
        }
        return block()
    } finally {
        if (entered) {
            withContext(NonCancellable) {
                if (gate.exit()) restore()
            }
        }
    }
}

/** Pure screen-space rectangle used for overlay overlap diagnostics and tests. */
data class OverlayRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom

    fun intersects(other: OverlayRect): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top
}
