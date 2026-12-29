package dev.droidcue.app.accessibility

/**
 * Shared loading/transition stability policy (v0.15.27).
 *
 * Cold-launch loading pages and short transitions often expose a sparse/blank tree, a loading
 * indicator or a transient truncated traversal. Consumers must wait a bounded time for the page to
 * settle before showing it to the model or deciding it is a sensitive-screen scan failure.
 * Safety flags are never cleared here: a snapshot that still reports
 * [UiSnapshot.sensitiveScanIncomplete] remains fail-closed for every caller.
 */
object SnapshotStabilityPolicy {
    /** Poll interval while waiting for a busy/loading/blank page to settle. */
    const val RETRY_DELAY_MS: Long = 320L
    /** Upper bound for waiting on a loading/blank/transition page (loading indicators / sparse tree). */
    const val LOADING_MAX_WAIT_MS: Long = 4_000L
    /** Post-action readback uses a similar bounded wait so cold launches can finish loading. */
    const val READBACK_MAX_WAIT_MS: Long = 4_000L
    const val READBACK_RETRY_DELAY_MS: Long = 280L
    /** Content-rich pages with an incomplete scan get one short confirmation retry, then fail closed. */
    const val INCOMPLETE_CONTENT_ATTEMPTS: Int = 2

    enum class StabilityNeed { NONE, LOADING, INCOMPLETE_CONTENT }

    private val LOADING_TEXTS = setOf(
        "加载中", "正在加载", "加载", "载入中", "正在载入", "正在进入", "正在打开", "正在启动",
        "正在初始化", "初始化中", "正在刷新", "刷新中", "正在获取", "请稍候", "请稍等",
        "loading", "please wait", "loading data", "starting", "please wait...",
    )
    private val LOADING_PREFIXES = listOf("正在加载", "正在进入", "正在打开", "正在启动", "正在初始化", "请稍候")
    private val FAILURE_WORDS = listOf("失败", "错误", "异常", "完成", "成功")
    private val PERCENT_ONLY = Regex("^\\d{1,3}\\s*%$")
    private val LOADING_TRAILING = charArrayOf('…', '.', '。', '!', '！', '~', ' ')

    /** Normalizes a short loading indicator label (trims trailing ellipsis/punctuation, lowercase). */
    fun normalizeLoadingText(raw: String): String =
        raw.trim().trimEnd(*LOADING_TRAILING).trim().lowercase()

    /**
     * True for short loading/transition indicator texts such as "正在加载…", "加载中", "Loading",
     * "请稍候", "正在进入". Long body sentences are never treated as loading indicators.
     */
    fun isBusyText(raw: String): Boolean {
        val normalized = normalizeLoadingText(raw)
        if (normalized.isEmpty() || normalized.length > 18) return false
        if (normalized in LOADING_TEXTS) return true
        if (FAILURE_WORDS.any { normalized.contains(it) }) return false
        return LOADING_PREFIXES.any { normalized.startsWith(it) }
    }

    /**
     * Classifies one element as a loading indicator. ProgressBar counts when it has no label or a
     * loading label; inline percentage progress bars (e.g. app-market install buttons showing "0%")
     * are not page-loading indicators and must not mark the whole page busy.
     */
    fun isBusyElement(
        className: String,
        text: String,
        description: String,
        labelHint: String,
    ): Boolean {
        if (isBusyText(text) || isBusyText(description) || isBusyText(labelHint)) return true
        if (className.contains("ProgressBar", ignoreCase = true)) {
            val label = listOf(text, description, labelHint).firstOrNull { it.isNotBlank() }.orEmpty().trim()
            if (label.isBlank()) return true
            if (PERCENT_ONLY.matches(label)) return false
        }
        return false
    }

    fun isBusyElements(elements: List<ScreenElement>): Boolean = elements.any {
        it.source != "ocr" && isBusyElement(it.className, it.text, it.description, it.labelHint)
    }

    fun isBusy(snapshot: UiSnapshot): Boolean = isBusyElements(snapshot.elements)

    /**
     * Sparse/blank page heuristic: no tree content, or at most one text-bearing element with no
     * actionable controls and a very short page text (loading/splash/transition pages).
     */
    fun looksLikeLoadingOrBlank(snapshot: UiSnapshot): Boolean {
        if (snapshot.busy) return true
        val tree = snapshot.elements.filter { it.source != "ocr" }
        val textCount = tree.count { it.label.isNotBlank() }
        val actionable = tree.count { it.clickable || it.editable || it.checkable || it.scrollable }
        val pageChars = snapshot.pageText.trim().length
        if (tree.isEmpty() && pageChars == 0) return true
        if (textCount <= 1 && actionable == 0 && pageChars <= 24) return true
        if (tree.isNotEmpty() && tree.all {
                it.label.isBlank() || isBusyElement(it.className, it.text, it.description, it.labelHint)
            }
        ) return true
        return false
    }

    /**
     * LOADING: busy page or an incomplete scan on a loading/blank/transition page -> wait up to the
     * loading budget. INCOMPLETE_CONTENT: content-rich page whose scan failed -> one short retry and
     * then fail closed.
     */
    fun stabilityNeed(snapshot: UiSnapshot): StabilityNeed = when {
        snapshot.sensitiveScanIncomplete && looksLikeLoadingOrBlank(snapshot) -> StabilityNeed.LOADING
        snapshot.busy -> StabilityNeed.LOADING
        snapshot.sensitiveScanIncomplete -> StabilityNeed.INCOMPLETE_CONTENT
        else -> StabilityNeed.NONE
    }

    /** True when a snapshot should not be reused as a cached decision observation as-is. */
    fun needsWait(snapshot: UiSnapshot): Boolean = stabilityNeed(snapshot) != StabilityNeed.NONE

    /**
     * Capture errors that can legitimately occur during a cold launch / window transition and are
     * safe to retry (the failed capture never produced a partial snapshot). Unreadable-service,
     * budget and arbitrary capture errors are NOT retried.
     */
    fun isTransientCaptureError(message: String): Boolean {
        val m = message.trim()
        return m == CaptureConsistencyPolicy.REASON_VERSION_CHANGED ||
            m == CaptureConsistencyPolicy.REASON_PACKAGE_CHANGED ||
            m == CaptureConsistencyPolicy.REASON_PACKAGE_UNREADABLE ||
            m == "界面已切换，已丢弃本次截图" ||
            m == "界面已更新，已丢弃本次截图" ||
            m == "当前没有可读取的窗口"
    }
}
