package dev.droidcue.app.record

import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.WorkflowStep
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

data class RecordedElementInfo(
    val text: String = "",
    val contentDescription: String = "",
    val resourceId: String = "",
    val bounds: String = "",
    val source: String = "tree",
)

/**
 * Deterministic conversion of an agent tool call that is about to execute into a workflow step candidate.
 * Pure JVM (no Android imports) so it can be unit tested. Returns null for actions that cannot be replayed
 * deterministically (clear_text, wait, wait_for, finish, open_url, unknown, or missing target data).
 */
object RecordedStepBuilder {
    private val SCROLL_DIRECTIONS = setOf("up", "down", "back", "forward")
    private val PRESS_KEYS = setOf("back", "home", "recents", "notifications")

    fun selectorFromElement(element: RecordedElementInfo): Selector? {
        val text = element.text.trim().takeIf { it.isNotEmpty() }
        val description = element.contentDescription.trim().takeIf { it.isNotEmpty() }
        val resourceId = element.resourceId.trim().takeIf { it.isNotEmpty() }
        val bounds = element.bounds.trim().takeIf { it.isNotEmpty() }
        if (text == null && description == null && resourceId == null && bounds == null) return null
        return Selector(
            text = text,
            resourceId = resourceId,
            contentDescription = description,
            bounds = bounds,
        )
    }

    fun coordinateSelector(xNorm: Double?, yNorm: Double?, screenWidth: Int, screenHeight: Int): Selector? {
        if (xNorm == null || yNorm == null || screenWidth <= 0 || screenHeight <= 0) return null
        val px = (xNorm / 1000.0 * screenWidth).toFloat().coerceIn(0f, screenWidth - 1f).roundToInt()
        val py = (yNorm / 1000.0 * screenHeight).toFloat().coerceIn(0f, screenHeight - 1f).roundToInt()
        return Selector(bounds = Selector.bounds(px, py, px, py))
    }

    /** Maps a normalized agent swipe gesture to a scroll direction. Finger up = scroll down. */
    fun swipeDirection(x1: Double, y1: Double, x2: Double, y2: Double): String? {
        val dx = x2 - x1
        val dy = y2 - y1
        if (abs(dx) < 1e-6 && abs(dy) < 1e-6) return null
        return if (abs(dy) >= abs(dx)) {
            if (dy < 0) "down" else "up"
        } else {
            if (dx < 0) "forward" else "back"
        }
    }

    fun build(
        tool: String,
        args: JsonObject,
        packageName: String,
        screenWidth: Int,
        screenHeight: Int,
        element: RecordedElementInfo?,
        actionSummary: String,
        /** FR-W16 H13/H14: repair drafts must reject non-replayable gestures/parameters. */
        strictRepairReplay: Boolean = false,
    ): WorkflowStep? {
        val pkg = packageName.trim().takeIf { it.isNotEmpty() }
        val label = actionSummary
        return when (tool) {
            "tap", "long_press" -> {
                val target = element?.let { selectorFromElement(it) }
                    ?: coordinateSelector(args.number("x"), args.number("y"), screenWidth, screenHeight)
                target?.let {
                    WorkflowStep(type = tool, label = label, packageName = pkg, target = it)
                }
            }
            "set_toggle" -> {
                val target = element?.let { selectorFromElement(it) } ?: return null
                val value = args.bool("value")
                if (strictRepairReplay && value == null) return null
                WorkflowStep(
                    type = "set_toggle",
                    label = label,
                    packageName = pkg,
                    target = target,
                    value = value,
                )
            }
            "type" -> {
                val target = element?.let { selectorFromElement(it) } ?: return null
                val text = args.str("text").orEmpty()
                if (text.isEmpty()) return null
                WorkflowStep(type = "type", label = label, packageName = pkg, target = target, text = text)
            }
            "launch_app" -> {
                val targetPackage = args.str("package").orEmpty().trim()
                if (targetPackage.isEmpty()) return null
                WorkflowStep(type = "launch_app", label = label, packageName = targetPackage)
            }
            "scroll" -> {
                val direction = args.str("direction")?.trim()?.lowercase() ?: "down"
                if (direction !in SCROLL_DIRECTIONS) return null
                val container = element?.let { selectorFromElement(it) }
                if (strictRepairReplay && container == null) return null
                WorkflowStep(
                    type = "scroll",
                    label = label,
                    packageName = pkg,
                    target = container,
                    direction = direction,
                )
            }
            "swipe" -> {
                // H13: a direction-only swipe is not equivalent to the original trajectory/duration.
                if (strictRepairReplay) return null
                val x1 = args.number("x1") ?: 500.0
                val y1 = args.number("y1") ?: 700.0
                val x2 = args.number("x2") ?: 500.0
                val y2 = args.number("y2") ?: 300.0
                val direction = swipeDirection(x1, y1, x2, y2) ?: return null
                WorkflowStep(type = "swipe", label = label, packageName = pkg, direction = direction)
            }
            "press_key" -> {
                val key = args.str("key")?.trim()?.lowercase() ?: "back"
                if (key !in PRESS_KEYS) return null
                WorkflowStep(type = "press_key", label = label, packageName = pkg, key = key)
            }
            else -> null
        }
    }
}

private fun JsonObject.str(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.number(name: String): Double? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

private fun JsonObject.bool(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }
