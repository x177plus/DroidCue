package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.safety.EffectiveTargetPolicy
import dev.droidcue.app.safety.RiskAssessment
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.RiskTarget
import kotlinx.serialization.json.JsonObject

/**
 * Normalizes an element label the same way in the Live snapshot and the execution re-check.
 * The full label is kept for identity (never truncated); UI summaries truncate separately.
 */
fun approvalElementLabel(rawLabel: String?, checkable: Boolean): String =
    rawLabel.orEmpty().replace('\n', ' ').trim().ifBlank { if (checkable) "开关" else "元素" }

/**
 * Canonical, untruncated identity of the element an approval is bound to (explicit element or the
 * control actually hit by a coordinate tap). Execution-time re-assessment recomputes the same
 * string from the fresh screen and rejects the approval when any semantic/attribute/geometry
 * field changed.
 */
fun elementIdentity(
    label: String,
    text: String,
    description: String,
    hint: String,
    viewId: String,
    className: String,
    bounds: String,
    checkable: Boolean,
    checked: Boolean,
    clickable: Boolean,
    longClickable: Boolean,
    scrollable: Boolean,
    editable: Boolean,
    enabled: Boolean,
): String = buildString {
    append("label=").append(label.replace('\n', ' ').trim()).append('\u0001')
    append("text=").append(text.trim()).append('\u0001')
    append("desc=").append(description.trim()).append('\u0001')
    append("hint=").append(hint.trim()).append('\u0001')
    append("id=").append(viewId).append('\u0001')
    append("cls=").append(className).append('\u0001')
    append("bounds=").append(bounds).append('\u0001')
    append("flags=")
        .append(if (checkable) '1' else '0')
        .append(if (checked) '1' else '0')
        .append(if (clickable) '1' else '0')
        .append(if (longClickable) '1' else '0')
        .append(if (scrollable) '1' else '0')
        .append(if (editable) '1' else '0')
        .append(if (enabled) '1' else '0')
}

/**
 * Recomputes the effective-target identity for a ScreenElement over the given node range
 * (Agent/Live shared policy). Execution passes `includeGesture = approval.gestureIdentityIncluded`
 * so approval and execution identities are constructed from the same gesture authorization scope.
 */
internal fun effectiveTargetForScreenElement(
    elements: List<ScreenElement>,
    target: ScreenElement,
    longPress: Boolean,
    toggle: Boolean,
    screenWidth: Int,
    screenHeight: Int,
    includeGesture: Boolean,
): EffectiveTargetPolicy.EffectiveTarget? {
    if (target.source == "ocr") return null
    val bounds = target.bounds ?: return null
    val riskTargets = elements.mapNotNull { e ->
        val b = e.bounds ?: return@mapNotNull null
        // B1: effective target/risk text uses every label field; conflict detection uses the
        // semantic label so an EditText placeholder hint alone never reads as a different control.
        RiskTarget(
            e.id, e.riskLabel, b.left, b.top, b.right, b.bottom, e.checkable, e.source, e.clickable,
            e.longClickable, e.semanticLabel,
        )
    }
    val explicit = RiskTarget(
        target.id, target.riskLabel, bounds.left, bounds.top, bounds.right, bounds.bottom,
        target.checkable, target.source, target.clickable, target.longClickable, target.semanticLabel,
    )
    return EffectiveTargetPolicy.resolveExplicitWithGesture(
        elements = riskTargets,
        target = explicit,
        longPress = longPress,
        toggle = toggle,
        screenWidth = screenWidth,
        screenHeight = screenHeight,
        includeGesture = includeGesture,
    )
}

internal fun screenElementIdentity(element: ScreenElement): String = elementIdentity(
    label = element.label,
    text = element.text,
    description = element.description,
    hint = element.hint,
    viewId = element.viewId,
    className = element.className,
    bounds = element.boundsText,
    checkable = element.checkable,
    checked = element.checked,
    clickable = element.clickable,
    longClickable = element.longClickable,
    scrollable = element.scrollable,
    editable = element.editable,
    enabled = element.enabled,
)

fun withoutSnapshotId(args: JsonObject): JsonObject =
    JsonObject(args.filterKeys { it != "snapshotId" })

/** Combines the snapshot element identity with the actual accepting control chain identity (H6). */
internal fun approvalTargetFingerprint(baseIdentity: String, effectiveIdentity: String): String =
    if (effectiveIdentity.isBlank()) baseIdentity else "$baseIdentity|effective=$effectiveIdentity"

/**
 * H6: stable page identity bound into approval signatures. It includes the ORIGINAL window
 * identity (window id/title/root class) so a same-package/same-layout new window or an in-window
 * page switch can never reuse a grant issued for another window.
 */
internal fun approvalPageIdentity(snapshot: UiSnapshot): String =
    "${snapshot.packageName}|${snapshot.windowPackages.joinToString(",")}|" +
        "${snapshot.windowIdentity}|${snapshot.fingerprint}"

/**
 * User approval granted in the Live bridge, bound to the exact tool call, full arguments,
 * target element, package and screen snapshot version that was assessed. The executor must
 * re-run SafetyGate and only proceed when this binding still matches.
 */
data class ExternalToolApproval(
    val callId: String,
    val tool: String,
    val arguments: JsonObject,
    val snapshotId: String,
    val fingerprint: String,
    val packageName: String,
    val elementId: Int?,
    val elementLabel: String?,
    val riskLevel: String,
    /** Full identity (attributes + geometry + label) of the explicit element or coordinate hit target. */
    val targetFingerprint: String = "",
    /** Snapshot element id of the actually hit control for coordinate actions. */
    val targetElementId: Int? = null,
    /**
     * Whether [targetFingerprint]'s effective identity was computed with the coordinate-gesture
     * acceptor included (approval side). Execution recomputes the identity with the same scope so
     * an element approved on an ALLOWED snapshot still matches a tree-only execution capture while
     * any real target/risk change keeps rejecting.
     */
    val gestureIdentityIncluded: Boolean = false,
    /** H6: original window identity (id/title/class) the approval was granted on. */
    val windowIdentity: String = "",
) {
    fun matches(
        callId: String,
        tool: String,
        arguments: JsonObject,
        targetPackage: String,
        snapshot: UiSnapshot,
        elementId: Int?,
        elementLabel: String?,
        riskLevel: String,
        targetFingerprint: String = "",
        targetElementId: Int? = null,
    ): Boolean {
        if (this.callId != callId) return false
        if (this.tool != tool) return false
        if (withoutSnapshotId(this.arguments) != withoutSnapshotId(arguments)) return false
        if (packageName != targetPackage) return false
        // H6: an approval is never reusable across windows, even in the same package/layout.
        if (windowIdentity.isNotBlank() || snapshot.windowIdentity.isNotBlank()) {
            if (windowIdentity != snapshot.windowIdentity) return false
        }
        // Snapshot binding is mandatory whenever the approved call was assessed against a
        // snapshot; snapshot-less navigation tools (launch_app/open_url with no readable screen)
        // still bind tool, full args and package.
        if (snapshotId.isNotBlank() || fingerprint.isNotBlank()) {
            if (snapshotId != snapshot.id || fingerprint != snapshot.fingerprint) return false
        }
        if (this.elementId != elementId) return false
        if ((this.elementLabel.orEmpty()) != (elementLabel.orEmpty())) return false
        if (this.targetFingerprint != targetFingerprint) return false
        if (this.targetElementId != targetElementId) return false
        return this.riskLevel == riskLevel
    }
}

/**
 * Pure execution-time gate. An external action that does not need confirmation runs normally;
 * one that does need confirmation requires a matching [approval] (no automatic approval).
 */
fun externalApprovalAllowsExecution(
    assessment: RiskAssessment,
    approval: ExternalToolApproval?,
    callId: String,
    tool: String,
    arguments: JsonObject,
    targetPackage: String,
    snapshot: UiSnapshot,
    elementId: Int?,
    elementLabel: String?,
    targetFingerprint: String = "",
    targetElementId: Int? = null,
): Boolean {
    if (!assessment.mustConfirm) return true
    if (approval == null) return false
    return approval.matches(
        callId = callId,
        tool = tool,
        arguments = arguments,
        targetPackage = targetPackage,
        snapshot = snapshot,
        elementId = elementId,
        elementLabel = elementLabel,
        // B2: bind ALL matched risk categories, not just the highest display level.
        riskLevel = assessment.riskSignature,
        targetFingerprint = targetFingerprint,
        targetElementId = targetElementId,
    )
}
