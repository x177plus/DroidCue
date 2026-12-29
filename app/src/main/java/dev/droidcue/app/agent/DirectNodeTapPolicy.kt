package dev.droidcue.app.agent

/**
 * Narrow execution policy for an explicit, directly clickable, labeled tap target whose generic
 * effective-target assessment forced confirmation only because of overlapping/ancestor bounds
 * candidates (e.g. full-screen clickable page roots or ad banners under the target, or a
 * same-bounds label conflict). For this case the executor may skip that force-confirm ONLY when
 * it also restricts dispatch to a direct ACTION_CLICK on the target node itself (no actionable
 * ancestor fallback and no coordinate gesture), so no unlabeled/overlapping control can receive
 * the action. The original risk assessment (SafetyGate on the target's own label/risk text) still
 * runs and can still require confirmation; repairs, toggles, long-press and Live external calls
 * stay strict.
 */
object DirectNodeTapPolicy {
    fun allowsDirectNodeTap(
        actionName: String,
        label: String,
        clickable: Boolean,
        checkable: Boolean,
        editable: Boolean,
        boundsPresent: Boolean,
        repairRequested: Boolean,
        externalMode: Boolean,
    ): Boolean {
        if (actionName != "tap" || repairRequested || externalMode) return false
        if (!boundsPresent || !clickable || checkable || editable) return false
        return label.isNotBlank()
    }
}
