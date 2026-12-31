package dev.droidcue.app.accessibility

import android.graphics.Rect
import dev.droidcue.app.data.Selector
import dev.droidcue.app.execution.GestureDispatchState
import dev.droidcue.app.safety.RiskTextPolicy
import dev.droidcue.app.safety.SecureScreenState
import java.security.MessageDigest

data class ScreenElement(
    val id: Int,
    val text: String,
    val description: String,
    val hint: String,
    val viewId: String,
    val className: String,
    val bounds: Rect?,
    val clickable: Boolean,
    val longClickable: Boolean,
    val scrollable: Boolean,
    val editable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val enabled: Boolean,
    val packageName: String,
    val source: String = "tree",
    val labelHint: String = "",
    /** Window identity (id/title/root class) this node was observed in; input receiver binding. */
    val windowIdentity: String = "",
    /** Stable form/location context (ancestor path + bounds) for input receivers. */
    val formContext: String = "",
    /**
     * H-02/H-03: original untrimmed node text preserved for strict input readback/verification.
     * [text] stays the display/search-normalized (trimmed) projection; null falls back to [text].
     */
    val inputRawText: String? = null,
    /**
     * True for dynamic-page controls whose observed text/description (e.g. rotating search
     * placeholders on an animated home page) is mutated by the app itself. Snapshot-to-live target
     * resolution still requires identical bounds/class/viewId/flags/formContext/window, but ignores
     * the volatile label fields. Static pages leave this false (strict label equality).
     */
    val volatileObservedText: Boolean = false,
) {
    val label: String
        get() = labelHint.ifBlank { text.ifBlank { description }.ifBlank { hint } }

    /**
     * N-03: complete text fields of this single element (text/description/hint/labelHint),
     * deduplicated while preserving field order. Visible-text success checks must evaluate the
     * whole element context so a secondary field ("false"/"否"/"发送成功 false") cannot be
     * ignored just because label prefers text.
     */
    fun completeTextContext(): String =
        listOf(text, description, hint, labelHint)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n")

    /** Never-blank human-readable name for confirmations and step summaries. */
    val readableName: String
        get() = label.trim().ifBlank { if (checkable) "开关" else "元素" }

    /**
     * Complete risk text for this element: text/description/hint/labelHint are all considered so
     * a destructive description cannot hide behind benign visible text (B1).
     */
    val riskLabel: String
        get() = RiskTextPolicy.element(text, description, hint, labelHint)

    /**
     * Stable semantic name of the control for effective-target conflict detection. Excludes the
     * EditText hint (placeholder text such as "搜索或输入网址"), which is not a different
     * control's meaning and often differs between an input and its clickable wrapper; [riskLabel]
     * keeps every field for risk-word scanning. A synthetic/inferred alias ([labelHint]) wins.
     */
    val semanticLabel: String
        get() = labelHint.ifBlank { RiskTextPolicy.join(text, description) }.ifBlank { label }

    val boundsText: String
        get() = bounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: ""

    val selector: Selector
        get() = Selector(
            text = text.takeIf { it.isNotBlank() },
            resourceId = viewId.takeIf { it.isNotBlank() },
            contentDescription = description.takeIf { it.isNotBlank() },
            bounds = boundsText.takeIf { it.isNotBlank() },
        )

    fun promptLine(): String {
        val flags = buildList {
            if (clickable) add("clickable")
            if (longClickable) add("longClickable")
            if (scrollable) add("scrollable")
            if (editable) add("editable")
            if (checkable) {
                add("checkable")
                add("checked=$checked")
            }
            if (!enabled) add("disabled")
        }.joinToString(",")
        val label = label.replace("\n", " ").take(60).ifBlank { if (checkable) "未命名开关" else "" }
        val idPart = if (viewId.isNotBlank()) " id=$viewId" else ""
        val state = if (flags.isNotBlank()) " [$flags]" else ""
        return "[$id] $className \"$label\"$idPart$state (${boundsText})"
    }
}

/**
 * Keeps normalized-coordinate mapping aligned with the screenshot orientation. On some games /
 * services currentWindowMetrics can report portrait bounds while the screenshot is landscape
 * (or the reverse); swapping the snapshot dimensions prevents every visual tap from landing at a
 * rotated/compressed position.
 */
internal fun orientSnapshotSize(
    width: Int,
    height: Int,
    screenshotWidth: Int,
    screenshotHeight: Int,
): Pair<Int, Int> {
    if (width <= 0 || height <= 0 || screenshotWidth <= 0 || screenshotHeight <= 0) return width to height
    val displayLandscape = width > height
    val shotLandscape = screenshotWidth > screenshotHeight
    return if (displayLandscape == shotLandscape) width to height else height to width
}

data class UiSnapshot(
    val id: String,
    val packageName: String,
    val windowPackages: List<String>,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val timestamp: Long,
    val elements: List<ScreenElement>,
    val pageText: String,
    val fingerprint: String,
    val busy: Boolean,
    val hasSensitiveField: Boolean,
    val screenshotBase64: String? = null,
    val screenshotWidth: Int = 0,
    val screenshotHeight: Int = 0,
    val secureBlocked: Boolean = false,
    val ocrApplied: Boolean = false,
    /**
     * True when the sensitive-field scan could not prove the screen is clean (budget exhausted,
     * unreadable application window, or tree traversal truncated). Callers must fail closed:
     * never upload screenshots or auto-execute against an unknown screen.
     */
    val sensitiveScanIncomplete: Boolean = false,
    /** Window-change version this snapshot's tree was captured at (reused by Live frame capture). */
    val windowVersion: Long = 0L,
    /** Content/text-change version this snapshot's tree and sensitive scan correspond to. */
    val contentVersion: Long = 0L,
    /**
     * True when the screenshot capability was actually probed for this snapshot. Tree-only captures
     * (skipScreenshot) leave it false so coordinate actions fail closed until a probe succeeds.
     */
    val secureProbed: Boolean = true,
    /**
     * Stable window identity of the active window at capture time (window id/title/root class).
     * Bound into POST_DISPATCH page-context checks (B3); empty when it could not be obtained.
     */
    val windowIdentity: String = "",
    /**
     * H5-06: true only when the accessibility window list was actually read successfully. A
     * failure must never be treated as an empty/missing chooser window list.
     */
    val windowsReadOk: Boolean = true,
    /**
     * True when this snapshot was captured while the foreground package was in a sustained
     * accessibility animation burst. Continuity/dispatch checks then compare the structural
     * skeleton via [DynamicScreenPolicy] instead of mutable animated text/bounds. Static pages
     * leave this false and keep strict full-content fingerprint/context checks.
     */
    val dynamicContent: Boolean = false,
    /**
     * True when motion or a transition was observed while this snapshot was captured (recent
     * animation events, content changes during capture, or a window version change). Ordinary
     * actions may use live moved-target resolution or one conditional fresh-capture refinement;
     * a short bounded post-capture probe may turn this false when the page fingerprint is still
     * identical. Sustained animated pages also keep [dynamicContent] true.
     */
    val unsettled: Boolean = false,
    /**
     * True when the captured page (DroidCue's own UI) contains secret controls such as API key
     * fields, Bearer Token, web access code or lock credentials. Their elements are filtered out
     * of [elements]/[pageText]; this flag lets execution paths attribute generic reveal/copy/refresh
     * labels to secret operations and refuse them.
     */
    val hasSecretControls: Boolean = false,
) {
    /** Tri-state screenshot capability: allowed / FLAG_SECURE blocked / not yet probed. */
    val secureState: SecureScreenState
        get() = when {
            secureBlocked -> SecureScreenState.SECURE_BLOCKED
            !secureProbed -> SecureScreenState.UNPROBED
            else -> SecureScreenState.ALLOWED
        }

    fun element(id: Int): ScreenElement? = elements.firstOrNull { it.id == id }

    /**
     * Resolves a selector through the shared strict [SelectorTargetResolver]: every selector field
     * must match the SAME unique visible/enabled node. Substring "loose" matching is opt-in only
     * and never used for dangerous actions, postconditions or switch readback (H8).
     */
    fun find(selector: Selector?, allowLooseSubstring: Boolean = false): ScreenElement? {
        if (selector == null || selector.isEmpty) return null
        fun candidateOf(element: ScreenElement) = SelectorCandidate(
            bounds = element.bounds?.let { ElementBounds(it.left, it.top, it.right, it.bottom) },
            viewId = element.viewId,
            text = element.text,
            description = element.description,
            label = element.label,
            className = element.className,
            packageName = element.packageName,
            clickable = element.clickable,
            longClickable = element.longClickable,
            scrollable = element.scrollable,
            editable = element.editable,
            checkable = element.checkable,
            checked = element.checked,
            enabled = element.enabled,
            visible = true,
        )
        val treeItems = elements.withIndex().filter { it.value.source != "ocr" }
        val ocrItems = elements.withIndex().filter { it.value.source == "ocr" }
        fun resolveIn(items: List<IndexedValue<ScreenElement>>): ElementResolveResult {
            if (items.isEmpty()) return ElementResolveResult.NotFound
            return SelectorTargetResolver.resolve(
                selector, items.map { candidateOf(it.value) }, allowLooseSubstring,
            )
        }
        // Tree elements take priority over OCR duplicates (文档：树元素优先命中), but each group is
        // resolved uniquely through the same strict resolver — ambiguity is never guessed.
        val treeResult = resolveIn(treeItems)
        if (treeResult is ElementResolveResult.Unique) return treeItems[treeResult.index].value
        if (treeResult is ElementResolveResult.Ambiguous) return null
        val ocrResult = resolveIn(ocrItems)
        return (ocrResult as? ElementResolveResult.Unique)?.let { ocrItems[it.index].value }
    }

    fun containsText(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val successNeedle = VisibleTextMatcher.hasSuccessSemantics(text)
        var elementContainedNeedle = false
        var sawPositiveMatch = false
        for ((index, element) in elements.withIndex()) {
            val context = element.completeTextContext()
            if (context.isEmpty()) continue
            if (VisibleTextMatcher.contains(context, text)) {
                elementContainedNeedle = true
                if (!successNeedle) return true
                // N-03/M-1 (v0.15.24): evaluate the complete element context, then pair each
                // matched field/line with a directly adjacent standalone result value. Any
                // contradicted matching anchor fails closed so an OCR/tree duplicate anchor
                // without its own adjacent value cannot resurrect a rejected success result.
                if (elementMatchLooksLikeFailure(elements, element, index, text, context)) return false
                sawPositiveMatch = true
            } else if (context.contains(text)) {
                // The needle appears in this element only in a negated/same-element-negative
                // context: never let a label-only pageText resurrect it.
                elementContainedNeedle = true
            }
        }
        if (elementContainedNeedle) return sawPositiveMatch
        return VisibleTextMatcher.contains(pageText, text)
    }

    private fun elementMatchLooksLikeFailure(
        elements: List<ScreenElement>,
        element: ScreenElement,
        elementIndex: Int,
        needle: String,
        context: String,
    ): Boolean {
        if (VisibleTextMatcher.looksLikeFailure(context)) return true
        val adjacent = VisibleTextMatcher.adjacentResultStatusValue(elements, element, elementIndex)
            ?: return false
        if (VisibleTextMatcher.isNegativeResultStatusValue(adjacent)) return true
        val anchors = listOf(element.text, element.description, element.hint, element.labelHint)
            .flatMap { it.lines() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return anchors.any { anchor ->
            (VisibleTextMatcher.contains(anchor, needle) || anchor.contains(needle)) &&
                VisibleTextMatcher.looksLikeFailure("$anchor\n$adjacent")
        }
    }

    fun promptText(): String = buildString {
        appendLine("当前前台包名: $packageName")
        appendLine("屏幕: ${width}x${height}, rotation=$rotation, snapshot_id=$id")
        if (windowPackages.isNotEmpty()) appendLine("可见窗口包名: ${windowPackages.joinToString(", ")}")
        if (busy) appendLine("界面可能仍在加载")
        if (unsettled || dynamicContent) {
            appendLine("本次观察时界面可能有动画或切换，目标位置可能仍在变化；若目标被遮挡或看不清可先调用 wait 后重新观察，使用元素编号点击会自动跟随目标当前位置。")
        }
        if (secureBlocked) appendLine("截图不可用（FLAG_SECURE 或系统限制），仅使用界面树")
        else if (secureState == SecureScreenState.UNPROBED) appendLine("本轮未探测截图能力，禁止使用坐标手势，仅可使用界面树元素动作")
        if (hasSensitiveField) appendLine("检测到密码/验证码输入框（已过滤，不要尝试读取或输入）")
        val treeElements = if (ocrApplied) elements.filter { it.source != "ocr" } else elements
        // Zero-bounds tree nodes (hidden app-bar containers, unselected tab labels, etc.) are not
        // visible/actionable on screen. Offering them to the model made it pick an untappable
        // elementId (e.g. a hidden "搜索" container with empty bounds) instead of the visible
        // search box or a screenshot coordinate; only visible tree elements are listed for actions.
        val visibleTreeElements = treeElements.filter { it.bounds != null || it.boundsText.isNotBlank() }
        val ocrElements = if (ocrApplied) elements.filter { it.source == "ocr" } else emptyList()
        if (visibleTreeElements.any { it.checkable }) {
            appendLine("提示：带 checked=true/false 的开关元素已关联可读名称；操作开关优先用它自己的元素编号，不要盲猜坐标。")
        }
        appendLine("可交互/可见元素（使用元素编号）:")
        visibleTreeElements.take(100).forEach { appendLine(it.promptLine()) }
        if (visibleTreeElements.size > 100) appendLine("… 已省略 ${visibleTreeElements.size - 100} 个元素")
        if (ocrElements.isNotEmpty()) {
            appendLine("截图 OCR 补充文本（离线识别，坐标为屏幕像素，source=ocr）:")
            ocrElements.forEach { element ->
                val text = element.label.replace("\n", " ").take(60)
                appendLine("[${element.id}] \"$text\" (${element.boundsText})")
            }
        }
    }
}

/** H5-06: explicit result of reading the accessibility window list (never inferred from packages). */
data class VisibleWindowPackages(
    val readOk: Boolean,
    val packages: List<String>,
)

sealed class CaptureResult {
    data class Ok(val snapshot: UiSnapshot) : CaptureResult()
    data class Blocked(val packageName: String, val code: String, val message: String) : CaptureResult()
    data class Error(val message: String) : CaptureResult()
}

enum class TargetLookupStatus { FOUND, NOT_FOUND, AMBIGUOUS, INCOMPLETE, NO_WINDOW }

/**
 * Live full-node-range target resolution for Workflow element actions (B2/H7): uses the same
 * `collectNodes` scan range as execution, so a target beyond the 120-element snapshot cap can be
 * assessed and bound instead of silently producing an empty approved set.
 */
data class LiveTargetScope(
    val status: TargetLookupStatus,
    val target: ScreenElement?,
    /** All visible nodes within the scan range (ids stable for risk/effective-target binding). */
    val elements: List<ScreenElement>,
    val packageName: String,
    val windowVersion: Long,
    val contentVersion: Long,
    /** B-02/H-02: window identity of the live scan (same as snapshot capture). */
    val windowIdentity: String = "",
)

/** Point-in-time safety state used to re-validate a frame right before network upload. */
data class LiveFrameSafetyState(
    val deviceLocked: Boolean,
    val activePackage: String,
    val windowPackages: List<String>,
    val windowChangeVersion: Long,
    val sensitiveFieldDetected: Boolean,
    /** True when the window scan could not complete: treated as unsafe (fail closed). */
    val sensitiveScanIncomplete: Boolean = false,
    /** Content/text-change version the scan corresponds to. */
    val contentVersion: Long = 0L,
)

sealed class ActionResult {
    /**
     * H-09: structured completion fact. [dispatched] is true only when a real device side effect
     * was accepted at the system boundary; [noOp] marks an already-satisfied target with no click.
     */
    data class Success(
        val message: String,
        val dispatched: Boolean = false,
        val noOp: Boolean = false,
        val gestureState: GestureDispatchState? = null,
    ) : ActionResult()
    data class Blocked(
        val packageName: String,
        val code: String,
        val message: String,
        /** Real side effect accepted before a post-dispatch safety/readback block. */
        val dispatched: Boolean = false,
    ) : ActionResult()
    data class Failure(
        val message: String,
        val stale: Boolean = false,
        /** True when the action was stopped before dispatch (cancellation/connection stale). */
        val cancelled: Boolean = false,
        /**
         * True when a side-effect gesture may have been accepted by the system but its final
         * outcome is unknown (e.g. callback timeout/cancellation). Callers must not auto-retry.
         */
        val uncertain: Boolean = false,
        /**
         * True when a side effect was actually accepted by Android even though the final postcheck
         * failed (e.g. a switch click that changed to an unexpected state, or a text input whose
         * readback did not match). Never derive this from error text.
         */
        val dispatched: Boolean = false,
        /** Four-state coordinate gesture outcome when this failure came from dispatchGesture. */
        val gestureState: GestureDispatchState? = null,
        /** True for a genuine first tree lookup miss (selector target absent), allowing OCR fallback. */
        val notFound: Boolean = false,
        /**
         * M2: Android accepted a side effect and the readback explicitly reported a value/content
         * mismatch (e.g. truncated WebView input). Structured classification, independent of text.
         */
        val postcheckMismatch: Boolean = false,
        /** M8-01: step-local wait deadline carried into the final earliest-source resolver. */
        val localDeadlineElapsedMs: Long? = null,
    ) : ActionResult() {
        /** True when the system may already have applied a side effect for this action. */
        val sideEffectStarted: Boolean
            get() = dispatched || uncertain ||
                gestureState == GestureDispatchState.CANCELLED_AFTER_START ||
                gestureState == GestureDispatchState.UNKNOWN
    }
    /** Multi-receiver link handed to the user; automation pauses until the user chooses. */
    data class TakeOver(
        val message: String,
        val packageName: String = "",
        /** H5-06: real candidate receivers frozen from the chooser Intent. */
        val receiverCandidates: List<String> = emptyList(),
    ) : ActionResult()
}

private val COUNTDOWN_TOKEN = Regex("""(?i)[（(]\s*\d{1,4}\s*(?:s|sec|秒)\s*[)）]""")

internal fun normalizeCountdownText(value: String): String =
    if (COUNTDOWN_TOKEN.containsMatchIn(value)) COUNTDOWN_TOKEN.replace(value, "()") else value

internal fun ScreenElement.hasCountdownToken(): Boolean =
    COUNTDOWN_TOKEN.containsMatchIn(text) ||
        COUNTDOWN_TOKEN.containsMatchIn(description) ||
        COUNTDOWN_TOKEN.containsMatchIn(hint) ||
        COUNTDOWN_TOKEN.containsMatchIn(labelHint)

/**
 * True when the page shows a ticking countdown label (e.g. system permission dialog's
 * "禁止（5s）"). Such countdowns update every second while buttons/layout stay the same, so their
 * numeric seconds and the small width-driven button bounds changes must not invalidate a
 * just-observed snapshot during pre-dispatch verification.
 */
internal fun UiSnapshot.hasCountdownVolatileText(): Boolean =
    elements.any { it.source != "ocr" && it.hasCountdownToken() }

/**
 * Page-context identity used by POST_DISPATCH (B3):
 * - every NON-target element contributes its full stable page identity, INCLUDING clickable/editable
 *   labels (e.g. a clickable contact title), text/desc/hint/viewId/class/flags; only bounds are
 *   omitted so an IME layout shift does not look like a different page;
 * - the approved input target contributes only its stable attributes (viewId/class/package/flags),
 *   excluding the fields the action itself may change (text/description/hint/labelHint/checked/bounds);
 * - when no unique target can be matched, no element is excluded (conservative).
 * OCR elements are synthetic and never participate in the page context.
 *
 * B3: [elements] must come from the full-range scan used for execution (collectNodes /
 * MAX_NODE_SCAN range), NEVER from the 120-element snapshot summary cap. [complete] is false when
 * the scan was truncated (budget/depth/child-read failure), in which case the page identity cannot
 * be proven and dispatch must fail closed.
 */
data class PageContextEvidence(
    val fingerprint: String,
    /** True when at least one non-target element carries semantic text/description/hint. */
    val hasSemanticEvidence: Boolean,
    /** False when the underlying scan was truncated/incomplete. */
    val complete: Boolean = true,
)

fun pageContextEvidence(
    packageName: String,
    elements: List<ScreenElement>,
    target: ElementTargetSpec? = null,
    scanComplete: Boolean = true,
): PageContextEvidence {
    val treeElements = elements.filter { it.source != "ocr" }
    val targetIndex = if (target != null) {
        treeElements.indices.filter { treeElements[it].matchesContextTarget(target) }.singleOrNull()
    } else {
        null
    }
    var semantic = false
    val raw = buildString {
        append(packageName).append('|')
        treeElements.forEachIndexed { index, element ->
            if (index == targetIndex) {
                append("T\u0001")
                append(element.viewId).append('\u0001')
                append(element.className).append('\u0001')
                append(element.packageName).append('\u0001')
                append(element.editable).append('\u0001')
                append(element.clickable).append('\u0001')
                append(element.longClickable).append('\u0001')
                append(element.checkable).append('\u0001')
                append(element.scrollable).append('\u0001')
                append(element.enabled).append('\u0001')
            } else {
                if (element.text.isNotBlank() || element.description.isNotBlank() ||
                    element.hint.isNotBlank() || element.labelHint.isNotBlank()
                ) {
                    semantic = true
                }
                append("N\u0001")
                append(normalizeCountdownText(element.text)).append('\u0001')
                append(normalizeCountdownText(element.description)).append('\u0001')
                append(normalizeCountdownText(element.hint)).append('\u0001')
                append(normalizeCountdownText(element.labelHint)).append('\u0001')
                append(element.viewId).append('\u0001')
                append(element.className).append('\u0001')
                append(element.packageName).append('\u0001')
                append(element.clickable).append('\u0001')
                append(element.longClickable).append('\u0001')
                append(element.scrollable).append('\u0001')
                append(element.editable).append('\u0001')
                append(element.checkable).append('\u0001')
                append(element.checked).append('\u0001')
                append(element.enabled).append('\u0001')
            }
        }
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
    return PageContextEvidence(
        fingerprint = digest.take(6).joinToString("") { "%02x".format(it) },
        hasSemanticEvidence = semantic,
        complete = scanComplete,
    )
}

private fun ScreenElement.matchesContextTarget(target: ElementTargetSpec): Boolean {
    if (target.packageName.isNotBlank() && packageName.isNotBlank() && target.packageName != packageName) return false
    if (target.className.isNotBlank() && target.className != className) return false
    if (target.viewId.isNotBlank() && target.viewId != viewId) return false
    if (target.editable != null && target.editable != editable) return false
    if (target.checkable != null && target.checkable != checkable) return false
    if (target.clickable != null && target.clickable != clickable) return false
    if (target.scrollable != null && target.scrollable != scrollable) return false
    if (target.viewId.isBlank() && target.className.isBlank()) {
        val tb = target.bounds ?: return false
        val eb = bounds ?: return false
        if (tb.left != eb.left || tb.top != eb.top || tb.right != eb.right || tb.bottom != eb.bottom) return false
    }
    return true
}

/** Convenience fingerprint (no target exclusion). */
fun pageContextFingerprint(packageName: String, elements: List<ScreenElement>): String =
    pageContextEvidence(packageName, elements).fingerprint

fun fingerprintOf(packageName: String, elements: List<ScreenElement>, includeChecked: Boolean = true): String {
    val raw = buildString {
        append(packageName).append('|')
        elements.forEach {
            val countdown = it.hasCountdownToken()
            append(normalizeCountdownText(it.text)).append('\u0001')
            append(normalizeCountdownText(it.description)).append('\u0001')
            append(normalizeCountdownText(it.hint)).append('\u0001')
            append(normalizeCountdownText(it.labelHint)).append('\u0001')
            append(it.viewId).append('\u0001')
            append(it.className).append('\u0001')
            append(it.packageName).append('\u0001')
            append(it.source).append('\u0001')
            if (includeChecked) append(it.checked).append('\u0001')
            append(it.enabled).append('\u0001')
            append(it.clickable).append('\u0001')
            append(it.longClickable).append('\u0001')
            append(it.scrollable).append('\u0001')
            append(it.editable).append('\u0001')
            append(it.checkable).append('\u0001')
            // Countdown labels re-measure every second; their 1-2px width-driven bounds churn
            // must not invalidate an otherwise identical dialog.
            append(if (countdown) "" else it.boundsText).append('\u0001')
        }
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
    return digest.take(6).joinToString("") { "%02x".format(it) }
}
