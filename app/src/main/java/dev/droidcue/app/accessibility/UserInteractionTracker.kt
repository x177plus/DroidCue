package dev.droidcue.app.accessibility

/** 供空闲约束判定使用的最新用户交互快照（时间均为单调 elapsedRealtime 毫秒）。 */
data class InteractionTrackingSnapshot(
    val available: Boolean,
    val lastInteractionAt: Long?,
    val trackingSince: Long,
)

/**
 * 由 DroidCue 无障碍服务记录的用户交互追踪（纯 Kotlin，时钟可注入，便于 JVM 单测）。
 *
 * - 所有时间戳统一使用单调 [elapsedMillis]（elapsedRealtime 语义），不受系统时间手动调整或校时影响。
 * - 只接受无障碍服务转发的用户交互类事件，忽略 DroidCue 自身包名。
 * - 自动化派发后的连带事件仅在「短窗口 + 同目标包名 + 允许的事件类型」都能对应时被忽略；
 *   无法归属的交互（包名/类型不匹配或缺少归属信息）保守按真实用户交互记录，避免自动化后
 *   用户立即接管被漏判为空闲。
 * - [trackingSince] 是本次服务连接/开始追踪的时间；从未观测到交互时用于判断追踪是否已覆盖
 *   一个完整阈值窗口（保守边界由 WorkflowConstraintPolicy 执行）。
 */
class UserInteractionTracker(
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val automationSuppressionMs: Long = DEFAULT_AUTOMATION_SUPPRESSION_MS,
) {
    @Volatile private var tracking: Boolean = false
    @Volatile private var lastInteractionAtElapsed: Long? = null
    @Volatile private var trackingSinceElapsed: Long = 0L
    @Volatile private var lastAutomationElapsed: Long = Long.MIN_VALUE
    @Volatile private var lastAutomationPackage: String? = null
    @Volatile private var lastAutomationEventTypes: Set<Int>? = null

    fun startTracking() {
        tracking = true
        trackingSinceElapsed = elapsedMillis()
        lastInteractionAtElapsed = null
        clearAutomationAttribution()
    }

    fun stopTracking() {
        tracking = false
        trackingSinceElapsed = 0L
        lastInteractionAtElapsed = null
        clearAutomationAttribution()
    }

    /**
     * 无障碍事件入口。[ownPackage] 表示事件来自 DroidCue 自身；[userInteractionType] 由服务按
     * 白名单事件类型计算（排除 TYPE_WINDOW_CONTENT_CHANGED 等刷新类事件）。
     */
    fun onAccessibilityEvent(
        ownPackage: Boolean,
        userInteractionType: Boolean,
        eventPackage: String? = null,
        eventType: Int? = null,
    ) {
        if (ownPackage || !userInteractionType) return
        if (!tracking) return
        if (isAutomationEcho(eventPackage, eventType)) return
        lastInteractionAtElapsed = elapsedMillis()
    }

    /** DroidCue 自身动作被系统接受（节点动作/手势/启动 App）时调用，记录目标窗口与事件类型关联。 */
    fun noteAutomationDispatch(
        targetPackage: String? = null,
        eventTypes: Set<Int>? = null,
    ) {
        lastAutomationElapsed = elapsedMillis()
        lastAutomationPackage = targetPackage?.trim()?.takeIf { it.isNotEmpty() }
        lastAutomationEventTypes = eventTypes?.takeIf { it.isNotEmpty() }
    }

    fun snapshot(available: Boolean): InteractionTrackingSnapshot =
        InteractionTrackingSnapshot(
            available = available && tracking,
            lastInteractionAt = lastInteractionAtElapsed,
            trackingSince = trackingSinceElapsed,
        )

    private fun isAutomationEcho(eventPackage: String?, eventType: Int?): Boolean {
        val last = lastAutomationElapsed
        if (last == Long.MIN_VALUE) return false
        val elapsed = elapsedMillis() - last
        if (elapsed !in 0 until automationSuppressionMs) return false
        // Only suppress when the event can be attributed to the automated dispatch: target window
        // must match, and when the dispatch recorded event types the event type must be allowed.
        // Anything uncertain is treated conservatively as a real user interaction.
        val expectedPackage = lastAutomationPackage ?: return false
        val actualPackage = eventPackage?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (actualPackage != expectedPackage) return false
        val expectedTypes = lastAutomationEventTypes
        if (expectedTypes != null) {
            val actualType = eventType ?: return false
            if (actualType !in expectedTypes) return false
        }
        return true
    }

    private fun clearAutomationAttribution() {
        lastAutomationElapsed = Long.MIN_VALUE
        lastAutomationPackage = null
        lastAutomationEventTypes = null
    }

    companion object {
        /** 自动化动作派发后抑制其连带事件的短窗口（M5: 从 1200ms 缩短，减少吞掉用户立即接管）。 */
        const val DEFAULT_AUTOMATION_SUPPRESSION_MS = 250L
    }
}
