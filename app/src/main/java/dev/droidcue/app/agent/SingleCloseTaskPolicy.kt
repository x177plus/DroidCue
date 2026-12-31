package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.ScreenElement

/**
 * Host-side semantic guard for a single "关闭 / 关掉当前弹窗" instruction.
 *
 * When several stacked popups or one popup revealing another are on screen, a vision model can
 * keep tapping close buttons and dismiss more layers than the user asked for. A generic single
 * close instruction must complete after one successful close action that changed the screen,
 * rather than continuing to close subsequent popups. Explicit multi-close instructions
 * ("关闭所有弹窗", "关闭弹窗和设置", "关闭然后...") are intentionally never matched.
 */
object SingleCloseTaskPolicy {
    private val TRAILING_PUNCTUATION = charArrayOf(
        '。', '．', '.', '！', '!', '？', '?', '，', ',', '；', ';',
    )
    private val LEADING_POLITE = Regex(
        "^(?:请|麻烦(?:你)?|帮我|帮忙|请帮我|请帮忙|麻烦帮我)+\\s*",
    )
    private val CN_CLOSE_VERB = Regex("^(?:关闭|关掉|关一下|关闭一下|退出)\\s*(?:一下)?\\s*")
    private val CN_TRAILING_SOFTENER = Regex("(?:吧|啊|呀|好吗|可以吗|谢谢)$")
    private val CN_TARGET_PREFIXES = listOf(
        "最顶层", "最上面", "屏幕上的", "屏幕上", "屏幕中", "画面上的", "画面上", "画面中",
        "界面上的", "界面上", "当前", "现在的", "现在", "这个", "那个", "这层", "一层",
        "弹出的", "弹出来的",
    )
    private val CN_ALLOWED_TARGETS = setOf(
        "", "弹窗", "弹框", "对话框", "提示框", "窗口", "界面", "页面", "广告", "广告弹窗",
        "遮罩", "浮层", "提示", "提示层", "它",
    )
    private val CN_CLICK_ALLOWED_TARGETS = CN_ALLOWED_TARGETS + setOf(
        "按钮", "图标", "关闭按钮", "关闭图标", "叉", "叉号",
    )
    // Single click-style close orders ("点击关闭", "点关闭按钮", "点击弹窗右上角的叉",
    // "点X按钮"): the click verb is followed either by a close verb + single-popup target or by
    // an unambiguous close icon (optionally prefixed with a popup noun/position and suffixed
    // with 按钮/图标).
    private val CN_CLICK_VERB = Regex("^(?:点击一下|点一下|点击|点掉|按下|按一下|点)\\s*")
    private val CN_CLOSE_ICON_TOKEN = "(?:关闭按钮|关闭图标|关闭|叉号|叉|×|✕|✖|✗|✘|❌|╳|x)"
    private val CN_CLOSE_ICON_TARGET = Regex(
        "^(?:(?:弹窗|弹框|对话框|提示框|窗口|界面|页面|广告|遮罩|浮层)(?:的)?)?" +
            "(?:(?:右上|左上|右下|左下)(?:角)?(?:的)?$CN_CLOSE_ICON_TOKEN|" +
            "(?:右上|左上|右下|左下)(?:角)?|$CN_CLOSE_ICON_TOKEN)" +
            "(?:按钮|图标)?$",
        RegexOption.IGNORE_CASE,
    )
    private val CN_MULTI_WORDS = listOf("所有", "全部", "每个", "每一个", "一起", "连续", "多次", "多次关闭")
    private val FOLLOW_UP_CONNECTOR = Regex("(?:然后|接着|随后|并且|同时|再|并|以及|和|[,，;；、])")
    private val EN_SINGLE_CLOSE = Regex(
        "^(?:please\\s+)?(?:close|dismiss|exit|kill)(?:\\s+(?:(?:the|this|current|that)\\s+)?(?:popup|pop-up|dialog|window|ad|advert|overlay|it)?)?\\s*[.!?]?$",
        RegexOption.IGNORE_CASE,
    )
    private val EN_MULTI_WORD = Regex("\\b(?:all|every|each|multiple|both)\\b", RegexOption.IGNORE_CASE)
    private val QUOTE_CHARS = charArrayOf(
        '「', '」', '『', '』', '“', '”', '‘', '’', '"', '\'', '【', '】', '[', ']',
    )
    private val CLOSE_PUNCT_CHARS = charArrayOf(
        '。', '．', '.', '！', '!', '？', '?', '，', ',', '；', ';', '：', ':',
    )
    private val QUOTED_SEGMENT = Regex("[「『“\"'【\\[]([^」』”\"'】\\]]+)[」』”\"'】\\]]")

    fun isSingleCloseInstruction(instruction: String): Boolean {
        var text = instruction.trim().trimEnd(*TRAILING_PUNCTUATION).trim()
        if (text.isEmpty() || text.contains('\n')) return false
        if (EN_MULTI_WORD.containsMatchIn(text)) return false
        if (FOLLOW_UP_CONNECTOR.containsMatchIn(text)) return false
        if (CN_MULTI_WORDS.any { text.contains(it) }) return false
        text = LEADING_POLITE.replace(text, "").trim()
        if (EN_SINGLE_CLOSE.matches(text)) return true
        CN_CLOSE_VERB.find(text)?.let { verb ->
            val target = normalizeCloseTarget(text.substring(verb.range.last + 1))
            return target in CN_ALLOWED_TARGETS
        }
        val click = CN_CLICK_VERB.find(text) ?: return false
        val rest = normalizeCloseTarget(text.substring(click.range.last + 1))
        CN_CLOSE_VERB.find(rest)?.let { verb ->
            val target = normalizeCloseTarget(rest.substring(verb.range.last + 1))
            if (target in CN_CLICK_ALLOWED_TARGETS) return true
        }
        return CN_CLOSE_ICON_TARGET.matches(rest)
    }

    private fun normalizeCloseTarget(raw: String): String {
        var target = CN_TRAILING_SOFTENER.replace(raw.trim(), "").trim()
        target = target.trim('「', '」', '『', '』', '“', '”', '‘', '’', '"', '\'', '【', '】', '[', ']')
        var changed = true
        while (changed && target.isNotEmpty()) {
            changed = false
            for (prefix in CN_TARGET_PREFIXES) {
                if (target.startsWith(prefix)) {
                    target = target.removePrefix(prefix).trim()
                    changed = true
                    break
                }
            }
        }
        return target
    }

    /**
     * Completion evidence for the single close guard:
     * - only a verified close-icon/close-button tap (element label/actionSummary target text such
     *   as 关闭/叉/×/close, or a direct close-visual target) may finish as "已关闭";
     * - a back key or a non-close tap (e.g. an ad/link that changed the page) never claims
     *   "已关闭" / verified=true, even when the screen changed;
     * - semantic pages require an observable screen change; canvas pages require a confirmed
     *   [CanvasVisualChange.CHANGED] (animated/ambiguous frames do not complete).
     */
    fun shouldCompleteAfterCloseAction(
        actionSucceeded: Boolean,
        readbackMissing: Boolean,
        screenChanged: Boolean?,
        canvasPage: Boolean = false,
        canvasVisualChange: CanvasVisualChange? = null,
        closeTargetVerified: Boolean = false,
        backKey: Boolean = false,
    ): Boolean {
        if (!actionSucceeded || readbackMissing) return false
        if (backKey || !closeTargetVerified) return false
        // Canvas pages (including sparse HUD/ad-SDK/WebView text canvases) never reflect a close
        // in the accessibility tree; judge them by the confirmed screenshot change instead of
        // readable-semantics text. Semantic pages still require a real tree change.
        return if (canvasPage) {
            canvasVisualChange == CanvasVisualChange.CHANGED
        } else {
            screenChanged == true
        }
    }

    /**
     * True when the element itself is a close control (strict label/description evidence).
     */
    fun isCloseTargetElement(element: ScreenElement): Boolean =
        isCloseTargetEvidence(
            elementText = element.completeTextContext(),
            targetText = element.readableName,
        )

    /**
     * Binds close completion to the actual tap landing:
     * - an elementId tap must point at a close-evidence element;
     * - a coordinate tap (0-1000 normalized) must fall inside a close-evidence element's bounds.
     * Returns the landed close element, or null for ads/links/other controls/blank points.
     */
    fun closeTapTarget(
        elementId: Int?,
        tappedElement: ScreenElement?,
        tapX: Double?,
        tapY: Double?,
        snapshotWidth: Int,
        snapshotHeight: Int,
        beforeElements: List<ScreenElement>,
    ): ScreenElement? {
        if (elementId != null) {
            return tappedElement?.takeIf { isCloseTargetElement(it) }
        }
        if (tapX == null || tapY == null || !tapX.isFinite() || !tapY.isFinite()) return null
        if (tapX !in 0.0..1000.0 || tapY !in 0.0..1000.0) return null
        if (snapshotWidth <= 0 || snapshotHeight <= 0) return null
        val px = tapX / 1000.0 * snapshotWidth
        val py = tapY / 1000.0 * snapshotHeight
        return beforeElements
            .filter { isCloseTargetElement(it) }
            .filter { element ->
                val bounds = element.bounds ?: return@filter false
                px >= bounds.left - BOUNDS_EPS && px <= bounds.right + BOUNDS_EPS &&
                    py >= bounds.top - BOUNDS_EPS && py <= bounds.bottom + BOUNDS_EPS
            }
            .minByOrNull { element ->
                val bounds = element.bounds!!
                bounds.width().toLong() * bounds.height().toLong()
            }
    }

    /**
     * True when the tapped close evidence element itself is gone after the action. A remaining
     * close control from a deeper stacked popup does not keep the tapped one "present": only a
     * close element still at the same bounds (or with the same label when bounds are unknown)
     * counts as remaining.
     */
    fun closeTargetDisappeared(
        tappedTarget: ScreenElement,
        afterElements: List<ScreenElement>,
    ): Boolean {
        val remainingClose = afterElements.filter { isCloseTargetElement(it) }
        if (remainingClose.isEmpty()) return true
        val targetBounds = tappedTarget.bounds
        val targetLabel = tappedTarget.readableName.trim().lowercase()
        return remainingClose.none { candidate ->
            val candidateBounds = candidate.bounds
            if (targetBounds == null || candidateBounds == null) {
                candidate.readableName.trim().lowercase() == targetLabel
            } else {
                boundsOverlap(targetBounds, candidateBounds)
            }
        }
    }

    /**
     * Page identity guard for close completion: a tap that switched app/window or replaced the
     * page structure is a page jump, not "the popup on the same base page closed".
     */
    fun samePageContext(
        beforePackage: String,
        afterPackage: String,
        beforeWindowIdentity: String,
        afterWindowIdentity: String,
        sameBasePage: Boolean,
    ): Boolean {
        if (beforePackage != afterPackage) return false
        if (beforeWindowIdentity.isNotBlank() &&
            (afterWindowIdentity.isBlank() || beforeWindowIdentity != afterWindowIdentity)
        ) return false
        return sameBasePage
    }

    private fun boundsOverlap(a: android.graphics.Rect, b: android.graphics.Rect): Boolean =
        a.left <= b.right && b.left <= a.right && a.top <= b.bottom && b.top <= a.bottom

    /**
     * True when a tapped element label or step action summary proves the tap hit a close control
     * (e.g. 关闭 / 关闭按钮 / × / Close / 关闭弹窗 / 右上角的叉). Settings rows like 关闭蓝牙 and
     * plain ad/page labels like 广告 never count.
     */
    fun isCloseTargetEvidence(
        elementText: String = "",
        actionSummary: String = "",
        targetText: String = "",
    ): Boolean {
        val candidates = buildList {
            for (raw in listOf(elementText, actionSummary, targetText)) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                add(trimmed)
                QUOTED_SEGMENT.findAll(trimmed).forEach { match ->
                    add(match.groupValues[1].trim())
                }
                listOf("点击一下", "点一下", "点击", "按一下", "按下", "点").firstOrNull {
                    trimmed.startsWith(it)
                }?.let { prefix ->
                    add(trimmed.removePrefix(prefix).trim())
                }
            }
            addAll(elementText.split('\n').map { it.trim() })
        }
        return candidates.any { isCloseEvidenceText(it) }
    }

    private fun isCloseEvidenceText(raw: String): Boolean {
        val t = raw.trim().trim(*QUOTE_CHARS).trim(*CLOSE_PUNCT_CHARS).trim()
        if (t.isEmpty()) return false
        if (t.equals("x", ignoreCase = true) || t.equals("close", ignoreCase = true) ||
            t.equals("dismiss", ignoreCase = true) || t.equals("close button", ignoreCase = true)
        ) {
            return true
        }
        // Strict shared close-control predicate: standalone symbols/phrases and explicit close
        // structures only. `×2`/`2×`/`3×5`/`交叉`/`叉烧`/`关闭蓝牙`/`关闭自动更新` never count.
        return FastCommands.isCloseElementLabel(t) || FastCommands.isCloseIconTarget(t)
    }

    fun screenHasReadableSemantics(
        pageText: String,
        elementTexts: List<String>,
    ): Boolean = pageText.isNotBlank() || elementTexts.any { it.isNotBlank() }

    fun completionSummary(): String = "已关闭"

    private const val BOUNDS_EPS = 1.0
}
