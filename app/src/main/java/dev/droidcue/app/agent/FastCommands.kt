package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.ScreenElement

enum class FastCommandKind {
    PRESS_KEY,
    SWIPE,
    OPEN_APP_LABEL,
    OPEN_PREVIOUS_APP,
    TAP_TEXT,
    SCROLL,
    SET_TOGGLE,
    COLLAPSE_OVERLAY,
    EXPAND_OVERLAY,
}

data class FastCommand(
    val kind: FastCommandKind,
    val label: String,
    val summary: String,
    val key: String = "",
    val appLabel: String = "",
    val targetText: String = "",
    val direction: String = "",
    val x1: Double = 0.0,
    val y1: Double = 0.0,
    val x2: Double = 0.0,
    val y2: Double = 0.0,
    val durationMs: Int = 280,
    /** null = toggle; true = turn on; false = turn off. Only used by SET_TOGGLE. */
    val desiredChecked: Boolean? = null,
    /**
     * Open the app as a navigation pre-step, then hand the fresh screen back to the visual model
     * (used for built-in queries such as weather: open「天气」and read/answer the current page).
     */
    val continueToModel: Boolean = false,
)

/**
 * Deterministic local commands that can run without a model round-trip (and even without an API key).
 * Only exact, unambiguous actions or sequences match; everything else falls back to the AI agent loop.
 */
object FastCommands {
    private val HOME = setOf(
        "返回桌面", "回到桌面", "回桌面", "返回手机桌面", "回到手机桌面", "回手机桌面",
        "返回主屏", "回到主屏", "回主屏", "返回手机主屏", "回到手机主屏", "回手机主屏",
        "返回主屏幕", "回到主屏幕", "回主屏幕", "返回主页", "回到主页", "回主页",
        "退回桌面", "退回主屏", "退回主页",
    )
    private val BACK = setOf("返回", "返回上一页", "返回上页", "后退")
    private val PREVIOUS_APP_PATTERN = Regex(
        "^(?:返回|回到|切回|切换回|退回|回去)(?:到)?" +
            "(?:刚才|刚刚|上一个|前一个|之前|上次)?" +
            "(?:那个|的)?(?:软件|应用|app|程序)$",
    )
    private val NOTIFICATIONS = setOf("打开通知栏", "下拉通知栏", "拉下通知栏", "打开通知", "下拉通知")
    private val RECENTS = setOf("打开最近任务", "查看最近任务", "最近任务", "多任务", "任务列表")

    private val SWIPE_PATTERN = Regex("^(?:向|往)?([右左上下])(?:滑动|滑|翻)(?:一?页|一下|一屏|动)?$")
    private val SCROLL_PATTERN = Regex("^(?:向|往)?(上|下)滚(?:动)?(?:一屏|一下)?$")
    private val OPEN_APP_PATTERN = Regex("^打开\\s*([^，,。.!！?？;；:：|]{1,20})$")
    private val OVERLAY_QUALIFIER =
        "(?:我)?(?:这个项目|本项目|这个软件|本软件|这个应用|本应用|当前项目|当前应用|当前|这个|该|你的|你|droidcue)?"
    private val OVERLAY_CORE =
        "${OVERLAY_QUALIFIER}的?(?:那个|这个)?(?:实时)?(?:悬浮窗|悬浮条|悬浮控制条|悬浮按钮|实时条|控制条)"
    private val OVERLAY_LEAD = "(?:请帮我|麻烦你|帮我|麻烦|帮忙|请|先|把|将|让|给)*"
    private val OVERLAY_TRAIL = "(?:一下|下|掉|吧|呀|啊)?"
    private val OVERLAY_EDGE_DEST =
        "(?:屏幕)?(?:的)?(?:顶部边缘|顶部|顶边|顶端|上边缘|上边|边缘里|边缘|边上|边里|上面|最上面|最上方)" +
            "(?:里面|里|去|上)?"
    private val OVERLAY_MOVE_VERB = "(?:划|滑|拖|移|挪|放|贴|缩|藏|收)"
    private val OVERLAY_COLLAPSE_ACTION = "(?:" +
        "(?:上滑|上划|向上滑|往上滑|向上划|往上划)(?:到|进|往)?(?:$OVERLAY_EDGE_DEST)?(?:收起|收起来|隐藏|折叠|贴边)?" + "|" +
        "(?:收起|收起来|折叠|折叠起来|隐藏|藏起来|贴边|靠边)(?:(?:到|进)?$OVERLAY_EDGE_DEST)?" + "|" +
        "$OVERLAY_MOVE_VERB(?:到|进|入|往|向)?$OVERLAY_EDGE_DEST" + "|" +
        "(?:往|向|朝)$OVERLAY_EDGE_DEST$OVERLAY_MOVE_VERB(?:过去|起来|一下)?" +
        ")"
    private val OVERLAY_EXPAND_ACTION = "(?:展开|打开|恢复(?:显示|展开)?|重新显示|显示出来|" +
        "拉出来|放出来|弹出来|出来|拉下来|滑下来|划下来|放下来|回到中间|回到屏幕中间|" +
        "移到屏幕中间|恢复到中间|取消贴边|取消收起|" +
        "从(?:屏幕)?(?:顶部|顶边|上边缘|边缘|边上|边里)(?:拉出来|拉下来|展开|滑下来|弹出来|放出来))"
    private val OVERLAY_COLLAPSE_PATTERN = Regex(
        "^$OVERLAY_LEAD(?:$OVERLAY_CORE$OVERLAY_COLLAPSE_ACTION|$OVERLAY_COLLAPSE_ACTION$OVERLAY_CORE)$OVERLAY_TRAIL$"
    )
    private val OVERLAY_EXPAND_PATTERN = Regex(
        "^$OVERLAY_LEAD(?:$OVERLAY_CORE$OVERLAY_EXPAND_ACTION|$OVERLAY_EXPAND_ACTION$OVERLAY_CORE)$OVERLAY_TRAIL$"
    )
    private val OVERLAY_SUBJECT_HINT = Regex("(?:悬浮窗|悬浮条|悬浮控制条|悬浮按钮|实时条|控制条)")
    private val OVERLAY_ACTION_HINT = Regex(
        "(?:收起|收起来|折叠|贴边|靠边|隐藏|划到|滑到|拖到|移到|挪到|缩到|贴到|展开|拉出来|弹出来|恢复|显示出来)"
    )
    private val WEATHER_QUERY_PATTERN = Regex(
        "^(?:查一下|查下|查查|查|看看|看下|看|查询|查看|了解一下|了解下)?" +
            "(?:(?:今天|明天|后天|现在|当前|今日|明日|本周|这周|周末)的?)?" +
            "(?:天气(?:预报)?(?:怎么样|如何|咋样|怎样|情况|好吗|好不好)?|" +
            "(?:会)?(?:下雨|下雪|降温|升温)吗|(?:气温|温度)(?:多少|怎么样|如何)?|多少度)$"
    )
    private val OPEN_SWITCH_PATTERN = Regex("^打开\\s*([^，,。.!！?？;；:：|]{1,20}?)\\s*开关$")
    private val PUT_TOGGLE_PATTERN = Regex(
        "^把\\s*([^，,。.!！?？;；:：|]{1,20}?)\\s*(打开|开启|关闭|关掉|切换)(?:一下)?$"
    )
    private val EXPLICIT_OFF_PATTERN = Regex("^(?:关闭|关掉|关一下|关下|禁用)\\s*(.+)$")
    private val EXPLICIT_ON_PATTERN = Regex("^(?:开启|启用)\\s*(.+)$")
    private val SWITCH_TOGGLE_PATTERN = Regex("^(?:切换|切换一下|切一下|换一下)\\s*(.+)$")
    // Single close-popup/close-icon instructions ("关闭弹窗", "点关闭", "关闭右上角的叉", ...).
    // Noun-targeted close commands must not be mistaken for SET_TOGGLE on a target named 弹窗/窗口.
    private val CLOSE_VERB_PREFIX = Regex("^(?:关闭一下|关一下|关闭|关掉|关下)\\s*(.*)$")
    private val EN_CLOSE_ICON = Regex(
        "^(?:please\\s+)?(?:close|dismiss)" +
            "(?:\\s+(?:(?:the|this|current|that)\\s+)?(?:popup|pop-up|dialog|window|ad|advert|overlay|it))?\\s*[.!?]?$",
        RegexOption.IGNORE_CASE,
    )
    private val CLOSE_TARGET_MODIFIERS = listOf(
        "最顶层", "最上面", "屏幕上的", "屏幕上", "屏幕中", "画面上的", "画面上", "画面中",
        "界面上的", "界面上", "当前", "现在的", "现在", "这个", "那个", "这层", "一层",
        "弹出的", "弹出来的", "中间", "中央",
    )
    private val CLOSE_POPUP_TARGETS = setOf(
        "", "弹窗", "弹框", "对话框", "提示框", "窗口", "界面", "广告", "广告弹窗",
        "广告窗口", "弹窗广告", "遮罩", "浮层", "提示", "提示层", "按钮", "关闭", "关闭按钮",
        "关闭图标", "关闭弹窗", "关闭窗口",
    )
    // Noun-only close targets must never fall through to SET_TOGGLE (e.g. 关闭页面/关闭弹窗).
    private val CLOSE_POPUP_NOUNS = setOf(
        "弹窗", "弹框", "对话框", "提示框", "窗口", "界面", "页面", "广告", "广告弹窗",
        "广告窗口", "弹窗广告", "遮罩", "浮层", "提示", "提示层", "关闭弹窗", "关闭窗口", "关闭页面",
    )
    private val CLOSE_MULTI_WORDS = listOf("所有", "全部", "每个", "每一个", "一起", "连续", "多次", "多次关闭")
    private val CLOSE_CONNECTORS = Regex("(?:然后|接着|随后|并且|同时|以及|和|[,，;；、])")
    private val CLOSE_TARGET_QUOTES = charArrayOf(
        '「', '」', '『', '』', '“', '”', '‘', '’', '"', '\'', '【', '】', '[', ']',
    )
    private val CLOSE_TRAILING_PUNCT = charArrayOf('。', '．', '.', '！', '!', '？', '?', '，', ',', '；', ';')
    private val CLOSE_SYMBOL_CHARS = "×✕✖✗✘❌╳"
    private val TAP_PREFIXES = listOf("点一下", "点击", "点开", "按一下", "选择", "按", "点")
    // Positional/appearance descriptions ("右上角的叉", "红色图标") are not literal text labels;
    // the fast path may still try one tree lookup, then hand off to the model's visual locator.
    private val VISUAL_TARGET = Regex(
        "右上|左上|右下|左下|顶部|底部|中间|左侧|右侧|左边|右边|上方|下方|角落|角上|" +
            "叉|×|✕|✖|✗|✘|❌|╳|X|x|箭头|图标|圆形|方形|红色|绿色|蓝色|黄色|白色|黑色|" +
            "第[一二三四五六七八九十0-9]+个|最后|最上|最下|最左|最右|旁边|附近|那个|这个"
    )
    private val VISUAL_TAP_VERB = Regex("点击|点一下|点开|点掉|点选|按一下|按下|选择|选一下|关闭|关掉|切换|收起|点")
    private val NON_VISUAL_ACTION = Regex("滑动|滑一|滚动|滚一|长按|返回|回到|桌面|通知栏")
    // M3/M-03/M-03: only an input/fill verb AFTER the tap target makes it a compound instruction;
    // the shared vocabulary includes 填到/填进 and a bare "点击输入框" stays a literal single tap.
    private val COMPOUND_INPUT_ACTION = InputVerbPolicy.COMPOUND_INPUT_ACTION
    private val QUOTE_PAIRS = listOf(
        "「" to "」", "『" to "』", "“" to "”", "‘" to "’", "\"" to "\"", "'" to "'", "【" to "】", "[" to "]",
    )

    /** Removes quoted literal segments so button names like 「填写」 are never treated as verbs. */
    internal fun stripQuotedSegments(text: String): String {
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            val close = QUOTE_PAIRS.firstOrNull { it.first[0] == ch }?.second?.firstOrNull()
            if (close != null) {
                val end = text.indexOf(close, index + 1)
                if (end > index + 1) {
                    out.append(' ')
                    index = end + 1
                    continue
                }
            }
            out.append(ch)
            index++
        }
        return out.toString()
    }

    /** M-03: shared compound-input predicate ignoring quoted literal target names. */
    internal fun hasCompoundInputAction(instruction: String): Boolean =
        COMPOUND_INPUT_ACTION.containsMatchIn(stripQuotedSegments(instruction))

    fun looksVisualTarget(target: String): Boolean = VISUAL_TARGET.containsMatchIn(target)

    /**
     * True when a single-step close-popup/close-icon instruction should resolve its target in the
     * accessibility tree first (关闭/close/×/X/叉) and otherwise go straight to the short direct
     * vision locator. Settings toggles (关闭蓝牙/关闭WiFi/...) stay on their original SET_TOGGLE
     * paths.
     */
    fun looksLikeCloseIconInstruction(instruction: String): Boolean {
        if (instruction.isBlank() || instruction.contains('\n')) return false
        if (hasCompoundInputAction(instruction)) return false
        if (looksLikeOverlayControl(instruction)) return false
        if (NON_VISUAL_ACTION.containsMatchIn(stripQuotedSegments(instruction))) return false
        if (PLAN_SPLIT.containsMatchIn(instruction)) return false
        if (CLOSE_CONNECTORS.containsMatchIn(instruction)) return false
        if (CLOSE_MULTI_WORDS.any { instruction.contains(it) }) return false
        val prepared = prepareSegment(instruction)
        // Bare "关闭" stays on the existing single-close visual-loop completion path.
        if (prepared.isEmpty() || prepared == "关闭") return false
        if (parseCloseIconCommand(prepared) != null) return true
        if (isCloseIconTarget(prepared)) return true
        val prefix = TAP_PREFIXES.firstOrNull { prepared.startsWith(it) } ?: return false
        val rest = prepared.removePrefix(prefix).trim()
        if (rest.isEmpty()) return false
        return isCloseIconTarget(rest) || isCloseIconTarget(cleanTarget(rest))
    }

    /**
     * True when a parsed/viewer target names a close icon/button/popup-close target (关闭/close/
     * ×/X/叉/关闭按钮/关闭弹窗/右上角的叉). Never matches settings names like 关闭蓝牙.
     */
    fun isCloseIconTarget(target: String): Boolean {
        val t = target.trim().trim(*CLOSE_TARGET_QUOTES).trim()
        if (t.isEmpty()) return false
        if (isExactCloseIconTarget(t)) return true
        val verb = CLOSE_VERB_PREFIX.matchEntire(t)
        if (verb != null) {
            val rest = verb.groupValues[1].trim()
            if (rest.isEmpty()) return true
            if (isPositionalCloseTarget(rest)) return true
            return isClosePopupTarget(rest)
        }
        if (isPositionalCloseTarget(t)) return true
        // Only a pure close icon/symbol target counts. Arbitrary instructions that merely contain
        // ×/✕/❌ (e.g. "把第三题的×改成√") or bare popup nouns like 广告/弹窗 are not close icons.
        return isCloseSymbolOnly(t)
    }

    private fun isExactCloseIconTarget(t: String): Boolean =
        t == "关闭" || t == "关掉" || t == "关闭按钮" || t == "关闭图标" ||
            t.equals("close", ignoreCase = true) || t.equals("dismiss", ignoreCase = true) ||
            t.equals("close button", ignoreCase = true) ||
            t == "叉" || t == "叉号" || t.equals("x", ignoreCase = true) ||
            isCloseSymbolOnly(t)

    private fun isCloseSymbolOnly(raw: String): Boolean {
        val s = raw.trim().trim(*CLOSE_TARGET_QUOTES).replace(" ", "")
        if (s.isEmpty()) return false
        if (s.all { it in CLOSE_SYMBOL_CHARS }) return true
        return Regex(
            "^(?:大|小|红色|红|白色|白|黑色|黑)?(?:叉号?|×|✕|✖|✗|✘|❌|╳|x|close)$",
            RegexOption.IGNORE_CASE,
        ).matches(s)
    }

    private fun closeTapCommand(): FastCommand = FastCommand(
        kind = FastCommandKind.TAP_TEXT,
        label = "点击关闭",
        summary = "已点击关闭",
        targetText = "关闭",
    )

    private fun parseCloseIconCommand(raw: String): FastCommand? {
        val text = raw.trim().trimEnd(*CLOSE_TRAILING_PUNCT).trim()
        if (text.isEmpty()) return null
        if (EN_CLOSE_ICON.matches(text)) return closeTapCommand()
        val verb = CLOSE_VERB_PREFIX.matchEntire(text) ?: return null
        if (text == "关闭") return null
        val rest = verb.groupValues[1].trim()
        // Positional close targets ("关闭右上角的叉") keep the existing direct-vision look path.
        if (rest.isNotEmpty() && isPositionalCloseTarget(rest)) return null
        if (!isClosePopupTarget(rest)) return null
        return closeTapCommand()
    }

    private fun isClosePopupTarget(raw: String): Boolean {
        val trimmed = raw.trim().trim(*CLOSE_TARGET_QUOTES).trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.any { it in CLOSE_SYMBOL_CHARS }) return false
        if (trimmed.equals("x", ignoreCase = true) || trimmed == "×") return false
        if (CLOSE_MULTI_WORDS.any { trimmed.contains(it) }) return false
        return normalizeClosePopupTarget(trimmed) in CLOSE_POPUP_TARGETS
    }

    private fun normalizeClosePopupTarget(raw: String): String {
        var t = raw.trim().trim(*CLOSE_TARGET_QUOTES).trim().lowercase()
        var changed = true
        while (changed && t.isNotEmpty()) {
            changed = false
            for (prefix in CLOSE_TARGET_MODIFIERS) {
                if (t.startsWith(prefix)) {
                    t = t.removePrefix(prefix).trim()
                    changed = true
                    break
                }
            }
        }
        for (suffix in listOf("按钮", "图标")) {
            t = when {
                t == suffix -> ""
                t.endsWith(suffix) && t.length > suffix.length -> t.removeSuffix(suffix).trim()
                else -> t
            }
        }
        return t
    }

    private val CLOSE_WORD_TOKEN = Regex("(?i)(?<![a-z])(?:close|dismiss)(?![a-z])|关闭|关掉|关一下|关下")
    private val CLOSE_CHA_TOKEN = Regex("(?<!交)叉(?!烧)")
    private val CLOSE_SYMBOL_TOKEN = Regex("(?<![0-9A-Za-z×✕✖✗✘❌╳])[×✕✖✗✘❌╳](?![0-9A-Za-z×✕✖✗✘❌╳])")
    private val CLOSE_X_TOKEN = Regex("(?<![A-Za-z0-9])[xX](?![A-Za-z0-9])")

    /**
     * True only for a genuine close-control token: close/dismiss word, 叉/叉号 (not 交叉/叉烧),
     * a standalone close symbol (not `×2`/`2×`/`3×5`) or a standalone X.
     */
    private fun containsCloseControlToken(t: String): Boolean =
        CLOSE_WORD_TOKEN.containsMatchIn(t) ||
            CLOSE_CHA_TOKEN.containsMatchIn(t) ||
            CLOSE_SYMBOL_TOKEN.containsMatchIn(t) ||
            CLOSE_X_TOKEN.containsMatchIn(t)

    private fun isPositionalCloseTarget(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return false
        val hasPosition = listOf(
            "右上", "左上", "右下", "左下", "角落", "角上", "顶部", "底部", "最上", "最右",
            "最左", "左边", "右边", "上方", "下方", "中间",
        ).any { t.contains(it) }
        if (!hasPosition) return false
        return containsCloseControlToken(t)
    }

    /** True when the instruction itself is a deterministic local control of DroidCue's own overlay. */
    fun isOverlayControlInstruction(instruction: String): Boolean =
        parseOverlayCommand(normalizeCommand(instruction)) != null

    /**
     * Heuristic: an instruction mentions DroidCue's overlay together with a collapse/expand-like
     * verb. Such instructions use the visual loop + overlay_control tool when they are not exact
     * fast-command forms.
     */
    fun looksLikeOverlayControl(instruction: String): Boolean {
        val norm = normalizeCommand(instruction)
        if (parseOverlayCommand(norm) != null) return true
        return OVERLAY_SUBJECT_HINT.containsMatchIn(norm) && OVERLAY_ACTION_HINT.containsMatchIn(norm)
    }

    private fun parseOverlayCommand(norm: String): FastCommand? {
        if (norm.isEmpty()) return null
        if (OVERLAY_COLLAPSE_PATTERN.matches(norm)) {
            return FastCommand(
                kind = FastCommandKind.COLLAPSE_OVERLAY,
                label = "收起悬浮窗到屏幕边缘",
                summary = "已把悬浮窗上滑收起并贴到屏幕顶部边缘",
            )
        }
        if (OVERLAY_EXPAND_PATTERN.matches(norm)) {
            return FastCommand(
                kind = FastCommandKind.EXPAND_OVERLAY,
                label = "展开悬浮窗",
                summary = "已展开悬浮窗",
            )
        }
        return null
    }

    /**
     * True for a single tap-like command whose target is described by position/appearance/ordinal
     * (e.g. "关闭右上角的叉", "切换第二个标签"). These cannot be resolved from text alone, so the
     * caller goes straight to the vision locator.
     */
    fun looksVisualTapOnly(instruction: String): Boolean {
        // M-03: compound input/fill instructions never degrade to a single vision tap; quoted
        // literal target names (点击「填写」) do not count as verbs.
        if (hasCompoundInputAction(instruction)) return false
        if (looksLikeOverlayControl(instruction)) return false
        if (!VISUAL_TARGET.containsMatchIn(instruction)) return false
        if (!VISUAL_TAP_VERB.containsMatchIn(instruction)) return false
        if (NON_VISUAL_ACTION.containsMatchIn(stripQuotedSegments(instruction))) return false
        if (PLAN_SPLIT.containsMatchIn(instruction)) return false
        return true
    }

    private val LEADING_POLITE = Regex("^(?:(?:请帮我|帮我|请|麻烦你|麻烦|帮忙|先)\\s*)+")
    private val TRAILING_PARTICLE = Regex("[吧呀啊]+$")
    private val PLAN_SPLIT = Regex(
        "然后|接着|随后|之后|并且|" +
            "并(?=打开|点击|点开|点|按|选择|切换|关闭|返回|回|滑|向|往|下拉|滚动|输入|等待)|" +
            "再(?=打开|点击|点开|点|按|选择|切换|关闭|返回|回|滑|向|往|下拉|滚动|输入|等待)|" +
            "[，,；;]"
    )
    private val TARGET_SUFFIXES = listOf("按钮", "选项", "图标", "开关")

    private fun normalizeCommand(text: String): String =
        text.trim().lowercase().replace(Regex("[\\s，。！？、,.!?~～\"'“”‘’：:]"), "")

    private fun prepareSegment(raw: String): String {
        var s = raw.trim()
        s = s.replace(LEADING_POLITE, "").trim()
        s = s.trim(' ', '，', '。', '！', '!', '.', '、', '：', ':', '；', ';')
        s = TRAILING_PARTICLE.replace(s, "").trim()
        return s
    }

    private fun cleanTarget(raw: String): String {
        var t = raw.trim()
        TARGET_SUFFIXES.forEach { suffix ->
            if (t.endsWith(suffix) && t.length > suffix.length) {
                t = t.removeSuffix(suffix).trim()
            }
        }
        t = LaunchAppPolicy.normalizeAppQuery(t)
        TARGET_SUFFIXES.forEach { suffix ->
            if (t.endsWith(suffix) && t.length > suffix.length) {
                t = t.removeSuffix(suffix).trim()
            }
        }
        return t
    }

    /**
     * Parses one or several deterministic steps joined by "然后/再/并且" or punctuation.
     * Returns null if any segment is not clearly understood so the caller can fall back to AI.
     */
    /**
     * M19-09: split only on connectors/punctuation OUTSIDE quotes so an app/control name such as
     * 打开“通知栏，然后返回桌面” stays one literal target. Unbalanced quotes return null so the
     * whole instruction safely exits local fast matching.
     */
    private fun splitOutsideQuotes(instruction: String): List<String>? {
        val segments = ArrayList<String>()
        val quoteStack = ArrayDeque<Char>()
        var start = 0
        var index = 0
        while (index < instruction.length) {
            val ch = instruction[index]
            val expectedClose = quoteStack.lastOrNull()
            if (expectedClose != null && ch == expectedClose) {
                quoteStack.removeLast()
                index++
                continue
            }
            val close = QUOTE_PAIRS.firstOrNull { it.first[0] == ch }?.second?.firstOrNull()
            if (close != null) {
                quoteStack.addLast(close)
                index++
                continue
            }
            if (quoteStack.isEmpty()) {
                val match = PLAN_SPLIT.find(instruction, index)
                if (match != null && match.range.first == index && match.value.isNotEmpty()) {
                    segments += instruction.substring(start, index)
                    start = match.range.last + 1
                    index = start
                    continue
                }
            }
            index++
        }
        if (quoteStack.isNotEmpty()) return null
        segments += instruction.substring(start)
        return segments
    }

    fun matchPlan(instruction: String): List<FastCommand>? {
        if (instruction.isBlank()) return null
        val rawSegments = splitOutsideQuotes(instruction) ?: return null
        val segments = rawSegments.map(::prepareSegment).filter { it.isNotBlank() }
        if (segments.isEmpty()) return null
        val commands = ArrayList<FastCommand>(segments.size)
        for (segment in segments) {
            commands += parseSingle(segment) ?: return null
        }
        return commands
    }

    /** Single-step compatibility entry point. */
    fun match(instruction: String): FastCommand? = matchPlan(instruction)?.singleOrNull()

    private fun parseSingle(raw: String): FastCommand? {
        val norm = normalizeCommand(raw)
        if (norm.isNotEmpty()) {
            parseOverlayCommand(norm)?.let { return it }
            if (norm in HOME) return FastCommand(FastCommandKind.PRESS_KEY, "返回桌面", "已返回桌面", key = "home")
            if (norm in BACK) return FastCommand(FastCommandKind.PRESS_KEY, "返回", "已返回上一页", key = "back")
            if (PREVIOUS_APP_PATTERN.matches(norm)) {
                return FastCommand(
                    kind = FastCommandKind.OPEN_PREVIOUS_APP,
                    label = "返回上一个应用",
                    summary = "已返回上一个应用",
                )
            }
            if (norm in NOTIFICATIONS) return FastCommand(FastCommandKind.PRESS_KEY, "打开通知栏", "已打开通知栏", key = "notifications")
            if (norm in RECENTS) return FastCommand(FastCommandKind.PRESS_KEY, "打开最近任务", "已打开最近任务", key = "recents")
            SWIPE_PATTERN.matchEntire(norm)?.let { m ->
                val dir = m.groupValues[1]
                val (x1, y1, x2, y2) = when (dir) {
                    "右" -> listOf(180.0, 500.0, 840.0, 500.0)
                    "左" -> listOf(820.0, 500.0, 160.0, 500.0)
                    "上" -> listOf(500.0, 760.0, 500.0, 240.0)
                    else -> listOf(500.0, 240.0, 500.0, 760.0)
                }
                return FastCommand(
                    kind = FastCommandKind.SWIPE,
                    label = "向${dir}滑动一页",
                    summary = "已向${dir}滑动一页",
                    x1 = x1, y1 = y1, x2 = x2, y2 = y2,
                )
            }
            SCROLL_PATTERN.matchEntire(norm)?.let { m ->
                val dir = m.groupValues[1]
                val direction = if (dir == "下") "down" else "up"
                return FastCommand(
                    kind = FastCommandKind.SCROLL,
                    label = "向${dir}滚动一屏",
                    summary = "已向${dir}滚动",
                    direction = direction,
                )
            }
        }
        val rawTrimmed = raw.trim()
        // Standalone "取消" is a screen command (usually the Cancel button in a dialog/game),
        // never a stop phrase. Tree/OCR click first; if absent the visual locator handles it.
        if (normalizeCommand(rawTrimmed) == "取消") {
            return FastCommand(
                kind = FastCommandKind.TAP_TEXT,
                label = "点击「取消」",
                summary = "已点击「取消」",
                targetText = "取消",
            )
        }
        if (WEATHER_QUERY_PATTERN.matchEntire(norm) != null) {
            return FastCommand(
                kind = FastCommandKind.OPEN_APP_LABEL,
                label = "打开天气",
                summary = "已打开「天气」",
                appLabel = "天气",
                continueToModel = true,
            )
        }
        parseCloseIconCommand(rawTrimmed)?.let { return it }
        parseToggleCommand(rawTrimmed)?.let { return it }
        // M19-09: an explicitly quoted literal app name may contain commas/connector words.
        if (rawTrimmed.startsWith("打开")) {
            val quotedRest = rawTrimmed.removePrefix("打开").trim()
            val pair = QUOTE_PAIRS.firstOrNull { (open, close) ->
                quotedRest.length > open.length + close.length &&
                    quotedRest.startsWith(open) && quotedRest.endsWith(close)
            }
            if (pair != null) {
                val app = LaunchAppPolicy.normalizeAppQuery(quotedRest)
                if (app.isNotEmpty() && app.length <= 40) {
                    return FastCommand(
                        kind = FastCommandKind.OPEN_APP_LABEL,
                        label = "打开$app",
                        summary = "已打开「$app」",
                        appLabel = app,
                    )
                }
            }
        }
        OPEN_APP_PATTERN.matchEntire(rawTrimmed)?.let { m ->
            val app = LaunchAppPolicy.normalizeAppQuery(m.groupValues[1].trim())
            if (app.isNotEmpty()) {
                return FastCommand(
                    kind = FastCommandKind.OPEN_APP_LABEL,
                    label = "打开$app",
                    summary = "已打开「$app」",
                    appLabel = app,
                )
            }
        }
        val tapPrefix = TAP_PREFIXES.firstOrNull { rawTrimmed.startsWith(it) }
        if (tapPrefix != null) {
            val rest = rawTrimmed.removePrefix(tapPrefix).trim()
            // M19-08: distinguish 「按某控件」 (tap) from 「按照说明/按屏幕说明操作」 (screen-content
            // instruction). The latter must never become a literal tap target.
            val screenReferencePrefix = tapPrefix == "按" && (
                rest.startsWith("照") || rest.startsWith("着") || rest.startsWith("屏幕") ||
                    rest.startsWith("画面") || rest.startsWith("说明") || rest.startsWith("提示") ||
                    rest.startsWith("要求") || rest.startsWith("内容")
                )
            if (rest.isNotEmpty() && !screenReferencePrefix && !(tapPrefix == "按" && rest.startsWith("住"))) {
                // M3/M-03: a click followed by an input/fill action is a compound task, not a
                // single literal tap; the shared predicate ignores quoted literal button names
                // (e.g. 点击「填写」 stays a literal single tap).
                if (hasCompoundInputAction(rest)) return null
                val target = cleanTarget(rest)
                if (target.isNotEmpty()) {
                    return FastCommand(
                        kind = FastCommandKind.TAP_TEXT,
                        label = "点击「$target」",
                        summary = "已点击「$target」",
                        targetText = target,
                    )
                }
            }
        }
        return null
    }

    /**
     * Explicit switch intents are parsed before app/tap commands:
     * "关闭/关掉/关一下 X" -> off, "开启/启用 X" -> on, "切换 X" -> toggle,
     * "打开 X 开关" / "把 X 打开|关闭|切换" -> explicit target state.
     * Plain "打开 X" stays [FastCommandKind.OPEN_APP_LABEL] until runtime checks whether X is an
     * installed app; only then does it launch, otherwise it is retried as a switch-on intent.
     */
    private fun parseToggleCommand(raw: String): FastCommand? {
        PUT_TOGGLE_PATTERN.matchEntire(raw)?.let { m ->
            val target = cleanTarget(m.groupValues[1])
            val desired = when (m.groupValues[2]) {
                "打开", "开启" -> true
                "关闭", "关掉" -> false
                else -> null
            }
            return toggleCommand(target, desired)
        }
        OPEN_SWITCH_PATTERN.matchEntire(raw)?.let { m ->
            return toggleCommand(cleanTarget(m.groupValues[1]), true)
        }
        EXPLICIT_OFF_PATTERN.matchEntire(raw)?.let { m ->
            return toggleCommand(cleanTarget(m.groupValues[1]), false)
        }
        EXPLICIT_ON_PATTERN.matchEntire(raw)?.let { m ->
            return toggleCommand(cleanTarget(m.groupValues[1]), true)
        }
        SWITCH_TOGGLE_PATTERN.matchEntire(raw)?.let { m ->
            return toggleCommand(cleanTarget(m.groupValues[1]), null)
        }
        return null
    }

    private fun toggleCommand(target: String, desired: Boolean?): FastCommand? {
        if (target.isBlank() || target.length > 30) return null
        // Popup/window/close-page nouns ("关闭弹窗", "关闭页面") are not settings switches.
        if (normalizeClosePopupTarget(target) in CLOSE_POPUP_NOUNS) return null
        // Positional/appearance targets ("关闭右上角的叉", "切换第二个标签") are visual taps, not switches.
        if (looksVisualTarget(target)) return null
        val verb = when (desired) {
            true -> "打开"
            false -> "关闭"
            null -> "切换"
        }
        return FastCommand(
            kind = FastCommandKind.SET_TOGGLE,
            label = "$verb「$target」",
            summary = "已$verb「$target」",
            targetText = target,
            desiredChecked = desired,
        )
    }

    /**
     * Resolves a text target from the accessibility tree only (tree elements take priority over OCR).
     * Requires a unique match (or a unique clickable match when the text appears in multiple nodes);
     * otherwise returns null so the caller can fall back to AI/screenshot.
     */
    fun resolveTapTarget(elements: List<ScreenElement>, targetText: String): ScreenElement? =
        if (isCloseIconTarget(targetText)) resolveCloseIconTarget(elements, targetText)
        else resolveTarget(elements, targetText)

    /**
     * Tree-first close target lookup: tries the parsed target first, then common readable close
     * labels/symbols (关闭/close/×/X/叉/关闭按钮). Tree elements still win over OCR elements.
     */
    fun resolveCloseIconTarget(elements: List<ScreenElement>, target: String): ScreenElement? {
        val wanted = target.trim()
        if (wanted.isEmpty()) return null
        val enabled = elements.filter { it.enabled }
        val tree = enabled.filter { it.source != "ocr" }
        findCloseTarget(tree, wanted)?.let { return it }
        val ocr = enabled.filter { it.source == "ocr" }
        return findCloseTarget(ocr, wanted)
    }

    /**
     * Tree-first close-icon lookup. Only elements whose own label/description is a close icon or
     * close-button phrase are candidates: a unique settings row like "关闭蓝牙"/"关闭自动更新"
     * must never match, and no broad `contains("关闭")` fallback is allowed. The unique `closeLike`
     * fallback is safe because `closeLike` itself is filtered through the strict
     * [isCloseElementLabel] predicate (so `×2`/`3×5`/`交叉`/`叉烧` never become close targets).
     */
    private fun findCloseTarget(elements: List<ScreenElement>, wanted: String): ScreenElement? {
        if (elements.isEmpty()) return null
        val closeLike = elements.filter { isCloseLabelElement(it) }
        if (closeLike.isEmpty()) return null
        val exactWanted = closeLike.filter { element ->
            val wantedText = wanted.trim(*CLOSE_TARGET_QUOTES).trim()
            wantedText.isNotEmpty() && listOf(element.text, element.description, element.label)
                .any { it.trim().equals(wantedText, ignoreCase = true) }
        }
        pickUnique(exactWanted)?.let { return it }
        if (positionalHint(wanted) != null && closeLike.size > 1) {
            val withBounds = closeLike.filter { it.bounds != null }
            if (withBounds.size > 1) {
                val ranked = withBounds.sortedByDescending { positionalScore(it, wanted) }
                val best = ranked.first()
                val bestScore = positionalScore(best, wanted)
                val tied = ranked.count { positionalScore(it, wanted) == bestScore }
                if (tied == 1) return best
            }
        }
        return pickUnique(closeLike)?.takeIf { isCloseLabelElement(it) }
    }

    private fun isCloseLabelElement(element: ScreenElement): Boolean {
        val fields = listOf(element.text, element.description, element.label)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return fields.any { isCloseElementLabel(it) }
    }

    /**
     * Strict close-control element label/description:
     * - a standalone close symbol/phrase (`×`/`✕`/`✖`/`✗`/`❌`/`X`/`叉`/`叉号`/`关闭`/`关掉`/`close`);
     * - an explicit close verb + popup/window/button/icon/叉 structure (`关闭弹窗`, `关闭按钮`,
     *   `关闭图标`, `关闭广告`, `关掉弹窗`, ...);
     * - positional close targets (`右上角的叉`).
     * Rejects multipliers/equations (`×2`/`2×`/`3×5`), ordinary words containing 叉 (`交叉`,
     * `叉烧`) and settings rows (`关闭蓝牙`, `关闭自动更新`).
     */
    internal fun isCloseElementLabel(raw: String): Boolean {
        val t = raw.trim().trim(*CLOSE_TARGET_QUOTES).trim()
        if (t.isEmpty() || t.length > 16) return false
        if (isExactCloseIconTarget(t)) return true
        if (isPositionalCloseTarget(t)) return true
        val verb = CLOSE_VERB_PREFIX.matchEntire(t)
        if (verb != null) {
            val rest = verb.groupValues[1].trim()
            if (rest.isEmpty()) return true
            if (rest == "叉" || rest == "叉号") return true
            if (isPositionalCloseTarget(rest)) return true
            if (isClosePopupTarget(rest)) return true
        }
        return EN_CLOSE_ICON.matches(t)
    }

    private fun positionalHint(text: String): String? = listOf("右上", "左上", "右下", "左下").firstOrNull {
        text.contains(it)
    }

    private fun positionalScore(element: ScreenElement, wanted: String): Float {
        val bounds = element.bounds ?: return Float.NEGATIVE_INFINITY
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        return when (positionalHint(wanted)) {
            "右上" -> cx - cy
            "左上" -> -cx - cy
            "右下" -> cx + cy
            "左下" -> -cx + cy
            else -> 0f
        }
    }

    fun resolveTarget(elements: List<ScreenElement>, target: String): ScreenElement? {
        val wanted = target.trim()
        if (wanted.isEmpty()) return null
        val enabled = elements.filter { it.enabled }
        val tree = enabled.filter { it.source != "ocr" }
        findUnique(tree, wanted)?.let { return it }
        val ocr = enabled.filter { it.source == "ocr" }
        return findUnique(ocr, wanted)
    }

    private fun findUnique(elements: List<ScreenElement>, wanted: String): ScreenElement? {
        if (elements.isEmpty()) return null
        val exact = elements.filter {
            it.text.equals(wanted, ignoreCase = true) ||
                it.description.equals(wanted, ignoreCase = true) ||
                it.label.equals(wanted, ignoreCase = true)
        }
        pickUnique(exact)?.let { return it }
        val contains = elements.filter {
            it.text.contains(wanted, ignoreCase = true) ||
                it.description.contains(wanted, ignoreCase = true) ||
                it.label.contains(wanted, ignoreCase = true)
        }
        return pickUnique(contains)
    }

    private fun pickUnique(matches: List<ScreenElement>): ScreenElement? {
        if (matches.isEmpty()) return null
        if (matches.size == 1) return matches.first()
        // A switch row often has a non-actionable title + clickable row + nested Switch with the
        // same readable name; prefer the actual switch element when it is unambiguous.
        val checkable = matches.filter { it.checkable }
        if (checkable.size == 1) return checkable.first()
        val uniqueCheckable = checkable.distinctBy { it.logicalKey() }
        if (uniqueCheckable.size == 1) return uniqueCheckable.first()
        val clickableCheckable = matches.filter { it.clickable && it.checkable }
        if (clickableCheckable.size == 1) return clickableCheckable.first()
        val clickable = matches.filter { it.clickable }
        if (clickable.size == 1) return clickable.first()
        val uniqueClickable = clickable.distinctBy { it.logicalKey() }
        if (uniqueClickable.size == 1) return uniqueClickable.first()
        val unique = matches.distinctBy { it.logicalKey() }
        return if (unique.size == 1) unique.first() else null
    }

    private fun ScreenElement.logicalKey(): String =
        boundsText.ifBlank { "$text|$description|$viewId" }
}
