package dev.droidcue.app.safety

/**
 * Resolves which control will actually receive the Android action for an explicit element-bound
 * tap/long-press/toggle, so risk assessment and approval bind the REAL acceptor (label, geometry
 * and identity) instead of only the requested snapshot element (H6).
 *
 * Fail-closed:
 * - a target that is not clickable and has no actionable ancestor relies on a coordinate tap at
 *   its center; any blank/conflicting control under that point forces confirmation;
 * - an actionable acceptor with no readable label (or conflicting labels across the candidate
 *   chain) forces confirmation;
 * - the identity string binds every contributing candidate; execution re-computes the same value
 *   from the fresh snapshot so an approval cannot silently switch to an unassessed candidate.
 */
object EffectiveTargetPolicy {
    data class EffectiveTarget(
        val label: String,
        val forceConfirm: Boolean,
        val forceReason: String? = null,
        val identity: String = "",
        val candidateIds: List<Int> = emptyList(),
        /** Identity of the control actually hit by a coordinate gesture at the element center. */
        val gestureIdentity: String = "",
        /**
         * Combined semantic name(s) used for conflict detection (see [RiskTarget.semanticLabel]).
         * Placeholder/text differences that are not semantic conflicts (e.g. an EditText hint)
         * are excluded here while [label] keeps every field for risk-word scanning.
         */
        val semanticLabel: String = "",
    )

    private fun normLabel(raw: String): String = raw.replace('\n', ' ').trim()

    private fun semanticOf(t: RiskTarget): String =
        normLabel(t.semanticLabel).ifBlank { normLabel(t.label) }

    private fun identityOf(t: RiskTarget): String =
        "${normLabel(t.label)}\u0001${t.left},${t.top},${t.right},${t.bottom}\u0001" +
            "${if (t.clickable) 1 else 0}${if (t.checkable) 1 else 0}${if (t.longClickable) 1 else 0}"

    private fun center(t: RiskTarget): Pair<Double, Double> =
        ((t.left + t.right) / 2.0) to ((t.top + t.bottom) / 2.0)

    private fun containsCenter(container: RiskTarget, point: Pair<Double, Double>): Boolean =
        container.width > 0 && container.height > 0 &&
            point.first >= container.left && point.first <= container.right &&
            point.second >= container.top && point.second <= container.bottom

    private fun containsRect(outer: RiskTarget, inner: RiskTarget): Boolean =
        outer.width > 0 && outer.height > 0 && inner.width > 0 && inner.height > 0 &&
            outer.left <= inner.left && outer.top <= inner.top &&
            outer.right >= inner.right && outer.bottom >= inner.bottom

    private fun nearestLabel(elements: List<RiskTarget>, point: Pair<Double, Double>, excludeId: Int? = null): String {
        val labeled = elements.filter {
            it.source != "ocr" && it.id != excludeId && it.label.isNotBlank() && containsCenter(it, point)
        }
        return labeled.minWithOrNull(compareBy<RiskTarget> { it.area }.thenBy { it.id })?.let { normLabel(it.label) }.orEmpty()
    }

    private fun actionableFor(candidate: RiskTarget, longPress: Boolean, toggle: Boolean): Boolean = when {
        longPress -> candidate.longClickable
        toggle -> candidate.clickable || candidate.checkable
        else -> candidate.clickable || candidate.checkable
    }

    fun resolveExplicit(
        elements: List<RiskTarget>,
        target: RiskTarget,
        longPress: Boolean = false,
        toggle: Boolean = false,
    ): EffectiveTarget {
        val tree = elements.filter { it.source != "ocr" }
        val point = center(target)
        val targetIdentity = identityOf(target)
        if (toggle) {
            // Toggle execution may try the node, its checkable/clickable descendants and its
            // clickable ancestors. Every one of those candidates must be assessed up front.
            val related = tree.filter { candidate ->
                if (candidate.id == target.id) return@filter true
                val candidateCenter = center(candidate)
                (candidate.clickable || candidate.checkable) &&
                    (containsRect(target, candidate) || containsRect(candidate, target) ||
                        containsCenter(candidate, point) || containsCenter(target, candidateCenter))
            }
            return assessChain(tree, target, related, point)
        }
        val targetActionable = if (longPress) target.longClickable else (target.clickable || target.checkable)
        if (targetActionable) {
            // B2: even a self-clickable target may fail ACTION_CLICK and fall back to an actionable
            // ancestor (clickNodeOrAncestor / longClickNodeOrAncestor). Every such ancestor must be
            // part of the approved candidate chain and assessed before confirmation.
            val actionableAncestors = tree.filter { candidate ->
                candidate.id != target.id &&
                    (if (longPress) candidate.longClickable else (candidate.clickable || candidate.checkable)) &&
                    containsCenter(candidate, point) &&
                    (candidate.area > target.area || containsRect(candidate, target))
            }
            if (actionableAncestors.isEmpty()) {
                val label = normLabel(target.label).ifBlank { nearestLabel(tree, point, target.id) }
                if (label.isBlank()) {
                    return EffectiveTarget(
                        label = "",
                        forceConfirm = true,
                        forceReason = "实际执行的可点击控件没有可读标签，无法可靠判断操作对象",
                        identity = targetIdentity,
                        candidateIds = listOf(target.id),
                    )
                }
                return EffectiveTarget(
                    label = label,
                    forceConfirm = false,
                    identity = targetIdentity,
                    candidateIds = listOf(target.id),
                    semanticLabel = semanticOf(target).ifBlank { label },
                )
            }
            return assessChain(tree, target, actionableAncestors, point)
        }
        // Not directly actionable: the node action walks up to an actionable ancestor; if no
        // ancestor exists the element path falls back to a coordinate tap at the element center.
        val actionableAncestors = tree.filter { candidate ->
            candidate.id != target.id &&
                actionableFor(candidate, longPress, toggle) &&
                containsCenter(candidate, point) &&
                (candidate.area > target.area || containsRect(candidate, target))
        }
        if (actionableAncestors.isEmpty()) {
            val ownLabel = normLabel(target.label)
            val ownSemantic = semanticOf(target).ifBlank { ownLabel }
            val others = tree.filter {
                it.id != target.id && actionableFor(it, longPress, toggle) && containsCenter(it, point)
            }
            val otherLabels = others
                .map { candidate -> normLabel(candidate.label).ifBlank { nearestLabel(tree, center(candidate), candidate.id) } }
                .filter { it.isNotBlank() }
                .distinct()
            val otherSemantics = others.map { candidate ->
                semanticOf(candidate).ifBlank {
                    normLabel(candidate.label).ifBlank { nearestLabel(tree, center(candidate), candidate.id) }
                }
            }.filter { it.isNotBlank() }
            if (ownLabel.isBlank()) {
                return EffectiveTarget(
                    label = "",
                    forceConfirm = true,
                    forceReason = "目标元素不可点击且无法确定实际接受手势的控件，无法可靠判断操作对象",
                    identity = targetIdentity,
                    candidateIds = listOf(target.id),
                )
            }
            if (otherSemantics.any { it != ownSemantic }) {
                return EffectiveTarget(
                    label = (listOf(ownLabel) + otherLabels).distinct().joinToString(" / "),
                    forceConfirm = true,
                    forceReason = "坐标落点可能命中语义不同的控件，无法唯一确定操作对象",
                    identity = targetIdentity,
                    candidateIds = listOf(target.id),
                    semanticLabel = (listOf(ownSemantic) + otherSemantics).filter { it.isNotBlank() }
                        .distinct().joinToString(" / "),
                )
            }
            return EffectiveTarget(
                label = (listOf(ownLabel) + otherLabels).distinct().joinToString(" / "),
                forceConfirm = false,
                identity = targetIdentity,
                candidateIds = listOf(target.id),
                semanticLabel = ownSemantic,
            )
        }
        return assessChain(tree, target, actionableAncestors, point)
    }

    /**
     * Combines the node-acceptor chain assessment with the coordinate-gesture acceptor at the
     * element center (B2): a coordinate fallback / `preferGesture` tap lands on whatever control is
     * under the point, so its label and risk must feed the same assessment and approval identity.
     * Both AgentEngine and LiveToolPolicy call this shared helper so their approval fingerprints
     * stay byte-identical.
     */
    fun resolveExplicitWithGesture(
        elements: List<RiskTarget>,
        target: RiskTarget,
        longPress: Boolean = false,
        toggle: Boolean = false,
        screenWidth: Int,
        screenHeight: Int,
        includeGesture: Boolean = true,
        /**
         * Exact pixel point the gesture will be dispatched at (weak-bounds fallback); defaults
         * to the target center. Assessing the real landing point prevents the assessment from
         * silently moving to another control's center than the one that will be touched.
         */
        pointPx: Pair<Double, Double>? = null,
    ): EffectiveTarget {
        val base = resolveExplicit(elements, target, longPress, toggle)
        if (!includeGesture) return base
        if (screenWidth <= 0 || screenHeight <= 0 || target.width <= 0 || target.height <= 0) return base
        val cx = pointPx?.first ?: ((target.left + target.right) / 2.0)
        val cy = pointPx?.second ?: ((target.top + target.bottom) / 2.0)
        val xNorm = (cx / screenWidth * 1000.0).coerceIn(0.0, 1000.0)
        val yNorm = (cy / screenHeight * 1000.0).coerceIn(0.0, 1000.0)
        val kind = when {
            longPress -> PointActionKind.LONG_PRESS
            toggle -> PointActionKind.TOGGLE
            else -> PointActionKind.TAP
        }
        val gesture = ActionRiskPolicy.classifyPoint(elements, xNorm, yNorm, screenWidth, screenHeight, kind)
        val hit = gesture.target
        val baseLabels = base.label.split(" / ").map { normLabel(it) }.filter { it.isNotBlank() }.toSet()
        val baseSemantics = base.semanticLabel.split(" / ").map { normLabel(it) }.filter { it.isNotBlank() }.toSet()
            .ifEmpty { baseLabels }
        val hitLabel = hit?.let { normLabel(it.label) }.orEmpty()
        val hitSemantic = hit?.let { semanticOf(it) }.orEmpty().ifBlank { hitLabel }
        // Only a genuinely different semantic control forces confirmation: a coordinate hit whose
        // hint/placeholder differs from the node chain (same semantic name) must not re-add it.
        val differs = hit != null && hitSemantic.isNotBlank() && hitSemantic !in baseSemantics
        val hitAddsLabel = hit != null && hitLabel.isNotBlank() && hitLabel !in baseLabels
        val longPressPointMismatch = longPress && hit != null && hit.id != target.id && hit.id !in base.candidateIds
        val gestureIdentity = when {
            hit != null -> identityOf(hit)
            gesture.forceConfirm -> "unresolved@${cx.toInt()},${cy.toInt()}"
            else -> ""
        }
        val combinedLabel = if (hitAddsLabel) {
            (base.label.split(" / ") + hitLabel).distinct().joinToString(" / ")
        } else {
            base.label
        }
        val force = base.forceConfirm || gesture.forceConfirm || differs || longPressPointMismatch
        val reason = base.forceReason ?: gesture.forceReason ?: when {
            differs -> "节点动作与坐标落点可能命中不同控件，无法唯一确定操作对象"
            longPressPointMismatch -> "长按落点命中的控件与节点动作对象不一致，无法唯一确定操作对象"
            else -> null
        }
        val identity = if (gestureIdentity.isBlank()) base.identity else base.identity + "\u0002gesture=" + gestureIdentity
        // B2: include the exact point-hit control in the approved candidate set so the
        // coordinate-gesture fallback is allowed to act only on the assessed acceptor.
        val candidateIds = if (hit != null && hit.id !in base.candidateIds) {
            base.candidateIds + hit.id
        } else {
            base.candidateIds
        }
        return base.copy(
            label = combinedLabel,
            forceConfirm = force,
            forceReason = reason,
            identity = identity,
            candidateIds = candidateIds,
            gestureIdentity = gestureIdentity,
        )
    }

    private fun assessChain(
        all: List<RiskTarget>,
        target: RiskTarget,
        candidates: List<RiskTarget>,
        point: Pair<Double, Double>,
    ): EffectiveTarget {
        val labels = linkedSetOf<String>()
        val semanticLabels = linkedSetOf<String>()
        val ids = linkedSetOf<Int>()
        var unlabeledActionable = false
        normLabel(target.label).takeIf { it.isNotBlank() }?.let { labels += it }
        semanticOf(target).takeIf { it.isNotBlank() }?.let { semanticLabels += it }
        ids += target.id
        candidates.forEach { candidate ->
            ids += candidate.id
            val label = normLabel(candidate.label).ifBlank {
                nearestLabel(all, center(candidate), candidate.id)
            }
            if (label.isNotBlank()) {
                labels += label
                semanticLabels += semanticOf(candidate).ifBlank { label }
            } else if (candidate.clickable || candidate.checkable || candidate.longClickable) {
                unlabeledActionable = true
            }
        }
        // Also include any labeled control sitting directly under the target center (coordinate
        // fallback can hit it if node actions fail).
        all.filter { it.id != target.id && it.label.isNotBlank() && containsCenter(it, point) && it.area <= target.area }
            .forEach {
                val label = normLabel(it.label)
                labels += label
                semanticLabels += semanticOf(it).ifBlank { label }
            }
        val identity = (listOf(target) + candidates)
            .distinctBy { it.id }
            .map { identityOf(it) }
            .sorted()
            .joinToString("|")
        if (labels.isEmpty()) {
            return EffectiveTarget(
                label = "",
                forceConfirm = true,
                forceReason = "实际执行的可操作控件没有可读标签，无法可靠判断操作对象",
                identity = identity,
                candidateIds = ids.toList(),
            )
        }
        if (unlabeledActionable) {
            return EffectiveTarget(
                label = labels.first(),
                forceConfirm = true,
                forceReason = "候选控件链中包含没有可读标签的可操作控件，无法可靠判断实际对象",
                identity = identity,
                candidateIds = ids.toList(),
            )
        }
        val combinedSemantic = semanticLabels.joinToString(" / ")
        if (semanticLabels.size > 1) {
            return EffectiveTarget(
                label = labels.joinToString(" / "),
                forceConfirm = true,
                forceReason = "目标可能对应多个语义不同的可操作控件，无法唯一确定操作对象",
                identity = identity,
                candidateIds = ids.toList(),
                semanticLabel = combinedSemantic,
            )
        }
        return EffectiveTarget(
            label = labels.joinToString(" / "),
            forceConfirm = false,
            identity = identity,
            candidateIds = ids.toList(),
            semanticLabel = combinedSemantic,
        )
    }
}
