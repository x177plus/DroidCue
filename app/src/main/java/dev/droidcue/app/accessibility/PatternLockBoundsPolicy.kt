package dev.droidcue.app.accessibility

import dev.droidcue.app.safety.UnlockWindowPolicy

/**
 * Selects the actual pattern input view from keyguard accessibility nodes.
 *
 * Keyguard hierarchies commonly nest a pattern container (e.g. KeyguardPatternView, or a node
 * whose view id contains "pattern") around the real LockPatternView. Requiring a single matching
 * node across the whole tree rejected such devices even though the pattern surface was proven by
 * [UnlockWindowPolicy.hasCredentialInputEvidence]. Prefer the concrete LockPatternView widget,
 * then the deepest candidate in the best tier, and fail closed only when several equally deep
 * candidates remain.
 */
object PatternLockBoundsPolicy {
    data class Candidate(
        val depth: Int,
        val className: String,
        val viewId: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val visible: Boolean = true,
    )

    fun isPatternInputNode(className: String, viewId: String): Boolean {
        val cls = className.lowercase()
        val id = viewId.lowercase()
        if (!cls.contains("pattern") && !id.contains("pattern")) return false
        return UnlockWindowPolicy.isDeviceCredentialControl(className, viewId)
    }

    fun select(candidates: List<Candidate>): Candidate? {
        val valid = candidates.filter {
            it.visible &&
                it.right > it.left &&
                it.bottom > it.top &&
                isPatternInputNode(it.className, it.viewId)
        }
        if (valid.isEmpty()) return null
        val tiers = listOf(
            valid.filter { it.className.lowercase().contains("lockpatternview") },
            valid.filter { it.className.lowercase().contains("patternview") },
            valid,
        )
        val tier = tiers.first { it.isNotEmpty() }
        val maxDepth = tier.maxOf { it.depth }
        val deepest = tier.filter { it.depth == maxDepth }
        if (deepest.size == 1) return deepest.single()
        val square = deepest.filter { candidate ->
            val width = (candidate.right - candidate.left).toFloat()
            val height = (candidate.bottom - candidate.top).toFloat()
            val maxSide = maxOf(width, height)
            maxSide > 0f && kotlin.math.abs(width - height) / maxSide <= 0.25f
        }
        return square.singleOrNull()
    }
}
