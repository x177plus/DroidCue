package dev.droidcue.app

import dev.droidcue.app.accessibility.UserInteractionTracker
import dev.droidcue.app.workflow.WorkflowConstraintPolicy
import dev.droidcue.app.workflow.WorkflowConstraintPolicy.Decision
import dev.droidcue.app.workflow.WorkflowConstraintPolicy.DeviceSnapshot
import dev.droidcue.app.workflow.WorkflowConstraintPolicy.FireRoute
import dev.droidcue.app.workflow.WorkflowMissedRunPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class WorkflowConstraintTest {
    private val now = 1_700_000_000_000L
    private val defaultThresholdSeconds = 60
    private val thresholdMs = defaultThresholdSeconds * 1000L

    private fun snapshot(
        isLocked: Boolean = false,
        isScreenInteractive: Boolean = true,
        isInCall: Boolean = false,
        gateHeld: Boolean = false,
        trackingAvailable: Boolean = true,
        lastInteractionAt: Long? = null,
        trackingSince: Long = now - thresholdMs,
        isCharging: Boolean = true,
        isWifiConnected: Boolean = true,
        at: Long = now,
    ) = DeviceSnapshot(
        isLocked = isLocked,
        isScreenInteractive = isScreenInteractive,
        isInCall = isInCall,
        gateHeld = gateHeld,
        interactionTrackingAvailable = trackingAvailable,
        lastInteractionAt = lastInteractionAt,
        trackingSince = trackingSince,
        now = at,
        isCharging = isCharging,
        isWifiConnected = isWifiConnected,
    )

    private fun evaluate(
        onlyWhenIdle: Boolean = false,
        idleThresholdSeconds: Int = defaultThresholdSeconds,
        requireCharging: Boolean = false,
        requireWifi: Boolean = false,
        snapshot: DeviceSnapshot,
    ): Decision = WorkflowConstraintPolicy.evaluate(
        onlyWhenIdle = onlyWhenIdle,
        idleThresholdSeconds = idleThresholdSeconds,
        requireCharging = requireCharging,
        requireWifi = requireWifi,
        snapshot = snapshot,
    )

    @Test
    fun noConstraintsAlwaysAllow() {
        val busy = snapshot(
            isInCall = true,
            gateHeld = true,
            trackingAvailable = false,
            isCharging = false,
            isWifiConnected = false,
        )
        assertEquals(Decision.Allow, evaluate(snapshot = busy))
    }

    @Test
    fun lockedOrScreenOffCountsAsIdle() {
        val locked = snapshot(isLocked = true, lastInteractionAt = now - 1000L)
        assertEquals(Decision.Allow, evaluate(onlyWhenIdle = true, snapshot = locked))

        val screenOff = snapshot(isScreenInteractive = false, lastInteractionAt = now - 1000L)
        assertEquals(Decision.Allow, evaluate(onlyWhenIdle = true, snapshot = screenOff))
    }

    @Test
    fun inCallIsBusyWhenOnlyWhenIdle() {
        val decision = evaluate(onlyWhenIdle = true, snapshot = snapshot(isInCall = true))
        assertEquals(Decision.Skip(WorkflowConstraintPolicy.REASON_CALL, "手机正在通话中"), decision)
    }

    @Test
    fun gateHeldIsBusyWithAnyConstraint() {
        val idleDecision = evaluate(onlyWhenIdle = true, snapshot = snapshot(gateHeld = true))
        assertEquals(WorkflowConstraintPolicy.REASON_BUSY, (idleDecision as Decision.Skip).reasonCode)

        val chargingDecision = evaluate(requireCharging = true, snapshot = snapshot(gateHeld = true))
        assertEquals(WorkflowConstraintPolicy.REASON_BUSY, (chargingDecision as Decision.Skip).reasonCode)
    }

    @Test
    fun recentInteractionInWindowIsBusy() {
        val decision = evaluate(
            onlyWhenIdle = true,
            snapshot = snapshot(lastInteractionAt = now - 59_999L),
        )
        assertEquals(WorkflowConstraintPolicy.REASON_INTERACTING, (decision as Decision.Skip).reasonCode)
        assertTrue(decision.message.contains("1分钟"))
    }

    @Test
    fun interactionExactlyAtWindowStartIsIdle() {
        val decision = evaluate(
            onlyWhenIdle = true,
            snapshot = snapshot(lastInteractionAt = now - thresholdMs),
        )
        assertEquals(Decision.Allow, decision)
    }

    @Test
    fun interactionOlderThanWindowIsIdle() {
        val decision = evaluate(
            onlyWhenIdle = true,
            snapshot = snapshot(lastInteractionAt = now - thresholdMs - 1L),
        )
        assertEquals(Decision.Allow, decision)
    }

    @Test
    fun brightScreenWithoutInteractionAfterFullWindowIsIdle() {
        val decision = evaluate(
            onlyWhenIdle = true,
            snapshot = snapshot(lastInteractionAt = null, trackingSince = now - thresholdMs),
        )
        assertEquals(Decision.Allow, decision)
    }

    @Test
    fun trackingStartedInsideWindowWithoutInteractionIsUnknownBusy() {
        val decision = evaluate(
            onlyWhenIdle = true,
            snapshot = snapshot(lastInteractionAt = null, trackingSince = now - thresholdMs + 1L),
        )
        assertEquals(WorkflowConstraintPolicy.REASON_IDLE_UNKNOWN, (decision as Decision.Skip).reasonCode)
        assertTrue(decision.message.contains("无法确认是否空闲"))
    }

    @Test
    fun unavailableInteractionTrackingIsUnknownBusy() {
        val decision = evaluate(
            onlyWhenIdle = true,
            snapshot = snapshot(trackingAvailable = false, lastInteractionAt = now - thresholdMs * 2),
        )
        assertEquals(WorkflowConstraintPolicy.REASON_IDLE_UNKNOWN, (decision as Decision.Skip).reasonCode)
    }

    @Test
    fun requireChargingSkipsWhenNotCharging() {
        val skipped = evaluate(requireCharging = true, snapshot = snapshot(isCharging = false))
        assertEquals(WorkflowConstraintPolicy.REASON_CHARGING, (skipped as Decision.Skip).reasonCode)
        assertEquals(Decision.Allow, evaluate(requireCharging = true, snapshot = snapshot(isCharging = true)))
    }

    @Test
    fun requireWifiSkipsWhenNotOnWifi() {
        val skipped = evaluate(requireWifi = true, snapshot = snapshot(isWifiConnected = false))
        assertEquals(WorkflowConstraintPolicy.REASON_WIFI, (skipped as Decision.Skip).reasonCode)
        assertEquals(Decision.Allow, evaluate(requireWifi = true, snapshot = snapshot(isWifiConnected = true)))
    }

    @Test
    fun multipleUnmetConstraintsUseFixedPriorityOrder() {
        val allBadCall = snapshot(
            isInCall = true,
            gateHeld = true,
            lastInteractionAt = now - 1000L,
            isCharging = false,
            isWifiConnected = false,
        )
        assertEquals(
            WorkflowConstraintPolicy.REASON_CALL,
            (evaluate(onlyWhenIdle = true, requireCharging = true, requireWifi = true, snapshot = allBadCall) as Decision.Skip).reasonCode,
        )

        val badBusy = allBadCall.copy(isInCall = false)
        assertEquals(
            WorkflowConstraintPolicy.REASON_BUSY,
            (evaluate(onlyWhenIdle = true, requireCharging = true, requireWifi = true, snapshot = badBusy) as Decision.Skip).reasonCode,
        )

        val badIdle = allBadCall.copy(isInCall = false, gateHeld = false)
        assertEquals(
            WorkflowConstraintPolicy.REASON_INTERACTING,
            (evaluate(onlyWhenIdle = true, requireCharging = true, requireWifi = true, snapshot = badIdle) as Decision.Skip).reasonCode,
        )

        val badCharging = snapshot(isCharging = false, isWifiConnected = false)
        assertEquals(
            WorkflowConstraintPolicy.REASON_CHARGING,
            (evaluate(requireCharging = true, requireWifi = true, snapshot = badCharging) as Decision.Skip).reasonCode,
        )
    }

    @Test
    fun thresholdIsClampedToSupportedRangeAndPresetsAreNearest() {
        assertEquals(30, WorkflowConstraintPolicy.clampIdleThresholdSeconds(5))
        assertEquals(600, WorkflowConstraintPolicy.clampIdleThresholdSeconds(9999))
        assertEquals(60, WorkflowConstraintPolicy.DEFAULT_IDLE_THRESHOLD_SECONDS)
        assertEquals(listOf(30, 60, 120, 300, 600), WorkflowConstraintPolicy.IDLE_THRESHOLD_PRESETS)
        assertEquals(0, WorkflowConstraintPolicy.nearestIdleThresholdPresetIndex(30))
        assertEquals(1, WorkflowConstraintPolicy.nearestIdleThresholdPresetIndex(60))
        assertEquals(1, WorkflowConstraintPolicy.nearestIdleThresholdPresetIndex(59))
        assertEquals(4, WorkflowConstraintPolicy.nearestIdleThresholdPresetIndex(600))
    }

    @Test
    fun skipNotificationUsesUnifiedTitleReasonNameAndTime() {
        val scheduledAt = Calendar.getInstance().apply {
            clear()
            set(2026, 0, 15, 8, 0, 0)
        }.timeInMillis
        val skip = Decision.Skip(WorkflowConstraintPolicy.REASON_WIFI, "未连接 Wi-Fi")
        val content = WorkflowConstraintPolicy.notificationContent("wf_wifi", "夜间同步", scheduledAt, skip)
        assertEquals("DroidCue · 定时流程未执行", content.title)
        assertTrue(content.text.contains("夜间同步"))
        assertTrue(content.text.contains("01-15 08:00"))
        assertTrue(content.text.contains("未连接 Wi-Fi"))
        assertTrue(content.text.contains("立即执行"))
        assertEquals(WorkflowMissedRunPolicy.notificationId("wf_wifi"), content.id)
        assertNotEquals(
            WorkflowMissedRunPolicy.notificationId("wf_wifi"),
            WorkflowMissedRunPolicy.notificationId("wf_other"),
        )
    }

    @Test
    fun auditSummaryCarriesReasonCodeNameAndTime() {
        val scheduledAt = Calendar.getInstance().apply {
            clear()
            set(2026, 0, 15, 8, 0, 0)
        }.timeInMillis
        val skip = Decision.Skip(WorkflowConstraintPolicy.REASON_CHARGING, "手机未在充电")
        val summary = WorkflowConstraintPolicy.auditSummary("夜间同步", scheduledAt, skip)
        assertTrue(summary.contains("夜间同步"))
        assertTrue(summary.contains("01-15 08:00"))
        assertTrue(summary.contains(WorkflowConstraintPolicy.REASON_CHARGING))
        assertTrue(summary.contains("手机未在充电"))
    }

    @Test
    fun retryRoutesBypassConstraintsButNormalFireDoesNot() {
        assertEquals(
            FireRoute.SCHEDULED,
            WorkflowConstraintPolicy.resolveFireRoute(WorkflowMissedRunPolicy.ACTION_RUN_WORKFLOW, false, false),
        )
        assertEquals(
            FireRoute.MISSED_RETRY,
            WorkflowConstraintPolicy.resolveFireRoute(WorkflowMissedRunPolicy.ACTION_MISSED_RETRY, false, false),
        )
        assertEquals(
            FireRoute.MISSED_RETRY,
            WorkflowConstraintPolicy.resolveFireRoute(WorkflowMissedRunPolicy.ACTION_RUN_WORKFLOW, true, false),
        )
        assertEquals(
            FireRoute.CONSTRAINT_RETRY,
            WorkflowConstraintPolicy.resolveFireRoute(WorkflowConstraintPolicy.ACTION_CONSTRAINT_RETRY, false, true),
        )
        assertEquals(
            FireRoute.CONSTRAINT_RETRY,
            WorkflowConstraintPolicy.resolveFireRoute(WorkflowMissedRunPolicy.ACTION_RUN_WORKFLOW, false, true),
        )
        assertEquals(
            FireRoute.IGNORE,
            WorkflowConstraintPolicy.resolveFireRoute("android.intent.action.BOOT_COMPLETED", false, false),
        )
    }

    @Test
    fun trackerUsesElapsedRealtimeAndConservativeAutomationAttribution() {
        var elapsed = 0L
        val tracker = UserInteractionTracker(
            elapsedMillis = { elapsed },
            automationSuppressionMs = 1_000L,
        )
        assertFalse(tracker.snapshot(available = true).available)

        tracker.startTracking()
        val started = tracker.snapshot(available = true)
        assertTrue(started.available)
        assertEquals(0L, started.trackingSince)

        // Own package and non-interaction events (e.g. content changed) are ignored.
        tracker.onAccessibilityEvent(ownPackage = true, userInteractionType = true, eventPackage = "com.a", eventType = 1)
        tracker.onAccessibilityEvent(ownPackage = false, userInteractionType = false, eventPackage = "com.a", eventType = 1)
        assertNull(tracker.snapshot(available = true).lastInteractionAt)

        // Real user interaction is recorded using monotonic elapsed millis.
        elapsed = 10_000L
        tracker.onAccessibilityEvent(ownPackage = false, userInteractionType = true, eventPackage = "com.a", eventType = 1)
        assertEquals(10_000L, tracker.snapshot(available = true).lastInteractionAt)

        // Automation echo is suppressed only when package + event type are attributable.
        elapsed = 15_000L
        tracker.noteAutomationDispatch(targetPackage = "com.a", eventTypes = setOf(1))
        elapsed = 15_100L
        tracker.onAccessibilityEvent(ownPackage = false, userInteractionType = true, eventPackage = "com.a", eventType = 1)
        assertEquals(10_000L, tracker.snapshot(available = true).lastInteractionAt)

        // Different event type or target window cannot be attributed -> conservative user interaction.
        tracker.onAccessibilityEvent(ownPackage = false, userInteractionType = true, eventPackage = "com.a", eventType = 2)
        assertEquals(15_100L, tracker.snapshot(available = true).lastInteractionAt)
        elapsed = 15_200L
        tracker.onAccessibilityEvent(ownPackage = false, userInteractionType = true, eventPackage = "com.b", eventType = 1)
        assertEquals(15_200L, tracker.snapshot(available = true).lastInteractionAt)

        // After the suppression window even the same package/type is a real user interaction.
        elapsed = 16_100L
        tracker.onAccessibilityEvent(ownPackage = false, userInteractionType = true, eventPackage = "com.a", eventType = 1)
        assertEquals(16_100L, tracker.snapshot(available = true).lastInteractionAt)

        // M5: the default window is shortened; a user click 300ms after an automation dispatch in
        // the same package/type is no longer swallowed as an automation echo.
        var t = 0L
        val shortWindow = UserInteractionTracker(elapsedMillis = { t })
        shortWindow.startTracking()
        shortWindow.noteAutomationDispatch(targetPackage = "com.a", eventTypes = setOf(1))
        t = 300L
        shortWindow.onAccessibilityEvent(ownPackage = false, userInteractionType = true, eventPackage = "com.a", eventType = 1)
        assertEquals(300L, shortWindow.snapshot(available = true).lastInteractionAt)
        assertTrue(UserInteractionTracker.DEFAULT_AUTOMATION_SUPPRESSION_MS <= 300L)

        // Unknown target package is never suppressed (cannot attribute -> conservative).
        t = 400L
        shortWindow.noteAutomationDispatch(targetPackage = null, eventTypes = setOf(1))
        t = 450L
        shortWindow.onAccessibilityEvent(ownPackage = false, userInteractionType = true, eventPackage = "com.a", eventType = 1)
        assertEquals(450L, shortWindow.snapshot(available = true).lastInteractionAt)

        // Disconnected tracking reports unavailable.
        tracker.stopTracking()
        assertFalse(tracker.snapshot(available = true).available)
        assertEquals(0L, tracker.snapshot(available = true).trackingSince)
    }
}
