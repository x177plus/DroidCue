package dev.droidcue.app.ui

/**
 * Pure geometry and ordering rules for the 3x3 pattern grid (indices 0..8, row-major).
 *
 * Kept free of Android/Compose types so both the recording UI and JVM unit tests share one
 * source of truth for dot centers, hit testing and intermediate-dot resolution.
 */
object PatternGridPolicy {
    data class Point(val x: Float, val y: Float)

    fun nodePoint(index: Int, gridSizePx: Float): Point {
        require(index in 0..8) { "pattern node index out of range: $index" }
        val step = gridSizePx / 3f
        val row = index / 3
        val col = index % 3
        return Point(step * (col + 0.5f), step * (row + 0.5f))
    }

    /** Cell-based hit testing, matching Android's LockPatternView (any touch in a cell hits its dot). */
    fun hitNode(x: Float, y: Float, gridSizePx: Float): Int? {
        if (gridSizePx <= 0f) return null
        if (x < 0f || y < 0f || x >= gridSizePx || y >= gridSizePx) return null
        val step = gridSizePx / 3f
        val col = (x / step).toInt().coerceIn(0, 2)
        val row = (y / step).toInt().coerceIn(0, 2)
        return row * 3 + col
    }

    /**
     * Appends [next] to [selected] unless already selected, inserting an unselected midpoint dot
     * crossed on the straight line from the previous dot (e.g. 0 -> 2 inserts 1, 0 -> 8 inserts 4).
     * Returns true when [selected] changed.
     */
    fun appendNode(selected: MutableList<Int>, next: Int): Boolean {
        if (next !in 0..8) return false
        if (next in selected) return false
        val last = selected.lastOrNull()
        var changed = false
        if (last != null) {
            val mid = midpoint(last, next)
            if (mid != null && mid !in selected) {
                selected.add(mid)
                changed = true
            }
        }
        if (next !in selected) {
            selected.add(next)
            changed = true
        }
        return changed
    }

    private fun midpoint(a: Int, b: Int): Int? {
        val ar = a / 3
        val ac = a % 3
        val br = b / 3
        val bc = b % 3
        if ((ar + br) % 2 != 0 || (ac + bc) % 2 != 0) return null
        val mid = ((ar + br) / 2) * 3 + (ac + bc) / 2
        return mid.takeIf { it != a && it != b }
    }
}
