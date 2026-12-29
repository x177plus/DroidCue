package dev.droidcue.app.workflow

import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScrollGesturePolicy
import dev.droidcue.app.safety.SwipeIntent

/**
 * B3: repair coordinate gestures reuse the Workflow full-range landing-point assessment (the same
 * collectNodes range as execution, never the 120-element snapshot summary cap) and bind
 * approvedTargets / requireUnidentifiedPoint / gesture risk before dispatch.
 */
/** H14: deterministic set_toggle replay must be idempotent by value (never flip an already-set switch). */
enum class ToggleReplayDecision { NOOP, CLICK, REFUSE }

object WorkflowToggleReplayPolicy {
    fun decide(currentChecked: Boolean?, checkable: Boolean, desired: Boolean?): ToggleReplayDecision = when {
        desired == null -> ToggleReplayDecision.CLICK
        !checkable || currentChecked == null -> ToggleReplayDecision.REFUSE
        currentChecked == desired -> ToggleReplayDecision.NOOP
        else -> ToggleReplayDecision.CLICK
    }

    fun isAlreadyDesired(currentChecked: Boolean?, desired: Boolean?): Boolean =
        currentChecked != null && desired != null && currentChecked == desired
}

object WorkflowRepairLiveRiskPolicy {
    fun riskTargetsOf(elements: List<ScreenElement>): List<RiskTarget> = elements.mapNotNull { e ->
        val b = e.bounds ?: return@mapNotNull null
        RiskTarget(
            e.id, e.riskLabel, b.left, b.top, b.right, b.bottom, e.checkable, e.source, e.clickable,
            e.longClickable, e.semanticLabel,
        )
    }

    fun assessCoordinateTap(
        original: WorkflowStep,
        policy: WorkflowPolicy,
        snapshot: UiSnapshot,
        liveElements: List<ScreenElement>,
        xNorm: Double,
        yNorm: Double,
        settings: AppSettings,
        safetyGate: SafetyGate,
    ): WorkflowRisk = assessPoint(
        original, policy, snapshot, liveElements, xNorm, yNorm, "tap", settings, safetyGate,
    )

    fun assessCoordinateTapTargets(
        original: WorkflowStep,
        policy: WorkflowPolicy,
        snapshot: UiSnapshot,
        riskTargets: List<RiskTarget>,
        xNorm: Double,
        yNorm: Double,
        settings: AppSettings,
        safetyGate: SafetyGate,
    ): WorkflowRisk {
        val px = (xNorm / 1000.0 * snapshot.width).toFloat()
        val py = (yNorm / 1000.0 * snapshot.height).toFloat()
        return WorkflowTargetPolicy.assessPointTargets(
            workflow = WorkflowDefinition(id = "wf_repair", name = "repair", policy = policy),
            step = original.copy(type = "tap"),
            snapshot = snapshot,
            riskTargets = riskTargets,
            centerPx = px to py,
            settings = settings,
            targetPackage = snapshot.packageName,
            safetyGate = safetyGate,
        )
    }

    fun assessCoordinateLongPress(
        original: WorkflowStep,
        policy: WorkflowPolicy,
        snapshot: UiSnapshot,
        liveElements: List<ScreenElement>,
        xNorm: Double,
        yNorm: Double,
        settings: AppSettings,
        safetyGate: SafetyGate,
    ): WorkflowRisk = assessPoint(
        original, policy, snapshot, liveElements, xNorm, yNorm, "long_press", settings, safetyGate,
    )

    private fun assessPoint(
        original: WorkflowStep,
        policy: WorkflowPolicy,
        snapshot: UiSnapshot,
        liveElements: List<ScreenElement>,
        xNorm: Double,
        yNorm: Double,
        actionType: String,
        settings: AppSettings,
        safetyGate: SafetyGate,
    ): WorkflowRisk {
        val px = (xNorm / 1000.0 * snapshot.width).toFloat()
        val py = (yNorm / 1000.0 * snapshot.height).toFloat()
        val synthetic = original.copy(type = actionType)
        val workflow = WorkflowDefinition(id = "wf_repair", name = "repair", policy = policy)
        return WorkflowTargetPolicy.assessPointFallback(
            workflow = workflow,
            step = synthetic,
            snapshot = snapshot,
            liveElements = liveElements,
            centerPx = px to py,
            settings = settings,
            targetPackage = snapshot.packageName,
            safetyGate = safetyGate,
        )
    }

    fun classifySwipe(
        liveElements: List<ScreenElement>,
        x1: Double,
        y1: Double,
        x2: Double,
        y2: Double,
        durationMs: Int?,
        snapshot: UiSnapshot,
    ): SwipeIntent = ActionRiskPolicy.classifySwipe(
        riskTargetsOf(liveElements),
        x1,
        y1,
        x2,
        y2,
        durationMs,
        snapshot.width,
        snapshot.height,
    )

    /** Uses the exact same normalized trajectory/duration the service dispatches (ScrollGesturePolicy). */
    fun classifyScrollTouch(
        liveElements: List<ScreenElement>,
        direction: String,
        snapshot: UiSnapshot,
    ): SwipeIntent {
        val gesture = ScrollGesturePolicy.gesture(direction)
        return ActionRiskPolicy.classifySwipe(
            riskTargetsOf(liveElements),
            gesture.x1Norm,
            gesture.y1Norm,
            gesture.x2Norm,
            gesture.y2Norm,
            gesture.durationMs.toInt(),
            snapshot.width,
            snapshot.height,
        )
    }
}
