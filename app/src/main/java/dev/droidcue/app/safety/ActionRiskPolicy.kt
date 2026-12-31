package dev.droidcue.app.safety

import kotlin.math.hypot

/** Geometry-only view of a screen element used to assess coordinate gestures without Android types. */
data class RiskTarget(
    val id: Int,
    val label: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val checkable: Boolean = false,
    val source: String = "tree",
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    /**
     * Stable semantic name used for conflict detection (excludes EditText placeholder hints).
     * Empty falls back to [label], which stays the complete risk text for SafetyGate scanning.
     */
    val semanticLabel: String = "",
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()

    /**
     * Point-in-bounds test with a sub-pixel tolerance: normalized coordinates round-trip through
     * `x / width * 1000` and back (624/1080*1000 → 623.9999999999999), which must not drop an
     * on-boundary control from risk assessment or the dispatch recheck.
     */
    fun contains(px: Double, py: Double): Boolean =
        width > 0 && height > 0 &&
            px >= left - BOUNDS_EPS && px <= right + BOUNDS_EPS &&
            py >= top - BOUNDS_EPS && py <= bottom + BOUNDS_EPS

    companion object {
        private const val BOUNDS_EPS = 1e-3
    }
}

data class TapIntent(
    val target: RiskTarget?,
    val riskText: String,
    val forceConfirm: Boolean,
    val forceReason: String? = null,
)

data class SwipeIntent(
    val readOnly: Boolean,
    val riskText: String,
    val forceConfirm: Boolean,
    val forceReason: String? = null,
    /** Every control/risk target touched by the swipe path (bound to approvals). */
    val targets: List<RiskTarget> = emptyList(),
)

/**
 * Action kind used to resolve the control that actually receives a point gesture (B2/H7):
 * - [TAP] prefers clickable labeled controls (existing behavior);
 * - [LONG_PRESS] prefers the deepest long-clickable control (even if unlabeled, so it fails
 *   closed) over an outer clickable container, falling back to clickable controls only when no
 *   long-clickable control sits under the point;
 * - [TOGGLE] prefers clickable/checkable controls.
 */
enum class PointActionKind { TAP, LONG_PRESS, TOGGLE }

/**
 * Shared, conservative risk policy for coordinate gestures. Used by both the Agent loop and the
 * Gemini Live bridge so a coordinate tap/swipe cannot silently bypass SafetyGate:
 * - coordinates must be finite normalized values inside 0..1000;
 * - a coordinate tap resolves the smallest labeled control under the point (its label feeds
 *   SafetyGate). An unresolvable target always needs confirmation;
 * - a swipe needs a real scroll-like displacement and duration. Short/long-press-like swipes or
 *   swipes touching checkable/high-risk controls are not read-only.
 */
object ActionRiskPolicy {
    const val MIN_SWIPE_DISTANCE: Double = 120.0
    const val MAX_SCROLL_DURATION_MS: Long = 800L
    const val MIN_DURATION_MS: Int = 50
    const val MAX_DURATION_MS: Int = 2000
    const val DEFAULT_DURATION_MS: Int = 300

    fun validateTap(x: Double?, y: Double?): String? {
        if (x == null || y == null) return "tap 需要 elementId 或归一化 x/y 坐标"
        if (!x.isFinite() || !y.isFinite()) return "tap 坐标必须是有限数字"
        if (x !in 0.0..1000.0 || y !in 0.0..1000.0) return "tap 坐标需在 0-1000 范围内"
        return null
    }

    fun validateSwipe(
        x1: Double?,
        y1: Double?,
        x2: Double?,
        y2: Double?,
        durationMs: Int?,
    ): String? {
        if (x1 == null || y1 == null || x2 == null || y2 == null) return "swipe 需要 x1/y1/x2/y2 坐标"
        val values = listOf(x1, y1, x2, y2)
        if (values.any { !it.isFinite() }) return "swipe 坐标必须是有限数字"
        if (values.any { it !in 0.0..1000.0 }) return "swipe 坐标需在 0-1000 范围内"
        val duration = durationMs ?: DEFAULT_DURATION_MS
        if (duration !in MIN_DURATION_MS..MAX_DURATION_MS) {
            return "swipe 持续时间需在 ${MIN_DURATION_MS}-${MAX_DURATION_MS}ms 范围内"
        }
        if (swipeDistance(x1, y1, x2, y2) < MIN_SWIPE_DISTANCE) {
            return "滑动位移过小（最小 $MIN_SWIPE_DISTANCE），请使用 tap 或更长的滑动"
        }
        return null
    }

    fun swipeDistance(x1: Double, y1: Double, x2: Double, y2: Double): Double =
        hypot(x2 - x1, y2 - y1)

    private fun pointTarget(
        targets: List<RiskTarget>,
        px: Double,
        py: Double,
        kind: PointActionKind = PointActionKind.TAP,
    ): RiskTarget? {
        val hits = targets.filter { it.contains(px, py) && it.source != "ocr" }
        if (kind == PointActionKind.LONG_PRESS) {
            val longHits = hits.filter { it.longClickable }
            if (longHits.isNotEmpty()) {
                // Deepest long-clickable acceptor wins, even when unlabeled: a blank label must
                // fail closed instead of falling through to an outer clickable container.
                return longHits.minWithOrNull(compareBy<RiskTarget> { it.area }.thenByDescending { it.checkable })
            }
        } else if (kind == PointActionKind.TOGGLE) {
            val toggleHits = hits.filter { it.clickable || it.checkable }
            val labeled = toggleHits.filter { it.label.isNotBlank() }
            if (labeled.isNotEmpty()) {
                return labeled.minWithOrNull(compareBy<RiskTarget> { it.area }.thenByDescending { it.checkable })
            }
            if (toggleHits.isNotEmpty()) {
                return toggleHits.minWithOrNull(compareBy<RiskTarget> { it.area }.thenByDescending { it.checkable })
            }
        }
        // Prefer truly clickable/labeled controls; fall back to the smallest labeled/any hit.
        val clickable = hits.filter { it.clickable && it.label.isNotBlank() }
        val pool = clickable.ifEmpty { hits.filter { it.label.isNotBlank() } }
        return pool.minWithOrNull(compareBy<RiskTarget> { it.area }.thenByDescending { it.checkable })
            ?: hits.minByOrNull { it.area }
    }

    private fun RiskTarget.actionableFor(kind: PointActionKind): Boolean = when (kind) {
        PointActionKind.TAP -> clickable
        PointActionKind.LONG_PRESS -> longClickable || clickable || checkable
        PointActionKind.TOGGLE -> clickable || checkable
    }

    private fun overlappingLabelAmbiguity(
        targets: List<RiskTarget>,
        px: Double,
        py: Double,
        kind: PointActionKind = PointActionKind.TAP,
    ): Boolean {
        val hits = targets.filter { it.contains(px, py) && it.source != "ocr" && it.label.isNotBlank() }
        val action = when (kind) {
            PointActionKind.TAP -> hits.filter { it.clickable }
            PointActionKind.LONG_PRESS -> hits.filter { it.clickable }
            PointActionKind.TOGGLE -> hits.filter { it.clickable || it.checkable }
        }
        val pool = action.ifEmpty { hits }
        if (pool.size < 2) return false
        val minArea = pool.minOf { it.area }
        val smallest = pool.filter { it.area == minArea }
        return smallest.map { semanticNameOf(it) }.distinct().size > 1
    }

    private fun semanticNameOf(target: RiskTarget): String =
        target.semanticLabel.replace('\n', ' ').trim().ifBlank { target.label.replace('\n', ' ').trim() }

    /** Smallest labeled element (or closest enclosing element) under a normalized tap point. */
    fun resolveTapTarget(
        targets: List<RiskTarget>,
        xNorm: Double,
        yNorm: Double,
        screenWidth: Int,
        screenHeight: Int,
    ): RiskTarget? = resolvePointTarget(
        targets, xNorm, yNorm, screenWidth, screenHeight, PointActionKind.TAP,
    )

    private fun resolvePointTarget(
        targets: List<RiskTarget>,
        xNorm: Double,
        yNorm: Double,
        screenWidth: Int,
        screenHeight: Int,
        kind: PointActionKind,
    ): RiskTarget? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        val px = xNorm / 1000.0 * screenWidth
        val py = yNorm / 1000.0 * screenHeight
        return pointTarget(targets, px, py, kind)
            ?: targets.filter { it.contains(px, py) && it.label.isBlank() }
                .minByOrNull { it.area }
                ?.takeIf { it.checkable }
    }

    /**
     * Action-kind aware point classification (B2/H7). [PointActionKind.TAP] is the existing
     * coordinate tap classification; [PointActionKind.LONG_PRESS] resolves long-clickable children
     * first and fails closed when a long-clickable child conflicts with an outer clickable
     * container; [PointActionKind.TOGGLE] prefers clickable/checkable controls.
     */
    fun classifyPoint(
        targets: List<RiskTarget>,
        xNorm: Double,
        yNorm: Double,
        screenWidth: Int,
        screenHeight: Int,
        kind: PointActionKind = PointActionKind.TAP,
    ): TapIntent {
        val actionWord = if (kind == PointActionKind.LONG_PRESS) "长按" else "点击"
        val target = resolvePointTarget(targets, xNorm, yNorm, screenWidth, screenHeight, kind)
        if (target == null) {
            return TapIntent(
                target = null,
                riskText = "",
                forceConfirm = true,
                forceReason = "坐标${actionWord}未命中可识别控件，无法可靠判断操作对象",
            )
        }
        val label = target.label.trim()
        val hasScreen = screenWidth > 0 && screenHeight > 0
        val px = if (hasScreen) xNorm.coerceIn(0.0, 1000.0) / 1000.0 * screenWidth else 0.0
        val py = if (hasScreen) yNorm.coerceIn(0.0, 1000.0) / 1000.0 * screenHeight else 0.0
        val hits = if (hasScreen) targets.filter { it.contains(px, py) && it.source != "ocr" } else emptyList()
        val longPressAcceptor = kind == PointActionKind.LONG_PRESS && hits.any { it.longClickable }
        val riskText = if (longPressAcceptor) {
            val labels = linkedSetOf<String>()
            hits.filter { it.actionableFor(kind) }
                .sortedWith(compareBy<RiskTarget> { it.area }.thenBy { it.id })
                .forEach { hit ->
                    val hitLabel = hit.label.trim()
                    if (hitLabel.isNotBlank()) labels += if (hit.checkable) "$hitLabel 开关" else hitLabel
                }
            labels.joinToString(" ").ifBlank { if (target.checkable) "$label 开关" else label }
        } else {
            if (target.checkable) "$label 开关" else label
        }
        if (hasScreen) {
            if (longPressAcceptor) {
                // A long-clickable child under an outer clickable container (or any overlapping
                // actionable control with different semantics) is ambiguous for the raw gesture:
                // fail closed by requiring confirmation and auditing every involved label.
                val conflictLabels = hits.filter { it.actionableFor(kind) && it.label.isNotBlank() }
                    .map { it.label.trim() }.distinct()
                if (conflictLabels.size > 1) {
                    return TapIntent(
                        target = target,
                        riskText = riskText,
                        forceConfirm = true,
                        forceReason = "坐标长按命中多个语义不同的重叠控件，无法唯一确定操作对象",
                    )
                }
                val coveredUnlabeled = hits.any { candidate ->
                    candidate.actionableFor(kind) && candidate.label.isBlank() &&
                        candidate.id != target.id
                }
                if (coveredUnlabeled) {
                    return TapIntent(
                        target = target,
                        riskText = riskText,
                        forceConfirm = true,
                        forceReason = "坐标长按命中被带标签容器覆盖的无可读标签控件，无法可靠判断操作对象",
                    )
                }
            } else {
                if (overlappingLabelAmbiguity(targets, px, py, kind)) {
                    return TapIntent(
                        target = target,
                        riskText = riskText,
                        forceConfirm = true,
                        forceReason = "坐标${actionWord}命中多个重叠控件，无法唯一确定操作对象",
                    )
                }
                // Any unlabeled actionable control under the point (including the exact same bounds
                // or any overlapping geometry) is an unknown object: force confirmation regardless
                // of relative areas.
                val coveredUnlabeled = targets.any { candidate ->
                    candidate.source != "ocr" && candidate.actionableFor(kind) && candidate.label.isBlank() &&
                        candidate.id != target.id && candidate.contains(px, py)
                }
                if (coveredUnlabeled) {
                    return TapIntent(
                        target = target,
                        riskText = riskText,
                        forceConfirm = true,
                        forceReason = "坐标${actionWord}命中被带标签容器覆盖的无可读标签控件，无法可靠判断操作对象",
                    )
                }
            }
        }
        if (label.isBlank()) {
            return TapIntent(
                target = target,
                riskText = riskText,
                forceConfirm = true,
                forceReason = "坐标${actionWord}命中无可读标签的控件，无法可靠判断操作对象",
            )
        }
        return TapIntent(target = target, riskText = riskText, forceConfirm = false)
    }

    /**
     * Coordinate tap classification with OCR fallback: content-drawn pages (games, Flutter/WebView
     * canvases) expose no labeled accessibility targets, so the only readable object under the point
     * may be an OCR "source=ocr" element. When the tree has no labeled target there, use the OCR
     * text as the risk label instead of forcing confirmation for every tap on recognized text.
     * Dangerous OCR text still reaches SafetyGate through [TapIntent.riskText].
     */
    fun classifyTap(
        targets: List<RiskTarget>,
        xNorm: Double,
        yNorm: Double,
        screenWidth: Int,
        screenHeight: Int,
    ): TapIntent {
        val tree = targets.filter { it.source != "ocr" }
        val base = classifyPoint(tree, xNorm, yNorm, screenWidth, screenHeight, PointActionKind.TAP)
        if (screenWidth <= 0 || screenHeight <= 0) return base
        val px = xNorm.coerceIn(0.0, 1000.0) / 1000.0 * screenWidth
        val py = yNorm.coerceIn(0.0, 1000.0) / 1000.0 * screenHeight
        val ocrHits = targets.filter {
            it.source == "ocr" && it.label.isNotBlank() && it.contains(px, py)
        }
        val allLabels = targets.filter { it.contains(px, py) && it.label.isNotBlank() }
            .sortedWith(compareBy<RiskTarget> { it.area }.thenBy { it.id })
            .map { it.label.replace('\n', ' ').trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
        val combinedRisk = RiskTextPolicy.join(base.riskText, allLabels)
        if (ocrHits.isEmpty()) {
            return if (combinedRisk == base.riskText) base else base.copy(riskText = combinedRisk)
        }
        val ocrTarget = ocrHits.minByOrNull { it.area }
        val ocrLabel = ocrTarget?.label?.trim().orEmpty()
        if (ocrLabel.isBlank()) return base
        if (base.target == null || base.riskText.isBlank()) {
            return TapIntent(
                target = base.target ?: ocrTarget,
                riskText = RiskTextPolicy.join(base.riskText, ocrLabel, allLabels),
                forceConfirm = false,
                forceReason = null,
            )
        }
        return base.copy(riskText = RiskTextPolicy.join(base.riskText, ocrLabel, allLabels))
    }

    fun classifyLongPress(
        targets: List<RiskTarget>,
        xNorm: Double,
        yNorm: Double,
        screenWidth: Int,
        screenHeight: Int,
    ): TapIntent = classifyPoint(targets, xNorm, yNorm, screenWidth, screenHeight, PointActionKind.LONG_PRESS)

    /**
     * Targets touched by a swipe path: geometric segment/rect intersection against every candidate
     * control (covers switches that sit between the start/mid/end sample points, B2), plus the
     * smallest control at the start, middle and end points for labels.
     */
    fun resolveSwipeTargets(
        targets: List<RiskTarget>,
        x1: Double,
        y1: Double,
        x2: Double,
        y2: Double,
        screenWidth: Int,
        screenHeight: Int,
    ): List<RiskTarget> {
        if (screenWidth <= 0 || screenHeight <= 0) return emptyList()
        val sx = x1.coerceIn(0.0, 1000.0) / 1000.0 * screenWidth
        val sy = y1.coerceIn(0.0, 1000.0) / 1000.0 * screenHeight
        val ex = x2.coerceIn(0.0, 1000.0) / 1000.0 * screenWidth
        val ey = y2.coerceIn(0.0, 1000.0) / 1000.0 * screenHeight
        val hits = linkedMapOf<Int, RiskTarget>()
        // Any control whose rectangle intersects the swipe segment.
        targets.forEach { target ->
            if (target.source == "ocr") return@forEach
            if (target.label.isBlank() && !target.checkable && !target.clickable) return@forEach
            if (segmentIntersectsRect(sx, sy, ex, ey, target.left, target.top, target.right, target.bottom)) {
                hits.putIfAbsent(target.id, target)
            }
        }
        // Sample points also contribute the smallest control under each point.
        listOf(
            x1 to y1,
            ((x1 + x2) / 2.0) to ((y1 + y2) / 2.0),
            x2 to y2,
        ).forEach { (xn, yn) ->
            val px = xn.coerceIn(0.0, 1000.0) / 1000.0 * screenWidth
            val py = yn.coerceIn(0.0, 1000.0) / 1000.0 * screenHeight
            val hit = pointTarget(targets, px, py) ?: return@forEach
            if (hit.label.isNotBlank() || hit.checkable) hits.putIfAbsent(hit.id, hit)
        }
        return hits.values.toList()
    }

    /** Liang–Barsky segment/axis-aligned-rectangle intersection test. */
    private fun segmentIntersectsRect(
        x0: Double,
        y0: Double,
        x1: Double,
        y1: Double,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ): Boolean {
        if (right <= left || bottom <= top) return false
        if (x0 in left.toDouble()..right.toDouble() && y0 in top.toDouble()..bottom.toDouble()) return true
        if (x1 in left.toDouble()..right.toDouble() && y1 in top.toDouble()..bottom.toDouble()) return true
        val dx = x1 - x0
        val dy = y1 - y0
        var t0 = 0.0
        var t1 = 1.0
        val p = doubleArrayOf(-dx, dx, -dy, dy)
        val q = doubleArrayOf(x0 - left, right - x0, y0 - top, bottom - y0)
        for (i in 0 until 4) {
            if (p[i] == 0.0) {
                if (q[i] < 0.0) return false
            } else {
                val t = q[i] / p[i]
                if (p[i] < 0.0) {
                    if (t > t1) return false
                    if (t > t0) t0 = t
                } else {
                    if (t < t0) return false
                    if (t < t1) t1 = t
                }
            }
        }
        return t0 <= t1
    }

    fun classifySwipe(
        targets: List<RiskTarget>,
        x1: Double,
        y1: Double,
        x2: Double,
        y2: Double,
        durationMs: Int?,
        screenWidth: Int,
        screenHeight: Int,
    ): SwipeIntent {
        val duration = (durationMs ?: DEFAULT_DURATION_MS).toLong()
        val distance = swipeDistance(x1, y1, x2, y2)
        val hits = resolveSwipeTargets(targets, x1, y1, x2, y2, screenWidth, screenHeight)
        val riskText = hits.joinToString(" ") { hit ->
            val label = hit.label.trim()
            if (hit.checkable) "$label 开关" else label
        }.trim()
        val checkableHit = hits.any { it.checkable }
        val scrollLike = distance >= MIN_SWIPE_DISTANCE && duration <= MAX_SCROLL_DURATION_MS
        if (!scrollLike) {
            // Short or long-press-like swipes are always confirmed, regardless of labels under the line.
            return SwipeIntent(
                readOnly = false,
                riskText = riskText,
                forceConfirm = true,
                forceReason = when {
                    distance < MIN_SWIPE_DISTANCE -> "滑动位移过小，可能构成点击或长按"
                    else -> "滑动持续时间过长，可能触发长按式操作"
                },
                targets = hits,
            )
        }
        if (checkableHit || riskText.isNotBlank()) {
            return SwipeIntent(
                readOnly = false,
                riskText = riskText,
                forceConfirm = checkableHit,
                forceReason = if (checkableHit) "滑动经过可切换控件，需由你手动确认" else null,
                targets = hits,
            )
        }
        return SwipeIntent(readOnly = true, riskText = "", forceConfirm = false, targets = hits)
    }

    /** Whether the gesture is a coordinate-only tap/swipe that must be blocked on FLAG_SECURE pages. */
    fun isCoordinateTap(name: String, hasElementId: Boolean): Boolean =
        name == "tap" && !hasElementId

    fun isCoordinateAction(name: String, hasElementId: Boolean): Boolean = when (name) {
        "tap", "long_press" -> !hasElementId
        "swipe" -> true
        "scroll" -> !hasElementId
        else -> false
    }
}
