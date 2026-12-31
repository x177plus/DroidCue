package dev.droidcue.app.accessibility

import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.PointActionKind
import dev.droidcue.app.safety.RiskTarget

/** Screen-space bounds independent of Android's Rect so the resolver can run in JVM tests. */
data class ElementBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

/**
 * Shared fail-closed approval constraint (B2/H7): an empty approved-target set NEVER authorizes a
 * real node/coordinate action. Callers must distinguish "no candidate constraint needed" from
 * "constraint required but the target was not resolved" (the latter must refuse).
 */
object ApprovedTargetPolicy {
    fun allows(live: ElementTargetSpec, approved: List<ElementTargetSpec>): Boolean =
        approved.isNotEmpty() && ElementTargetResolver.matchesApproved(live, approved)

    /**
     * Re-anchors approved target specs to the current live bounds of the SAME semantic target.
     * Used only for ordinary fast-dispatch actions from an unsettled/animated observation: the
     * semantic identity (view-id/class/package/full label/flags) must match a unique live node
     * in the target node chain; moved bounds are then taken from that live node so node/gesture
     * approval checks and point constraints use the current rectangle. Ambiguous or missing live
     * matches keep the old bounds (and therefore fail the subsequent approval check closed).
     */
    fun rebaseApprovedToLive(
        liveChain: List<ElementTargetSpec>,
        approved: List<ElementTargetSpec>,
    ): List<ElementTargetSpec> {
        if (approved.isEmpty() || liveChain.isEmpty()) return approved
        return approved.map { candidate ->
            val matches = liveChain.filter { live -> sameSemanticsIgnoringBounds(live, candidate) }
            if (matches.size == 1) candidate.copy(bounds = matches[0].bounds) else candidate
        }
    }

    private fun sameSemanticsIgnoringBounds(
        live: ElementTargetSpec,
        candidate: ElementTargetSpec,
    ): Boolean {
        if (candidate.viewId != live.viewId) return false
        if (candidate.className != live.className) return false
        if (candidate.packageName != live.packageName) return false
        if (!candidate.volatileObservedText) {
            if (candidate.text.trim() != live.text.trim()) return false
            if (candidate.description.trim() != live.description.trim()) return false
            if (candidate.hint.trim() != live.hint.trim()) return false
            if (candidate.labelHint.trim() != live.labelHint.trim()) return false
        }
        if (candidate.checkable != live.checkable) return false
        if (candidate.clickable != live.clickable) return false
        if (candidate.longClickable != live.longClickable) return false
        if (candidate.scrollable != live.scrollable) return false
        if (candidate.editable != live.editable) return false
        if (candidate.enabled != live.enabled) return false
        if (candidate.windowIdentity.isNotBlank() &&
            candidate.windowIdentity != live.windowIdentity
        ) return false
        return true
    }

    /** Indices of the actionable node chain (self + ancestors) that are part of the approved set. */
    fun approvedActionableIndices(
        chain: List<ElementTargetSpec>,
        approved: List<ElementTargetSpec>,
        longPress: Boolean,
    ): List<Int> {
        if (approved.isEmpty()) return emptyList()
        return chain.indices.filter { index ->
            val spec = chain[index]
            val actionable = if (longPress) spec.longClickable == true
            else (spec.clickable == true || spec.checkable == true)
            actionable && ElementTargetResolver.matchesApproved(spec, approved)
        }
    }

    /**
     * B2/H7 dispatch-time point constraint, shared with the assessment policy: resolves the point
     * hit with the SAME action-kind rules ([ActionRiskPolicy.classifyPoint]) and requires it to
     * match one of the approved target specs (bounds, flags and label), or be an explicitly
     * approved unlabeled candidate covering the point. An empty approved set never authorizes a
     * coordinate gesture.
     */
    fun pointMatchesApproved(
        x: Float,
        y: Float,
        screenWidth: Int,
        screenHeight: Int,
        targets: List<RiskTarget>,
        approved: List<ElementTargetSpec>,
        actionKind: PointActionKind = PointActionKind.TAP,
    ): Boolean {
        if (approved.isEmpty() || screenWidth <= 0 || screenHeight <= 0) return false
        val intent = ActionRiskPolicy.classifyPoint(
            targets,
            x.toDouble() / screenWidth * 1000.0,
            y.toDouble() / screenHeight * 1000.0,
            screenWidth,
            screenHeight,
            actionKind,
        )
        val hit = intent.target
        if (hit != null) {
            val hitLabel = hit.label.replace('\n', ' ').trim()
            return approved.any { spec ->
                val b = spec.bounds ?: return@any false
                b.left == hit.left && b.top == hit.top && b.right == hit.right && b.bottom == hit.bottom &&
                    spec.checkable == hit.checkable &&
                    spec.clickable == hit.clickable &&
                    spec.longClickable == hit.longClickable &&
                    specLabelOf(spec) == hitLabel
            }
        }
        return approved.any { spec ->
            val b = spec.bounds ?: return@any false
            specLabelOf(spec).isBlank() &&
                x >= b.left && x <= b.right && y >= b.top && y <= b.bottom
        }
    }
}

/** Minimal attribute view of a snapshot element / live accessibility node used for strict matching. */
data class ElementTargetSpec(
    val bounds: ElementBounds? = null,
    val viewId: String = "",
    val text: String = "",
    val description: String = "",
    val hint: String = "",
    val labelHint: String = "",
    val className: String = "",
    val checkable: Boolean? = null,
    val checked: Boolean? = null,
    val clickable: Boolean? = null,
    val longClickable: Boolean? = null,
    val scrollable: Boolean? = null,
    val editable: Boolean? = null,
    val enabled: Boolean? = null,
    val packageName: String = "",
    /** B-02/H-02: window + form context/initial text of the observed input receiver. */
    val windowIdentity: String = "",
    val formContext: String = "",
    val initialText: String = "",
    /** Dynamic-page volatile observed text; only structural fields are compared. */
    val volatileObservedText: Boolean = false,
)

internal fun specLabelOf(spec: ElementTargetSpec): String =
    spec.text.trim().ifBlank { spec.description.trim() }.ifBlank { spec.hint.trim() }.ifBlank { spec.labelHint.trim() }

sealed interface ElementResolveResult {
    data class Unique(val index: Int) : ElementResolveResult
    data object NotFound : ElementResolveResult
    data object Ambiguous : ElementResolveResult
}

/**
 * Resolves a snapshot element to exactly one live accessibility node (B1).
 *
 * Identity is semantic, not just geometry: bounds, resource id, full label sources (text,
 * description, hint, inferred labelHint), class, package, editability/checkability and the
 * clickable/enabled/long-clickable/scrollable attributes must all still match the approved
 * snapshot element. Ambiguous or missing matches are refused instead of falling back to the first
 * node with the same resource id.
 */
object ElementTargetResolver {
    /**
     * Pre-filter predicate shared by the live node scan and [resolve]: when [allowBoundsChange]
     * is true the lookup must not drop moved/IME-resized candidates before the resolver runs.
     */
    fun boundsMatchForLookup(
        targetBounds: ElementBounds?,
        candidateBounds: ElementBounds?,
        allowBoundsChange: Boolean,
    ): Boolean {
        if (targetBounds == null) return true
        if (allowBoundsChange) return true
        return candidateBounds == targetBounds
    }

    /**
     * @param allowBoundsChange when true (used after focus/IME may legitimately resize/reposition
     * the SAME input) the bounds equality check is skipped and semantic anchors decide identity;
     * uniqueness is still required, so two indistinguishable fields stay Ambiguous (B3).
     */
    fun resolve(
        target: ElementTargetSpec,
        candidates: List<ElementTargetSpec>,
        allowBoundsChange: Boolean = false,
    ): ElementResolveResult {
        val bounds = target.bounds
        val ignoreBounds = allowBoundsChange && bounds != null
        val base: List<Int> = if (bounds != null && !ignoreBounds) {
            if (bounds.width <= 0 || bounds.height <= 0) return ElementResolveResult.NotFound
            candidates.indices.filter { boundsMatchForLookup(bounds, candidates[it].bounds, false) }
        } else {
            val hasAnchor = target.viewId.isNotBlank() || target.text.isNotBlank() ||
                target.description.isNotBlank() || target.labelHint.isNotBlank()
            if (!hasAnchor) {
                if (!ignoreBounds) return ElementResolveResult.NotFound
                // Input identity after an action has no label anchors (text/description are
                // intentionally cleared); fall back to class + package + editability so an IME
                // layout change still resolves the same unique field, refusing ambiguity.
                candidates.indices.filter { index ->
                    val c = candidates[index]
                    (target.className.isBlank() || c.className.isBlank() || target.className == c.className) &&
                        (target.packageName.isBlank() || c.packageName.isBlank() || target.packageName == c.packageName) &&
                        (target.editable == null || c.editable == null || target.editable == c.editable)
                }
            } else {
                candidates.indices.filter { index ->
                    val c = candidates[index]
                    (target.viewId.isNotBlank() && c.viewId == target.viewId) ||
                        (target.text.isNotBlank() && c.text.trim() == target.text.trim()) ||
                        (target.description.isNotBlank() && c.description.trim() == target.description.trim()) ||
                        (target.labelHint.isNotBlank() && c.labelHint.trim() == target.labelHint.trim())
                }
            }
        }
        if (base.isEmpty()) return ElementResolveResult.NotFound
        val compatible = base.filter { compatible(target, candidates[it], ignoreBounds) }
        if (compatible.isEmpty()) return ElementResolveResult.NotFound
        if (compatible.size == 1) return ElementResolveResult.Unique(compatible[0])
        val scored = compatible.map { index -> index to matchScore(target, candidates[index]) }
        val max = scored.maxOf { it.second }
        val best = scored.filter { it.second == max }.map { it.first }
        // Prefer a unique exact resource-id + bounds match; otherwise refuse to guess.
        if (best.size == 1) return ElementResolveResult.Unique(best[0])
        val exactId = best.filter { target.viewId.isNotBlank() && candidates[it].viewId == target.viewId }
        return if (exactId.size == 1) ElementResolveResult.Unique(exactId[0]) else ElementResolveResult.Ambiguous
    }

    private fun compatible(
        target: ElementTargetSpec,
        candidate: ElementTargetSpec,
        ignoreBounds: Boolean = false,
    ): Boolean {
        if (target.packageName.isNotBlank() && candidate.packageName.isNotBlank() &&
            target.packageName != candidate.packageName
        ) return false
        if (target.className.isNotBlank() && candidate.className.isNotBlank() &&
            target.className != candidate.className
        ) return false
        // B-02/H-02: input receivers in another window/form context are a different target.
        if (target.windowIdentity.isNotBlank() &&
            (candidate.windowIdentity.isBlank() || target.windowIdentity != candidate.windowIdentity)
        ) return false
        if (target.formContext.isNotBlank()) {
            if (candidate.formContext.isBlank()) return false
            val sameForm = if (ignoreBounds) {
                // Post-dispatch/IME layout shift may change receiver or ancestor bounds (e.g. an
                // AutoCompleteTextView shrinks when the search button/IME appears). Keep the
                // structural form identity (class/viewId/package/flags) and ignore only bounds.
                formContextWithoutBounds(target.formContext) == formContextWithoutBounds(candidate.formContext)
            } else {
                target.formContext == candidate.formContext
            }
            if (!sameForm) return false
        }
        if (!ignoreBounds && target.bounds != null && candidate.bounds != target.bounds) return false
        if (target.viewId.isNotBlank() && candidate.viewId != target.viewId) return false
        if (!target.volatileObservedText) {
            if (target.text.isNotEmpty() && candidate.text.trim() != target.text.trim()) return false
            if (target.description.isNotEmpty() && candidate.description.trim() != target.description.trim()) return false
            if (target.hint.trim() != candidate.hint.trim()) return false
            if (target.labelHint.trim() != candidate.labelHint.trim()) return false
        }
        target.checkable?.let { if (candidate.checkable != null && candidate.checkable != it) return false }
        target.editable?.let { if (candidate.editable != null && candidate.editable != it) return false }
        target.clickable?.let { if (candidate.clickable != null && candidate.clickable != it) return false }
        target.longClickable?.let { if (candidate.longClickable != null && candidate.longClickable != it) return false }
        target.scrollable?.let { if (candidate.scrollable != null && candidate.scrollable != it) return false }
        target.enabled?.let { if (candidate.enabled != null && candidate.enabled != it) return false }
        return true
    }

    private val FORM_BOUNDS = Regex("@-?\\d+,-?\\d+,-?\\d+,-?\\d+")

    private fun formContextWithoutBounds(context: String): String =
        FORM_BOUNDS.replace(context, "@")

    private fun matchScore(target: ElementTargetSpec, candidate: ElementTargetSpec): Int {
        var score = 0
        if (target.viewId.isNotBlank() && candidate.viewId == target.viewId) score += 8
        if (target.text.isNotBlank() && candidate.text.trim() == target.text.trim()) score += 4
        if (target.description.isNotBlank() && candidate.description.trim() == target.description.trim()) score += 4
        if (target.hint.isNotBlank() && candidate.hint.trim() == target.hint.trim()) score += 2
        if (target.labelHint.isNotBlank() && candidate.labelHint.trim() == target.labelHint.trim()) score += 2
        if (target.className.isNotBlank() && candidate.className == target.className) score += 2
        if (target.checkable != null && candidate.checkable == target.checkable) score += 2
        if (target.checked != null && candidate.checked == target.checked) score += 1
        if (target.clickable != null && candidate.clickable == target.clickable) score += 1
        if (target.longClickable != null && candidate.longClickable == target.longClickable) score += 1
        if (target.scrollable != null && candidate.scrollable == target.scrollable) score += 1
        if (target.editable != null && candidate.editable == target.editable) score += 2
        if (target.enabled != null && candidate.enabled == target.enabled) score += 1
        return score
    }

    /** Builds the resolver spec for a snapshot element. */
    fun specOf(element: ScreenElement): ElementTargetSpec = ElementTargetSpec(
        bounds = element.bounds?.let { ElementBounds(it.left, it.top, it.right, it.bottom) },
        viewId = element.viewId,
        text = element.text,
        description = element.description,
        hint = element.hint,
        labelHint = element.labelHint,
        className = element.className,
        checkable = element.checkable,
        checked = element.checked,
        clickable = element.clickable,
        longClickable = element.longClickable,
        scrollable = element.scrollable,
        editable = element.editable,
        enabled = element.enabled,
        packageName = element.packageName,
        windowIdentity = element.windowIdentity,
        formContext = element.formContext,
        initialText = element.text,
        volatileObservedText = element.volatileObservedText,
    )

    /**
     * True when [live] is the exact same node as one of the approved candidate specs (bounds,
     * attributes and full label sources must match; only `checked` may differ because a toggle
     * click itself changes it). Used to enforce that node/ancestor/toggle fallbacks only ever act
     * on controls that were part of the approved effective-target chain (B2).
     */
    fun matchesApproved(live: ElementTargetSpec, approved: List<ElementTargetSpec>): Boolean =
        approved.any { candidate ->
            live.bounds == candidate.bounds &&
                live.viewId == candidate.viewId &&
                live.className == candidate.className &&
                live.packageName == candidate.packageName &&
                (candidate.volatileObservedText || (
                    live.text.trim() == candidate.text.trim() &&
                        live.description.trim() == candidate.description.trim() &&
                        live.hint.trim() == candidate.hint.trim() &&
                        live.labelHint.trim() == candidate.labelHint.trim()
                    )) &&
                live.checkable == candidate.checkable &&
                live.clickable == candidate.clickable &&
                live.longClickable == candidate.longClickable &&
                live.scrollable == candidate.scrollable &&
                live.editable == candidate.editable &&
                live.enabled == candidate.enabled
        }

    /** Builds the resolver spec for a live accessibility node. */
    fun specOfNode(
        bounds: ElementBounds?,
        viewId: String,
        text: String,
        description: String,
        hint: String,
        className: String,
        checkable: Boolean,
        checked: Boolean,
        clickable: Boolean,
        longClickable: Boolean,
        scrollable: Boolean,
        editable: Boolean,
        enabled: Boolean,
        packageName: String,
        labelHint: String = "",
        windowIdentity: String = "",
        formContext: String = "",
    ): ElementTargetSpec = ElementTargetSpec(
        bounds = bounds,
        viewId = viewId,
        text = text,
        description = description,
        hint = hint,
        labelHint = labelHint,
        className = className,
        checkable = checkable,
        checked = checked,
        clickable = clickable,
        longClickable = longClickable,
        scrollable = scrollable,
        editable = editable,
        enabled = enabled,
        packageName = packageName,
        windowIdentity = windowIdentity,
        formContext = formContext,
        initialText = text,
    )
}
