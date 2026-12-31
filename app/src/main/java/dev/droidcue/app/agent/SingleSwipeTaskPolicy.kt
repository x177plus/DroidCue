package dev.droidcue.app.agent

/**
 * Host-side semantic guard for a single swipe/scroll instruction such as "左滑一次" or
 * "左滑游戏列表". A vision model that sees the same screen after a swipe (canvas/game pages do
 * not change their accessibility tree) tends to repeat the identical gesture several times. A
 * generic single-swipe instruction must complete after one successful swipe that changed the
 * screen, instead of letting the model keep swiping. Explicit multi-swipe instructions
 * ("左滑两次", "连续左滑", "左滑直到…", "左滑然后点击") are intentionally never matched.
 */
object SingleSwipeTaskPolicy {
    private val TRAILING_PUNCTUATION = charArrayOf(
        '。', '．', '.', '！', '!', '？', '?', '，', ',', '；', ';',
    )
    private val LEADING_POLITE = Regex("^(?:请帮我|请帮忙|麻烦帮我|麻烦你|请你|请|麻烦|帮我|帮忙)\\s*")
    private val TRAILING_SOFTENER = Regex("(?:吧|啊|呀|好吗|可以吗|谢谢)$")
    private val WHITESPACE = Regex("\\s+")
    private val FOLLOW_UP_CONNECTOR = Regex("(?:然后|接着|随后|并且|同时|再|并|以及|和|[,，;；、])")
    private val MULTI_SWIPE = Regex(
        "(?:[两二三四五六七八九十]\\s*[次下]|[2-9]\\s*[次下]|\\d{2,}\\s*[次下]|" +
            "多次|连续|反复|来回|一直|不停|重复|循环|挨个|逐个|所有|全部|每个|每一个|每次|再次|继续)|" +
            "\\b(?:twice|times|again|repeatedly|continuously|until|all|every|each)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val COMPOUND_ACTION = Regex(
        "(?:找到|寻找|选择|点击|打开|进入|搜索|下载|安装|删除|发送|支付|输入|填写|滑到|划到)|" +
            "\\b(?:find|select|tap|click|open|search|download|install|delete|send|pay|type|enter)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val CN_TARGET = listOf(
        "游戏列表", "列表内容", "页面内容", "内容列表", "选项列表", "卡片列表", "图片列表",
        "屏幕内容", "界面内容", "列表", "屏幕", "画面", "页面", "界面", "内容", "游戏",
        "图标", "卡片", "图片", "那一栏", "这一栏", "栏目", "选项", "侧栏",
    ).joinToString("|") { Regex.escape(it) }
    private val CN_SWIPE = Regex(
        "^(?:把|将)?(?:$CN_TARGET)?(?:向左|向右|向上|向下|往左|往右|往上|往下|左|右|上|下)" +
            "(?:滑|划)(?:动)?(?:一下|一点|[1一]\\s*次)?(?:$CN_TARGET)?(?:一下|一点|[1一]\\s*次)?$",
    )
    private val EN_SWIPE = Regex(
        "^(?:please\\s+)?(?:swipe|slide|scroll)\\s+(?:(?:the|this|current|my|a)\\s+)?" +
            "(?:[a-z][a-z ]{0,24}?\\s+)?(?:to\\s+the\\s+)?(left|right|up|down)" +
            "(?:\\s+(?:once|one\\s+time|a\\s+bit))?\\s*[.!?]?$",
        RegexOption.IGNORE_CASE,
    )

    fun isSingleSwipeInstruction(instruction: String): Boolean {
        var text = instruction.trim().trimEnd(*TRAILING_PUNCTUATION).trim()
        if (text.isEmpty() || text.contains('\n')) return false
        if (MULTI_SWIPE.containsMatchIn(text) || COMPOUND_ACTION.containsMatchIn(text)) return false
        if (FOLLOW_UP_CONNECTOR.containsMatchIn(text)) return false
        while (true) {
            val stripped = LEADING_POLITE.replaceFirst(text, "").trim()
            if (stripped == text) break
            text = stripped
        }
        if (EN_SWIPE.matches(text)) return true
        val cn = TRAILING_SOFTENER.replace(text, "").replace(WHITESPACE, "").trim()
        return CN_SWIPE.matches(cn)
    }

    /**
     * A single swipe task ends after one successful swipe that changed the screen. Semantic pages
     * use the accessibility-tree change signal; canvas/game pages never change their tree when
     * content scrolls, so they are judged by the before/after screenshot comparison instead.
     */
    fun shouldCompleteAfterSwipeAction(
        actionSucceeded: Boolean,
        readbackMissing: Boolean,
        screenChanged: Boolean?,
        screenHasReadableSemantics: Boolean,
        canvasVisualChange: CanvasVisualChange? = null,
    ): Boolean {
        if (!actionSucceeded || readbackMissing) return false
        if (screenHasReadableSemantics) return screenChanged == true
        return canvasVisualChange == CanvasVisualChange.CHANGED
    }

    fun completionSummary(): String = "已滑动"
}
