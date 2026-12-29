package dev.droidcue.app.workflow

import dev.droidcue.app.accessibility.ElementBounds
import dev.droidcue.app.accessibility.ElementResolveResult
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.SelectorCandidate
import dev.droidcue.app.accessibility.SelectorTargetResolver
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.EffectiveTargetPolicy
import dev.droidcue.app.safety.RiskAssessment
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.ScrollGesturePolicy
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.safety.SwipePathPolicy
import dev.droidcue.app.safety.SwipeTargetIdentity

sealed interface WorkflowTargetLookup {
    data class Found(val target: ScreenElement) : WorkflowTargetLookup
    data object NotFound : WorkflowTargetLookup
    data object Ambiguous : WorkflowTargetLookup
}

/**
 * H-01: identity fields of the REAL object hit by a coordinate/OCR/point action, strictly
 * separated from the display risk text (which may include the original step's base text).
 * Replacement-target matching may only use these real hit fields and their uniqueness.
 */
data class WorkflowHitIdentity(
    val source: String = "",
    val text: String = "",
    val description: String = "",
    val resourceId: String = "",
    val label: String = "",
    val unique: Boolean = false,
)

/**
 * H-01: unified semantic field view used BOTH for full-page candidate counting and for verifying
 * the actual hit object's identity. All selector fields must match this same predicate so mixed
 * text/description/labelHint rows are consistently counted as multiple candidates.
 */
data class WorkflowSemanticFields(
    val text: String = "",
    val description: String = "",
    val label: String = "",
    val resourceId: String = "",
)

data class WorkflowRisk(
    val riskText: String,
    val assessment: RiskAssessment,
    /** Exact targets assessed for the action; empty means no candidate constraint was resolved. */
    val approvedTargets: List<ElementTargetSpec>,
    val gestureApproved: Boolean,
    val targetIdentity: String,
    /** True when the tree target itself was resolved and bound (node/ancestor path). */
    val treeTargetResolved: Boolean = false,
    /** OCR landing target bound when the tree target was absent and OCR located the label. */
    val ocrTarget: ScreenElement? = null,
    /** True when execution uses the bounds-only coordinate fallback of a weak selector. */
    val weakBoundsFallback: Boolean = false,
    /** True when no live tree control was under the landing point at assessment time. */
    val pointUnidentified: Boolean = false,
    /** H-01: real hit-object identity (never includes the original step's risk text). */
    val hitIdentity: WorkflowHitIdentity? = null,
    /** B-03: deterministic targetless scroll/swipe trajectory constraint evaluated on full range. */
    val swipeExpectedTargets: List<SwipeTargetIdentity>? = null,
    val swipeRequireUnidentifiedPath: Boolean = false,
)

sealed interface WorkflowRiskResult {
    data class Ready(val risk: WorkflowRisk) : WorkflowRiskResult
    data class Stale(val message: String) : WorkflowRiskResult
}

/**
 * Pure Workflow risk/target policy (B2/H7): resolves targets over the SAME full node range used by
 * execution (`collectNodes`) and binds the risk assessment + approved candidate set to the real
 * accepting control chain (EffectiveTargetPolicy) for tree, OCR and coordinate fallbacks.
 */
object WorkflowTargetPolicy {
    private fun normSemantic(text: String?): String =
        text.orEmpty().replace(Regex("\\s+"), " ").trim().lowercase()

    /**
     * H-01: counts the full-page tree nodes matching every semantic field of [selector]
     * (text/description/resourceId; bounds never count because a stale position is not identity).
     * Uniqueness requires exactly one candidate; a bounds-only selector has no semantic identity.
     */
    fun semanticFieldsOf(element: ScreenElement): WorkflowSemanticFields = WorkflowSemanticFields(
        text = element.text,
        description = element.description,
        label = element.label,
        resourceId = element.viewId,
    )

    /**
     * H-01: one strict semantic predicate shared by candidate counting and hit identity checks.
     * text/description may fall back to the element's own displayed label (text/description/hint/
     * labelHint projection), while resourceId is exact. Mixed rows where one field matches text
     * and another matches description all count as candidates (never guessed as a single hit).
     */
    fun semanticFieldsMatch(selector: Selector?, fields: WorkflowSemanticFields): Boolean {
        if (selector == null || selector.isEmpty) return false
        val wantedText = selector.text?.takeIf { it.isNotBlank() }?.let(::normSemantic)
        val wantedDesc = selector.contentDescription?.takeIf { it.isNotBlank() }?.let(::normSemantic)
        val wantedId = selector.resourceId?.takeIf { it.isNotBlank() }?.let(::normSemantic)
        if (wantedText == null && wantedDesc == null && wantedId == null) return false
        val actualText = normSemantic(fields.text)
        val actualDesc = normSemantic(fields.description)
        val actualLabel = normSemantic(fields.label)
        if (wantedText != null && actualText != wantedText && actualLabel != wantedText) return false
        if (wantedDesc != null && actualDesc != wantedDesc && actualLabel != wantedDesc) return false
        if (wantedId != null && normSemantic(fields.resourceId) != wantedId) return false
        return true
    }

    fun semanticCandidateCount(selector: Selector?, elements: List<ScreenElement>): Int {
        if (selector == null || selector.isEmpty) return 0
        return elements.count { element ->
            element.source != "ocr" && semanticFieldsMatch(selector, semanticFieldsOf(element))
        }
    }

    fun isSemanticHitUnique(selector: Selector?, elements: List<ScreenElement>): Boolean =
        semanticCandidateCount(selector, elements) == 1

    fun riskTargetsOf(elements: List<ScreenElement>): List<RiskTarget> = elements.mapNotNull { e ->
        val b = e.bounds ?: return@mapNotNull null
        RiskTarget(
            e.id, e.riskLabel, b.left, b.top, b.right, b.bottom, e.checkable, e.source, e.clickable,
            e.longClickable, e.semanticLabel,
        )
    }

    /** Strict selector resolution over the full live element list (tree elements only). */
    fun resolveTreeTarget(elements: List<ScreenElement>, selector: Selector?): WorkflowTargetLookup {
        if (selector == null || selector.isEmpty) return WorkflowTargetLookup.NotFound
        val tree = elements.filter { it.source != "ocr" }
        if (tree.isEmpty()) return WorkflowTargetLookup.NotFound
        val candidates = tree.map { e ->
            SelectorCandidate(
                bounds = e.bounds?.let { ElementBounds(it.left, it.top, it.right, it.bottom) },
                viewId = e.viewId,
                text = e.text,
                description = e.description,
                label = e.label,
                className = e.className,
                packageName = e.packageName,
                clickable = e.clickable,
                longClickable = e.longClickable,
                scrollable = e.scrollable,
                editable = e.editable,
                checkable = e.checkable,
                checked = e.checked,
                enabled = e.enabled,
                visible = true,
            )
        }
        return when (val result = SelectorTargetResolver.resolve(selector, candidates)) {
            is ElementResolveResult.Unique -> WorkflowTargetLookup.Found(tree[result.index])
            ElementResolveResult.NotFound -> WorkflowTargetLookup.NotFound
            ElementResolveResult.Ambiguous -> WorkflowTargetLookup.Ambiguous
        }
    }

    fun assessTreeTarget(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        snapshot: UiSnapshot,
        elements: List<ScreenElement>,
        target: ScreenElement,
        settings: AppSettings,
        targetPackage: String,
        safetyGate: SafetyGate,
    ): WorkflowRisk {
        val riskTargets = riskTargetsOf(elements)
        val selector = step.target
        val baseRiskText = WorkflowValidator.stepTargetText(step)
        val explicit = target.bounds?.takeIf { target.source != "ocr" && target.enabled }?.let { b ->
            RiskTarget(
                target.id, target.riskLabel, b.left, b.top, b.right, b.bottom,
                target.checkable, target.source, target.clickable, target.longClickable,
                target.semanticLabel,
            )
        }
        val effective = if (explicit != null && step.type in setOf("tap", "long_press", "set_toggle")) {
            EffectiveTargetPolicy.resolveExplicitWithGesture(
                elements = riskTargets,
                target = explicit,
                longPress = step.type == "long_press",
                toggle = step.type == "set_toggle" || (step.type == "tap" && explicit.checkable),
                screenWidth = snapshot.width,
                screenHeight = snapshot.height,
                includeGesture = snapshot.secureState == SecureScreenState.ALLOWED,
            )
        } else {
            null
        }
        // B1: include actual target text/description/hint/labelHint alongside the effective label.
        var riskText = joinRiskText(
            baseRiskText,
            target.text,
            target.description,
            target.hint,
            target.labelHint,
            effective?.label.orEmpty(),
        )
        var forceConfirm = effective?.forceConfirm == true
        var forceReason = effective?.forceReason
        if (effective == null && snapshot.width > 0 && snapshot.height > 0) {
            val tb = target.bounds
            val center = boundsCenter(selector?.bounds)
                ?: tb?.takeIf { it.right > it.left && it.bottom > it.top }
                    ?.let { ((it.left + it.right) / 2f) to ((it.top + it.bottom) / 2f) }
            if (center != null) {
                val nx = center.first.toDouble() / snapshot.width * 1000.0
                val ny = center.second.toDouble() / snapshot.height * 1000.0
                val intent = if (step.type == "long_press") {
                    ActionRiskPolicy.classifyLongPress(riskTargets, nx, ny, snapshot.width, snapshot.height)
                } else {
                    ActionRiskPolicy.classifyTap(riskTargets, nx, ny, snapshot.width, snapshot.height)
                }
                riskText = joinRiskText(riskText, intent.riskText)
                if (intent.forceConfirm) {
                    forceConfirm = true
                    forceReason = forceReason ?: intent.forceReason
                }
            }
        }
        val approvedTargets = if (effective != null) {
            effective.candidateIds.mapNotNull { id ->
                elements.firstOrNull { it.id == id }?.let { ElementTargetResolver.specOf(it) }
            }
        } else {
            emptyList()
        }.ifEmpty { listOf(ElementTargetResolver.specOf(target)) }
        val assessment = assess(
            workflow, step, riskText, targetPackage, settings, safetyGate, readOnly = false, forceConfirm, forceReason,
        )
        val identity = effective?.identity
            ?: "${target.label}|${target.boundsText}|${target.viewId}|${target.className}|${target.checked}|${target.editable}|${target.checkable}"
        return WorkflowRisk(
            riskText = riskText,
            assessment = assessment,
            approvedTargets = approvedTargets,
            gestureApproved = effective != null && snapshot.secureState == SecureScreenState.ALLOWED && approvedTargets.isNotEmpty(),
            targetIdentity = identity,
            treeTargetResolved = true,
            hitIdentity = WorkflowHitIdentity(
                source = "tree",
                text = target.text,
                description = target.description,
                resourceId = target.viewId,
                label = target.label,
                unique = isSemanticHitUnique(selector, elements),
            ),
        )
    }

    /** Non-target and non-tree workflows keep the original risk classification path. */
    fun assessNonTargetStep(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        snapshot: UiSnapshot,
        settings: AppSettings,
        targetPackage: String,
        safetyGate: SafetyGate,
        /** B-03: full live node range from resolveLiveTargetScope (never snapshot.elements cap). */
        liveElements: List<ScreenElement>? = null,
    ): WorkflowRisk {
        val baseRiskText = WorkflowValidator.stepTargetText(step)
        var riskText = baseRiskText
        var forceConfirm = false
        var forceReason: String? = null
        // H13/高危5/B-03: deterministic scroll/swipe coordinate fallback evaluates the EXACT same
        // trajectory/duration that performScroll dispatches (ScrollGesturePolicy) over the full
        // live node range and binds the touched-control set into the dispatch guard.
        val coordinateScroll = step.type == "swipe" ||
            (step.type == "scroll" && step.target == null)
        var gestureReadOnly = true
        var swipeExpectedTargets: List<SwipeTargetIdentity>? = null
        var swipeRequireUnidentifiedPath = false
        if (coordinateScroll && snapshot.width > 0 && snapshot.height > 0) {
            val gesture = ScrollGesturePolicy.gesture(step.direction ?: "down")
            val universe = liveElements ?: snapshot.elements
            val intent = ActionRiskPolicy.classifySwipe(
                riskTargetsOf(universe),
                gesture.x1Norm, gesture.y1Norm, gesture.x2Norm, gesture.y2Norm,
                gesture.durationMs.toInt(), snapshot.width, snapshot.height,
            )
            riskText = joinRiskText(riskText, intent.riskText)
            forceConfirm = intent.forceConfirm
            forceReason = intent.forceReason
            gestureReadOnly = intent.readOnly
            swipeExpectedTargets = SwipePathPolicy.identities(intent.targets)
            swipeRequireUnidentifiedPath = intent.targets.isEmpty()
        }
        val readOnlyAction = when (step.type) {
            "launch_app", "wait_for", "press_key" -> true
            "scroll" -> if (step.target == null) gestureReadOnly else true
            "swipe" -> gestureReadOnly
            else -> false
        }
        val assessment = assess(
            workflow, step, riskText, targetPackage, settings, safetyGate, readOnlyAction, forceConfirm, forceReason,
        )
        return WorkflowRisk(
            riskText = riskText,
            assessment = assessment,
            approvedTargets = emptyList(),
            gestureApproved = false,
            targetIdentity = "",
            swipeExpectedTargets = swipeExpectedTargets,
            swipeRequireUnidentifiedPath = swipeRequireUnidentifiedPath,
        )
    }

    /**
     * Bounds-only (weak selector) coordinate fallback: assess the actual control under the point
     * over the full live range and bind its effective chain; an empty point requires confirmation
     * and stays unidentified so execution refuses if a control appears there later.
     */
    fun assessPointFallback(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        snapshot: UiSnapshot,
        liveElements: List<ScreenElement>,
        centerPx: Pair<Float, Float>,
        settings: AppSettings,
        targetPackage: String,
        safetyGate: SafetyGate,
    ): WorkflowRisk = assessPointTargets(
        workflow = workflow,
        step = step,
        snapshot = snapshot,
        riskTargets = riskTargetsOf(liveElements),
        centerPx = centerPx,
        settings = settings,
        targetPackage = targetPackage,
        safetyGate = safetyGate,
        approvedSpecsOf = { ids, hit ->
            val specs = ids.mapNotNull { id ->
                liveElements.firstOrNull { it.id == id }?.let { ElementTargetResolver.specOf(it) }
            }
            specs.ifEmpty {
                listOfNotNull(liveElements.firstOrNull { it.id == hit.id }?.let { ElementTargetResolver.specOf(it) })
            }
        },
        hitIdentityOf = { hit, effective ->
            val hitElement = liveElements.firstOrNull { it.id == hit.id }
            val semanticUnique = hitElement != null && isSemanticHitUnique(step.target, liveElements)
            if (hitElement != null) {
                WorkflowHitIdentity(
                    source = "point",
                    text = hitElement.text,
                    description = hitElement.description,
                    resourceId = hitElement.viewId,
                    label = hitElement.label,
                    unique = semanticUnique,
                )
            } else {
                WorkflowHitIdentity(
                    source = "point",
                    label = hit.label,
                    text = hit.label,
                    unique = false,
                )
            }
        },
        identityOf = { hit, effective ->
            val hitElement = liveElements.firstOrNull { it.id == hit.id }
            effective?.identity ?: if (hitElement != null) {
                "${hitElement.label}|${hitElement.boundsText}|${hitElement.viewId}|${hitElement.className}"
            } else {
                "${hit.label}|${hit.left},${hit.top},${hit.right},${hit.bottom}"
            }
        },
    )

    /**
     * Pure point-risk core shared by production ScreenElement assessment and JVM tests (full-range
     * RiskTarget list, no 120-element snapshot cap).
     */
    fun assessPointTargets(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        snapshot: UiSnapshot,
        riskTargets: List<RiskTarget>,
        centerPx: Pair<Float, Float>,
        settings: AppSettings,
        targetPackage: String,
        safetyGate: SafetyGate,
        approvedSpecsOf: (List<Int>, RiskTarget) -> List<ElementTargetSpec> = { ids, hit ->
            val specs = ids.mapNotNull { id -> riskTargets.firstOrNull { it.id == id }?.let { specOfRiskTarget(it) } }
            specs.ifEmpty { listOf(specOfRiskTarget(hit)) }
        },
        identityOf: (RiskTarget, EffectiveTargetPolicy.EffectiveTarget?) -> String = { hit, effective ->
            effective?.identity ?: "${hit.label}|${hit.left},${hit.top},${hit.right},${hit.bottom}"
        },
        hitIdentityOf: (RiskTarget, EffectiveTargetPolicy.EffectiveTarget?) -> WorkflowHitIdentity = { hit, _ ->
            WorkflowHitIdentity(source = "point", label = hit.label, text = hit.label, unique = false)
        },
    ): WorkflowRisk {
        val baseRiskText = WorkflowValidator.stepTargetText(step)
        val identityFallback = "unresolved@${centerPx.first.toInt()},${centerPx.second.toInt()}"
        if (snapshot.width <= 0 || snapshot.height <= 0) {
            val assessment = assess(
                workflow, step, baseRiskText, targetPackage, settings, safetyGate,
                readOnly = false, forceConfirm = true,
                forceReason = "无法获取屏幕尺寸，未确认坐标落点对象",
            )
            return WorkflowRisk(
                riskText = baseRiskText,
                assessment = assessment,
                approvedTargets = emptyList(),
                gestureApproved = false,
                targetIdentity = identityFallback,
                weakBoundsFallback = true,
                pointUnidentified = true,
            )
        }
        val nx = centerPx.first.toDouble() / snapshot.width * 1000.0
        val ny = centerPx.second.toDouble() / snapshot.height * 1000.0
        val longPress = step.type == "long_press"
        // B2/H7: resolve the acceptor with the SAME action kind used at dispatch
        // (long-clickable children first for long_press, clickable controls for tap).
        val intent = if (longPress) {
            ActionRiskPolicy.classifyLongPress(riskTargets, nx, ny, snapshot.width, snapshot.height)
        } else {
            ActionRiskPolicy.classifyTap(riskTargets, nx, ny, snapshot.width, snapshot.height)
        }
        val hit = intent.target
        if (hit != null) {
            val explicit = riskTargets.firstOrNull { it.id == hit.id } ?: hit
            val effective = EffectiveTargetPolicy.resolveExplicitWithGesture(
                elements = riskTargets,
                target = explicit,
                longPress = longPress,
                toggle = false,
                screenWidth = snapshot.width,
                screenHeight = snapshot.height,
                includeGesture = snapshot.secureState == SecureScreenState.ALLOWED,
                pointPx = centerPx.first.toDouble() to centerPx.second.toDouble(),
            )
            val approvedTargets = effective.candidateIds
                .let { ids -> approvedSpecsOf(ids, hit) }
                .ifEmpty { listOf(specOfRiskTarget(hit)) }
            val riskText = joinRiskText(baseRiskText, intent.riskText, effective.label)
            val forceConfirm = effective.forceConfirm || intent.forceConfirm
            val forceReason = effective.forceReason ?: intent.forceReason
            val assessment = assess(
                workflow, step, riskText, targetPackage, settings, safetyGate,
                readOnly = false, forceConfirm = forceConfirm, forceReason = forceReason,
            )
            return WorkflowRisk(
                riskText = riskText,
                assessment = assessment,
                approvedTargets = approvedTargets,
                gestureApproved = snapshot.secureState == SecureScreenState.ALLOWED && approvedTargets.isNotEmpty(),
                targetIdentity = identityOf(hit, effective),
                weakBoundsFallback = true,
                pointUnidentified = false,
                hitIdentity = hitIdentityOf(hit, effective),
            )
        }
        val riskText = joinRiskText(baseRiskText, intent.riskText)
        val forceReason = intent.forceReason ?: "坐标点击未命中可识别控件，无法可靠判断操作对象"
        val assessment = assess(
            workflow, step, riskText, targetPackage, settings, safetyGate,
            readOnly = false, forceConfirm = true, forceReason = forceReason,
        )
        return WorkflowRisk(
            riskText = riskText,
            assessment = assessment,
            approvedTargets = emptyList(),
            gestureApproved = snapshot.secureState == SecureScreenState.ALLOWED,
            targetIdentity = identityFallback,
            weakBoundsFallback = true,
            pointUnidentified = true,
        )
    }

    private fun specOfRiskTarget(target: RiskTarget): ElementTargetSpec = ElementTargetSpec(
        bounds = ElementBounds(target.left, target.top, target.right, target.bottom),
        text = target.label,
        checkable = target.checkable,
        clickable = target.clickable,
        longClickable = target.longClickable,
    )

    /**
     * OCR landing fallback when the tree target is absent: the recognized label and the full
     * live-tree point hit feed SafetyGate; a conflicting live control refuses (stale), a matching
     * one is bound as the approved point target, and a blank point stays unidentified.
     */
    fun assessOcrTarget(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        snapshot: UiSnapshot,
        liveElements: List<ScreenElement>,
        ocrTarget: ScreenElement,
        settings: AppSettings,
        targetPackage: String,
        safetyGate: SafetyGate,
    ): WorkflowRiskResult {
        if (ocrTarget.source != "ocr" || ocrTarget.bounds == null) {
            return WorkflowRiskResult.Stale("snapshot_stale：OCR 落点目标无效，未执行动作")
        }
        if (snapshot.width <= 0 || snapshot.height <= 0) {
            return WorkflowRiskResult.Stale("snapshot_stale：无法确认屏幕尺寸，未执行 OCR 落点动作")
        }
        val bounds = ocrTarget.bounds
        val riskTargets = riskTargetsOf(liveElements)
        val nx = ((bounds.left + bounds.right) / 2.0) / snapshot.width * 1000.0
        val ny = ((bounds.top + bounds.bottom) / 2.0) / snapshot.height * 1000.0
        val intent = if (step.type == "long_press") {
            ActionRiskPolicy.classifyLongPress(riskTargets, nx, ny, snapshot.width, snapshot.height)
        } else {
            ActionRiskPolicy.classifyTap(riskTargets, nx, ny, snapshot.width, snapshot.height)
        }
        val pointTreeHit = intent.target?.let { hit -> liveElements.firstOrNull { it.id == hit.id } }
        val wantedLabels = listOfNotNull(
            step.target?.text?.trim()?.takeIf { it.isNotBlank() },
            step.target?.contentDescription?.trim()?.takeIf { it.isNotBlank() },
        )
        if (pointTreeHit != null) {
            val treeHitLabel = pointTreeHit.label.replace('\n', ' ').trim()
            if (intent.forceConfirm || treeHitLabel !in wantedLabels) {
                return WorkflowRiskResult.Stale("snapshot_stale：OCR 落点与界面控件或风险不一致，未执行动作")
            }
        }
        val baseRiskText = WorkflowValidator.stepTargetText(step)
        val riskText = joinRiskText(baseRiskText, ocrTarget.label, intent.riskText)
        val approvedTargets = pointTreeHit?.let { listOf(ElementTargetResolver.specOf(it)) } ?: emptyList()
        val assessment = assess(
            workflow, step, riskText, targetPackage, settings, safetyGate,
            readOnly = false, forceConfirm = false, forceReason = null,
        )
        val treeIdentity = pointTreeHit?.let {
            "${it.label}|${it.boundsText}|${it.viewId}|${it.className}|${it.checked}|${it.editable}|${it.checkable}"
        } ?: "unresolved"
        val identity = "ocr:${ocrTarget.label.replace('\n', ' ').trim()}|${ocrTarget.boundsText}|tree:$treeIdentity"
        return WorkflowRiskResult.Ready(
            WorkflowRisk(
                riskText = riskText,
                assessment = assessment,
                approvedTargets = approvedTargets,
                gestureApproved = snapshot.secureState == SecureScreenState.ALLOWED &&
                    (pointTreeHit == null || approvedTargets.isNotEmpty()),
                targetIdentity = identity,
                treeTargetResolved = false,
                ocrTarget = ocrTarget,
                weakBoundsFallback = false,
                pointUnidentified = pointTreeHit == null,
                hitIdentity = WorkflowHitIdentity(
                    source = "ocr",
                    text = ocrTarget.text,
                    description = ocrTarget.description,
                    resourceId = pointTreeHit?.viewId.orEmpty(),
                    label = ocrTarget.label,
                    unique = pointTreeHit != null &&
                        isSemanticHitUnique(step.target, liveElements),
                ),
            )
        )
    }

    private fun assess(
        workflow: WorkflowDefinition,
        step: WorkflowStep,
        riskText: String,
        targetPackage: String,
        settings: AppSettings,
        safetyGate: SafetyGate,
        readOnly: Boolean,
        forceConfirm: Boolean,
        forceReason: String?,
    ): RiskAssessment {
        var assessment = safetyGate.assess(
            step.displayTitle, riskText, targetPackage, settings, workflow.policy, readOnly,
        )
        if (forceConfirm && !assessment.hardProtected && !dev.droidcue.app.safety.ProtectedApps.isSensitive(targetPackage)) {
            assessment = assessment.copy(
                level = if (assessment.level == RiskLevel.NONE) RiskLevel.CAUTION else assessment.level,
                mustConfirm = true,
                reason = forceReason ?: assessment.reason,
            )
        }
        return assessment
    }

    private fun joinRiskText(vararg parts: String): String =
        parts.map { it.trim() }.filter { it.isNotBlank() }.distinct().joinToString(" ")
}
