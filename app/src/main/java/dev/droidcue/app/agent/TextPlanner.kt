package dev.droidcue.app.agent

enum class PlanAction(val wire: String) {
    LAUNCH_APP("launch_app"),
    TAP("tap"),
    TYPE("type"),
    CLEAR_TEXT("clear_text"),
    SCROLL("scroll"),
    SWIPE("swipe"),
    PRESS_KEY("press_key"),
    OPEN_URL("open_url"),
    WAIT_FOR("wait_for"),
    SET_TOGGLE("set_toggle");

    companion object {
        fun from(raw: String?): PlanAction? =
            entries.firstOrNull { it.wire == raw?.trim()?.lowercase() }
    }
}

data class PlannedStep(
    val action: PlanAction,
    val target: String = "",
    val role: String = "",
    val app: String = "",
    val packageName: String = "",
    val text: String = "",
    val key: String = "",
    val direction: String = "",
    val url: String = "",
    val timeoutMs: Int = 3000,
    /** For SET_TOGGLE: null = toggle, true = on, false = off. */
    val value: Boolean? = null,
) {
    val label: String
        get() = when (action) {
            PlanAction.LAUNCH_APP -> "打开「${packageName.ifBlank { app }}」"
            PlanAction.TAP -> if (target.isNotBlank()) "点击「$target」" else "点击输入框"
            PlanAction.TYPE -> "输入文字（${text.take(20)}${if (text.length > 20) "…" else ""}）"
            PlanAction.CLEAR_TEXT -> "清空输入框"
            PlanAction.SCROLL -> "向${if (direction == "up") "上" else "下"}滚动"
            PlanAction.SWIPE -> "向${directionLabel(direction)}滑动"
            PlanAction.PRESS_KEY -> "按${keyLabel(key)}键"
            PlanAction.OPEN_URL -> "打开链接"
            PlanAction.WAIT_FOR -> "等待文字「${target.ifBlank { text }}」"
            PlanAction.SET_TOGGLE -> when (value) {
                true -> "打开「$target」"
                false -> "关闭「$target」"
                null -> "切换「$target」"
            }
        }

    val summary: String
        get() = when (action) {
            PlanAction.LAUNCH_APP -> "已打开「${packageName.ifBlank { app }}」"
            PlanAction.TAP -> "已点击「${target.ifBlank { "输入框" }}」"
            PlanAction.TYPE -> "已输入文字"
            PlanAction.CLEAR_TEXT -> "已清空输入框"
            PlanAction.SCROLL -> "已向${if (direction == "up") "上" else "下"}滚动"
            PlanAction.SWIPE -> "已向${directionLabel(direction)}滑动"
            PlanAction.PRESS_KEY -> "已按${keyLabel(key)}键"
            PlanAction.OPEN_URL -> "已打开链接"
            PlanAction.WAIT_FOR -> "已看到「${target.ifBlank { text }}」"
            PlanAction.SET_TOGGLE -> when (value) {
                true -> "已打开「$target」"
                false -> "已关闭「$target」"
                null -> "已切换「$target」"
            }
        }

    private fun directionLabel(dir: String): String = when (dir) {
        "left" -> "左"
        "right" -> "右"
        "up" -> "上"
        else -> "下"
    }

    private fun keyLabel(key: String): String = when (key) {
        "home" -> "桌面"
        "back" -> "返回"
        "recents" -> "最近任务"
        "notifications" -> "通知栏"
        else -> key
    }
}

/**
 * Screen-content routing heuristics only. Production routing is visual-first and never performs a
 * blocking screenshot-free planning call; the legacy JSON plan parser and quoted-literal
 * authorization helpers were removed because they had no production callers. The engine only uses
 * [requiresFullVisualLoop]/[requiresScreenContent] to keep screen-reading tasks off the
 * FastCommands and direct-vision shortcuts.
 */
object TextPlanner {
    private val SCREEN_CONTENT_HINTS = listOf(
        "屏幕上的", "屏幕上", "屏幕中", "屏幕里", "屏幕显示", "屏幕内容", "屏幕文字", "屏幕文本",
        "屏幕写了", "看屏幕", "看看屏幕", "当前屏幕", "这个屏幕", "该屏幕",
        "画面上的", "画面中", "画面里", "画面内容", "看画面", "看看画面", "当前画面", "这个画面", "该画面",
        "的画面", "的屏幕",
        "截图", "图中", "图上", "图里", "图片里", "图片中", "图片上", "图片上的", "图片内容",
        "照片里", "照片中", "照片上", "这张图", "这幅图", "看图", "识图",
        "这道题", "这题", "题目", "题干", "答题", "做题", "解题", "答案",
        "读题", "读懂题", "正确选项", "错误选项", "选出正确", "选出答案",
        "读一下", "读下", "读一读", "念一下", "念下",
    )
    /** L2: possessive screen references such as 当前画面的文字 / 屏幕的内容 / 图片的文字. */
    private val SCREEN_POSSESSIVE_HINTS = Regex(
        "(?:画面|屏幕|图|图片|图像|截图|照片)的(?:文字|文本|内容|题目|题干|答案|信息|字|说明|画面|图像|东西)",
    )
    private val QUOTE_PAIRS = listOf(
        '“' to '”', '‘' to '’', '「' to '」', '『' to '』', '"' to '"', '\'' to '\'',
    )
    private val SCREEN_REFERENCE_IN_TARGET = Regex(
        "屏幕上的|屏幕中|屏幕里|屏幕的|屏幕说明|画面上的|画面中|画面里|画面内容|图中的|图上|图片里|图片中|照片里|照片中|" +
            "当前屏幕|当前画面|这道题|这题|读题|正确选项|错误选项",
    )

    /** Strips quoted literal segments so quoted content is not mistaken for a screen reference. */
    private fun stripQuotedLiterals(instruction: String): String {
        val outside = StringBuilder(instruction.length)
        var index = 0
        while (index < instruction.length) {
            val ch = instruction[index]
            val close = QUOTE_PAIRS.firstOrNull { it.first == ch }?.second
            if (close != null) {
                val end = findClosingQuote(instruction, index, ch, close)
                if (end > index + 1) {
                    val inner = instruction.substring(index + 1, end).trim()
                    if (inner.isNotEmpty()) {
                        outside.append(' ')
                        index = end + 1
                        continue
                    }
                }
            }
            outside.append(ch)
            index++
        }
        return outside.toString()
    }

    private fun findClosingQuote(instruction: String, openIndex: Int, open: Char, close: Char): Int {
        if (open == close) return instruction.indexOf(close, openIndex + 1)
        // Nested pairs such as 输入““内容”” keep the inner quotes as literal content.
        var depth = 1
        var i = openIndex + 1
        while (i < instruction.length) {
            when (instruction[i]) {
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    /**
     * Conservative screen-reference heuristic: instructions that ask to read screen content
     * (a task description, a question/answer, a picture) must skip FastCommands/direct-vision
     * shortcuts and go straight to the visual loop. Plain actionable instructions are unaffected.
     * L2: quoted literal input (e.g. 输入‘标准答案是8’ / 输入"结果") is not a screen reference.
     */
    fun requiresScreenContent(instruction: String): Boolean {
        val outsideQuotes = stripQuotedLiterals(instruction)
        if (outsideQuotes.isBlank()) return false
        // M3: a pure single literal tap ("点击截图"/"点击答案解析"/"点击设置") is a local click
        // target, not a screen-reading request, unless its target names screen-derived content.
        val literalTap = FastCommands.match(instruction)?.takeIf { it.kind == FastCommandKind.TAP_TEXT }
        if (literalTap != null && !SCREEN_REFERENCE_IN_TARGET.containsMatchIn(literalTap.targetText)) {
            return false
        }
        return SCREEN_CONTENT_HINTS.any { outsideQuotes.contains(it) } ||
            SCREEN_POSSESSIVE_HINTS.containsMatchIn(outsideQuotes)
    }

    /** M1: screen-reading/inference instructions must bypass FastCommands/direct vision tap shortcuts. */
    fun requiresFullVisualLoop(instruction: String): Boolean = requiresScreenContent(instruction)
}
