package dev.droidcue.app.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class LoopVerdict(val stop: Boolean, val message: String? = null)

/**
 * Pure Kotlin loop detector for the agent loop.
 *
 * Detects:
 * 1. Consecutive successful mutating actions (tap/long_press/type/clear_text/open_url) that leave the
 *    screen unchanged (3 in a row), and consecutive scroll/swipe actions with no change (4 in a row).
 * 2. Repeated mutating action signatures: a length 1-3 cycle (A A, A B A B, A B C A B C) or the same
 *    signature appearing 3 times inside the recent window.
 * 3. Repeated scroll/swipe signatures without a screen change: a length 1-3 cycle (A A, A B A B, ...)
 *    or the same gesture appearing twice inside the recent window. A scroll/swipe that changed the
 *    screen clears this window, so long lists can still be scrolled page by page with one gesture.
 *
 * Failed actions clear the no-progress and signature windows. Non-mutating tools (press_key/launch_app/
 * wait_for/finish) never participate in signature cycles.
 *
 * Planned exploration-tree mode ([observe] with `explorationMode = true`) bypasses the fixed
 * 3/4/3 limits: the tree guard rejects the same ineffective action on the same screen
 * (`exploration_edge_repeat`), closes nodes with too many distinct ineffective actions
 * (`exploration_node_exhausted`) and the global 30-action budget bounds the task. Unplanned
 * ordinary tasks keep the original thresholds unchanged.
 */
class LoopGuard(
    private val mutatingNoProgressLimit: Int = DEFAULT_MUTATING_NO_PROGRESS_LIMIT,
    private val scrollNoProgressLimit: Int = DEFAULT_SCROLL_NO_PROGRESS_LIMIT,
    private val signatureWindow: Int = DEFAULT_SIGNATURE_WINDOW,
    private val cycleMaxPeriod: Int = DEFAULT_CYCLE_MAX_PERIOD,
) {
    private val recentSignatures = ArrayDeque<String>()
    private val recentScrollSignatures = ArrayDeque<String>()
    private var mutatingNoProgress = 0
    private var scrollNoProgress = 0

    fun reset() {
        recentSignatures.clear()
        recentScrollSignatures.clear()
        mutatingNoProgress = 0
        scrollNoProgress = 0
    }

    /**
     * H8: an iteration that was already in the requested state ("无需操作" noop) is valid progress
     * and must not contribute to the consecutive no-change counters. It resets the no-change
     * counters without adding a repeated-action signature or triggering loop detection.
     */
    fun noteNoopProgress() {
        mutatingNoProgress = 0
        scrollNoProgress = 0
    }

    fun observe(
        tool: String,
        args: JsonObject,
        success: Boolean,
        screenChanged: Boolean?,
        explorationMode: Boolean = false,
    ): LoopVerdict {
        if (explorationMode) {
            // Planned/exploration-tree tasks must not be cut off earlier than node exhaustion /
            // route switching by the fixed no-progress limits; keep local counters neutral so a
            // later fallback to ordinary mode starts clean.
            reset()
            return LoopVerdict(false)
        }
        if (!success) {
            reset()
            return LoopVerdict(false)
        }
        if (tool !in MUTATING_TOOLS && tool !in SCROLL_TOOLS) return LoopVerdict(false)
        if (tool in SCROLL_TOOLS) {
            when (screenChanged) {
                true -> {
                    scrollNoProgress = 0
                    mutatingNoProgress = 0
                    recentScrollSignatures.clear()
                }
                false -> {
                    scrollNoProgress++
                    val scrollSignature = signature(tool, args)
                    recentScrollSignatures.addLast(scrollSignature)
                    while (recentScrollSignatures.size > signatureWindow) {
                        recentScrollSignatures.removeFirst()
                    }
                    detectScrollCycle()?.let { return LoopVerdict(true, it) }
                    val scrollOccurrences = recentScrollSignatures.count { it == scrollSignature }
                    if (scrollOccurrences >= SCROLL_REPEATED_SIGNATURE_LIMIT) {
                        return LoopVerdict(
                            true,
                            "检测到重复滑动「$tool」已出现 $scrollOccurrences 次且界面没有变化，已停止以避免循环。",
                        )
                    }
                }
                null -> Unit
            }
            if (scrollNoProgress >= scrollNoProgressLimit) {
                return LoopVerdict(true, "连续 $scrollNoProgress 步动作后界面没有变化，已停止以避免循环。")
            }
            return LoopVerdict(false)
        }

        when (screenChanged) {
            true -> {
                mutatingNoProgress = 0
                scrollNoProgress = 0
                recentScrollSignatures.clear()
            }
            false -> mutatingNoProgress++
            null -> Unit
        }
        val signature = signature(tool, args)
        recentSignatures.addLast(signature)
        while (recentSignatures.size > signatureWindow) recentSignatures.removeFirst()

        detectCycle()?.let { return LoopVerdict(true, it) }
        val occurrences = recentSignatures.count { it == signature }
        if (occurrences >= REPEATED_SIGNATURE_LIMIT) {
            return LoopVerdict(true, "检测到重复动作「$tool」已出现 $occurrences 次，已停止以避免循环。")
        }
        if (mutatingNoProgress >= mutatingNoProgressLimit) {
            return LoopVerdict(true, "连续 $mutatingNoProgress 步动作后界面没有变化，已停止以避免循环。")
        }
        return LoopVerdict(false)
    }

    private fun detectCycle(): String? = detectCycleIn(recentSignatures)

    private fun detectScrollCycle(): String? {
        val list = recentScrollSignatures.toList()
        for (period in 1..cycleMaxPeriod) {
            val doubled = period * 2
            if (list.size < doubled) continue
            val first = list.subList(list.size - doubled, list.size - period)
            val second = list.subList(list.size - period, list.size)
            if (first == second) {
                val names = second.joinToString(" → ") { it.substringBefore(':') }
                return "检测到重复动作循环（$names），界面没有变化，已停止以避免循环。"
            }
        }
        return null
    }

    private fun detectCycleIn(signatures: ArrayDeque<String>): String? {
        val list = signatures.toList()
        for (period in 1..cycleMaxPeriod) {
            val doubled = period * 2
            if (list.size < doubled) continue
            val first = list.subList(list.size - doubled, list.size - period)
            val second = list.subList(list.size - period, list.size)
            if (first == second) {
                val names = second.joinToString(" → ") { it.substringBefore(':') }
                return "检测到重复动作循环（$names），已停止以避免循环。"
            }
        }
        return null
    }

    companion object {
        const val DEFAULT_MUTATING_NO_PROGRESS_LIMIT = 3
        const val DEFAULT_SCROLL_NO_PROGRESS_LIMIT = 4
        const val DEFAULT_SIGNATURE_WINDOW = 8
        const val DEFAULT_CYCLE_MAX_PERIOD = 3
        const val REPEATED_SIGNATURE_LIMIT = 3
        const val SCROLL_REPEATED_SIGNATURE_LIMIT = 2
        val MUTATING_TOOLS: Set<String> = setOf("tap", "long_press", "type", "clear_text", "open_url", "set_toggle")
        val SCROLL_TOOLS: Set<String> = setOf("scroll", "swipe")

        /** Tool name plus stable canonical arguments, ignoring snapshotId. */
        fun signature(tool: String, args: JsonObject): String {
            val filtered = args.filterKeys { it != "snapshotId" }
            return tool + ":" + canonical(JsonObject(filtered))
        }

        private fun canonical(element: JsonElement): String = when (element) {
            is JsonObject -> element.keys.sorted().joinToString(prefix = "{", postfix = "}", separator = ",") { key ->
                JsonPrimitive(key).toString() + ":" + canonical(element.getValue(key))
            }
            is JsonArray -> element.joinToString(prefix = "[", postfix = "]", separator = ",") { canonical(it) }
            is JsonPrimitive -> element.toString()
            else -> element.toString()
        }
    }
}
