package dev.droidcue.app.agent

import dev.droidcue.app.service.OverlayRect
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Controls DroidCue's own floating overlay (the live/task status bar). The overlay is a
 * first-party window, not part of the target app's accessibility tree: synthetic tap/swipe
 * gestures cannot drag it (and the overlay is suppressed during automation), so natural-language
 * collapse/expand requests must use this dedicated host control instead of screen gestures.
 */
object OverlayControlPolicy {
    const val TOOL_NAME = "overlay_control"
    const val ACTION_COLLAPSE = "collapse"
    const val ACTION_EXPAND = "expand"

    val ACTIONS: List<String> = listOf(ACTION_COLLAPSE, ACTION_EXPAND)

    fun action(args: JsonObject): String? =
        (args["action"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf { it in ACTIONS }

    fun semanticError(args: JsonObject): String? =
        if (action(args) == null) "overlay_control 的 action 必须为 collapse 或 expand" else null

    fun actionSummary(action: String): String = when (action) {
        ACTION_COLLAPSE -> "把悬浮窗上滑收起并贴到屏幕边缘"
        ACTION_EXPAND -> "展开悬浮窗"
        else -> TOOL_NAME
    }

    fun successSummary(action: String): String = when (action) {
        ACTION_COLLAPSE -> "已把悬浮窗上滑收起并贴到屏幕顶部边缘"
        ACTION_EXPAND -> "已展开悬浮窗"
        else -> "悬浮窗状态已更新"
    }

    fun confirmPendingMessage(action: String): String = when (action) {
        ACTION_COLLAPSE -> "当前正在等待确认，无法收起悬浮窗；请先处理确认弹窗"
        else -> "当前正在等待确认，无法展开悬浮窗；请先处理确认弹窗"
    }

    fun unavailableMessage(): String = "悬浮窗控制器不可用，无法调整悬浮窗"

    /**
     * Direct-vision overlay recovery collapses the overlay and then still has to dispatch the
     * target tap: both actions must fit the remaining action budget before collapsing.
     */
    fun canSpendCollapseAndTap(actionCount: Int, maxActions: Int): Boolean =
        actionCount >= 0 && maxActions >= 2 && actionCount + 2 <= maxActions
}

/** Minimal host-side edge-collapse capability; implemented by TaskOverlayController and fakeable in tests. */
fun interface OverlayEdgeControl {
    /** Returns false only when the overlay is currently showing a confirmation bar that must stay visible. */
    suspend fun setEdgeCollapsed(collapse: Boolean): Boolean

    /** Current overlay window bounds in screen pixels, or null when no overlay is shown. */
    fun overlayBoundsOnScreen(): OverlayRect? = null
}
