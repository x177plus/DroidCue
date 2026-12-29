package dev.droidcue.app.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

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

data class ParsedTextPlan(
    val steps: List<PlannedStep>,
    val needsVision: Boolean = false,
    val reason: String = "",
)

/**
 * Text-only task planner: one model call converts a natural-language instruction into an explicit
 * ordered step plan without screenshots. A deterministic executor then resolves each step against
 * the live accessibility tree and only invokes vision for targets the tree/OCR cannot resolve.
 */
object TextPlanner {
    const val MAX_STEPS = 12
    private const val MAX_TEXT_LENGTH = 2000
    private const val MAX_TARGET_LENGTH = 120
    private const val MAX_SCREEN_PLACEHOLDER_LENGTH = 16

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
    private val BARE_SCREEN_PLACEHOLDERS = setOf("答案", "结果", "题目", "内容", "文本", "答案内容", "题目内容")
    private val QUOTE_PAIRS = listOf(
        '“' to '”', '‘' to '’', '「' to '」', '『' to '』', '"' to '"', '\'' to '\'',
    )

    private val ACTION_HINTS = listOf(
        "打开", "启动", "进入", "点击", "点一下", "点开", "按一下", "长按", "输入", "填写", "填入", "填",
        "发送", "发给", "发消息", "发一条", "回复", "提交", "保存", "搜索", "查找",
        "返回", "回到", "滑动", "滑一", "滚动", "滚一", "下拉", "关闭", "开启", "切换", "选择",
        "设置", "调整", "调高", "调低", "调大", "调小", "调亮", "调暗", "调到", "调成", "改成",
        "改为", "静音", "截屏", "截图", "拨号", "打电话", "播放", "暂停", "停止播放", "清空",
        "清除", "复制", "粘贴", "进入", "退出", "打开链接", "访问", "静音", "振动",
    )

    fun looksActionable(instruction: String): Boolean =
        ACTION_HINTS.any { instruction.contains(it) }

    /** H5/M5-05: one authorized literal occurrence with its control target hint and position. */
    private data class AuthorizedInputOccurrence(
        val literal: String,
        val normalized: String,
        /** Control name/position preceding (or following) the input verb, normalized lowercase. */
        val targetHint: String,
    )

    /** Strips quoted literal segments for the screen-reference heuristic and collects their text. */
    private fun splitQuotedLiterals(instruction: String): Pair<String, Set<String>> {
        val (outside, literals, _) = scanQuotedLiterals(instruction)
        return outside to literals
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

    private fun scanQuotedOccurrences(instruction: String): Triple<String, Set<String>, List<AuthorizedInputOccurrence>> {
        val outside = StringBuilder(instruction.length)
        val literals = linkedSetOf<String>()
        val authorized = mutableListOf<AuthorizedInputOccurrence>()
        var index = 0
        while (index < instruction.length) {
            val ch = instruction[index]
            val close = QUOTE_PAIRS.firstOrNull { it.first == ch }?.second
            if (close != null) {
                val end = findClosingQuote(instruction, index, ch, close)
                if (end > index + 1) {
                    val inner = instruction.substring(index + 1, end).trim()
                    if (inner.isNotEmpty()) {
                        literals += inner
                        if (isAuthorizedInputLiteral(instruction, index, end + 1)) {
                            authorized += AuthorizedInputOccurrence(
                                literal = inner,
                                normalized = stripWrappingQuotes(inner),
                                targetHint = targetHintFor(instruction, index, end + 1),
                            )
                        }
                    }
                    outside.append(' ')
                    index = end + 1
                    continue
                }
            }
            outside.append(ch)
            index++
        }
        return Triple(outside.toString(), literals, authorized)
    }

    /** Extracts the control-name context attached to one quoted input literal (best effort). */
    private fun targetHintFor(instruction: String, quoteStart: Int, quoteEndExclusive: Int): String {
        val clauseDelimiters = charArrayOf('，', ',', '；', ';', '。', '\n', '、')
        var clauseStart = 0
        for (i in quoteStart - 1 downTo 0) {
            if (instruction[i] in clauseDelimiters) {
                clauseStart = i + 1
                break
            }
        }
        val prefix = instruction.substring(clauseStart, quoteStart).trim()
        val verbBefore = INPUT_VERB_BEFORE.find(prefix)
        if (verbBefore != null) {
            return cleanControlHint(prefix.substring(0, verbBefore.range.first))
        }
        val rawSuffix = instruction.substring(quoteEndExclusive)
        var suffixEnd = rawSuffix.length
        for (i in rawSuffix.indices) {
            if (rawSuffix[i] in clauseDelimiters) {
                suffixEnd = i
                break
            }
        }
        val suffix = rawSuffix.substring(0, suffixEnd).trim()
        val verbAfter = INPUT_VERB_AFTER.find(suffix)
        if (verbAfter != null) {
            return cleanControlHint(suffix.substring(verbAfter.range.last + 1))
        }
        return ""
    }

    private fun cleanControlHint(raw: String): String {
        var text = raw.trim()
            .trim('「', '」', '『', '』', '“', '”', '‘', '’', '"', '\'', '【', '】', '[', ']', '：', ':', ' ')
        while (text.isNotEmpty() && (text.startsWith("把") || text.startsWith("将") ||
                text.startsWith("在") || text.startsWith("向") || text.startsWith("给"))
        ) {
            text = text.substring(1).trim()
        }
        // M19-10: strip leading tap/control verbs from the target hint so 「点击输入框填入‘甲’」
        // and the model target 「输入框」 compare as the same control.
        val leadingVerb = Regex("^(?:点击|点一下|点开|点选|选择|选中|长按|按下|按一下|定位|找到|打开)\\s*")
        while (true) {
            val next = leadingVerb.replaceFirst(text, "").trim()
            if (next == text) break
            text = next
        }
        val trailingVerb = Regex("\\s*(?:点击|点一下|点开|点选|选择|选中|长按|按下|按一下|定位|找到|打开)\\s*$")
        while (true) {
            val next = trailingVerb.replaceFirst(text, "").trim()
            if (next == text) break
            text = next
        }
        return text.lowercase()
    }

    private fun normalizeTargetToken(raw: String): String = raw.trim()
        .lowercase()
        .replace(Regex("[\\s「」『』“”‘’\"'【】\\[\\]：:,，。；;]"), "")

    private fun scanQuotedLiterals(instruction: String): Triple<String, Set<String>, Set<String>> {
        val (outside, literals, authorized) = scanQuotedOccurrences(instruction)
        return Triple(outside, literals, authorized.map { it.literal }.toCollection(linkedSetOf()))
    }

    /**
     * M4: only quoted text explicitly tied to an input/fill verb is a user-authorized literal.
     * Control-name positions such as ‘内容’输入框 / “X”按钮 are never input literals.
     */
    internal fun authorizedInputLiterals(instruction: String): Set<String> =
        scanQuotedOccurrences(instruction).third.map { it.literal }.toCollection(linkedSetOf())

    /** M-04: ordered authorized input literals, preserving duplicate/colliding spellings. */
    internal fun authorizedInputLiteralList(instruction: String): List<String> =
        scanQuotedOccurrences(instruction).third.map { it.literal }

    private fun authorizedInputOccurrences(instruction: String): List<AuthorizedInputOccurrence> =
        scanQuotedOccurrences(instruction).third

    private val INPUT_VERB_BEFORE = InputVerbPolicy.INPUT_VERB_BEFORE
    private val INPUT_VERB_AFTER = InputVerbPolicy.INPUT_VERB_AFTER
    private val CONTROL_SUFFIX_AFTER = Regex("^\\s*(?:输入框|文本框|输入栏|按钮|控件|开关|选项|图标|菜单|栏|框)")
    private val CONTROL_BEFORE = Regex("(?:点击|点一下|点开|点选|长按|选择|选中|定位|找到|打开|按下|按一下)\\s*$")
    private val REVERSE_OBJECT_BEFORE = Regex("(?:把|将)\\s*$")

    private fun isAuthorizedInputLiteral(instruction: String, quoteStart: Int, quoteEnd: Int): Boolean {
        val before = instruction.substring(0, quoteStart).trimEnd()
        val after = instruction.substring(quoteEnd)
        if (CONTROL_SUFFIX_AFTER.containsMatchIn(after)) return false
        // M-04: 点击‘内容’输入‘你好’ — the quote is a control target, not an input literal.
        if (CONTROL_BEFORE.containsMatchIn(before)) return false
        if (INPUT_VERB_BEFORE.containsMatchIn(before)) return true
        // Reverse object-before authorization is limited to explicit 把/将‘X’填入/输入/填到 structures.
        return REVERSE_OBJECT_BEFORE.containsMatchIn(before) && INPUT_VERB_AFTER.containsMatchIn(after)
    }

    /**
     * M-04/N-M03: recursively peel every matched outer quote pair. A single-layer strip let the
     * model hide a placeholder behind `““内容””`, so placeholder/authorization checks must compare
     * the fully normalized text while still remembering the user's literal spelling for the final
     * TYPE argument.
     */
    private fun stripWrappingQuotes(raw: String): String {
        var text = raw.trim()
        var changed = true
        while (changed && text.length >= 2) {
            changed = false
            val first = text.first()
            val last = text.last()
            if (QUOTE_PAIRS.any { it.first == first && it.second == last }) {
                text = text.substring(1, text.length - 1).trim()
                changed = true
            }
        }
        return text
    }

    /**
     * Conservative screen-reference heuristic: instructions that ask to read screen content
     * (a task description, a question/answer, a picture) must skip the screenshot-free planner
     * and go straight to the visual loop. Plain actionable instructions are unaffected.
     * L2: quoted literal input (e.g. 输入‘标准答案是8’ / 输入"结果") is not a screen reference.
     */
    fun requiresScreenContent(instruction: String): Boolean {
        val (outsideQuotes, _) = splitQuotedLiterals(instruction)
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

    private val SCREEN_REFERENCE_IN_TARGET = Regex(
        "屏幕上的|屏幕中|屏幕里|屏幕的|屏幕说明|画面上的|画面中|画面里|画面内容|图中的|图上|图片里|图片中|照片里|照片中|" +
            "当前屏幕|当前画面|这道题|这题|读题|正确选项|错误选项",
    )

    /** M1: screen-reading/inference instructions must bypass FastCommands/direct vision tap shortcuts. */
    fun requiresFullVisualLoop(instruction: String): Boolean = requiresScreenContent(instruction)

    private fun isScreenContentPlaceholder(raw: String): Boolean {
        val text = stripWrappingQuotes(raw)
        if (text.isEmpty() || text.length > MAX_SCREEN_PLACEHOLDER_LENGTH) return false
        if (text in BARE_SCREEN_PLACEHOLDERS) return true
        return requiresScreenContent(text)
    }

    val SYSTEM: String = """
你是 DroidCue 的文本任务规划器：把用户指令拆成有序界面步骤，不看截图、不执行操作。
只输出一个 JSON 对象，不要 Markdown、代码块、解释、分析或多余字段。

可用 action：
- launch_app: app（显示名）或 package
- tap: target（目标核心文字/名称，优先用户原话，不带动词及“页面/按钮/选项”后缀），role 可选 text/button/icon/input
- type: text（完整文本），target/role 可选（不填表示当前唯一输入框）
- clear_text: target/role 可选
- scroll: direction 为 up/down
- swipe: direction 为 left/right/up/down
- press_key: key 为 back/home/recents/notifications
- open_url: url
- wait_for: target（等待出现的文字）
- set_toggle: target（开关名称，用户原词，不带“开关”后缀），value 为 true 打开 / false 关闭，切换类省略 value

格式示例：
{"needs_vision":false,"reason":"","steps":[{"action":"launch_app","app":"OrbDrop"},{"action":"tap","target":"D1159","role":"text"},{"action":"type","text":"测试你好","target":"输入框","role":"input"},{"action":"tap","target":"发送","role":"button"}]}

规则：
1. 能根据文字明确拆解才返回 steps；需要看屏幕（总结/回答、识别图片或图标、比较视觉信息、按颜色/位置/第几个选择）或无法确定目标时，返回 {"needs_vision":true,"reason":"原因","steps":[]}；需要从屏幕读取输入内容（题目、答案、图片/画面/截图内容等）时同样返回 needs_vision，不要编造字面文本。
2. 不要臆造或翻译目标名称。输入框 target="输入框", role="input"；发送按钮 target="发送", role="button"；其他按用户原词并标 role="button"/"text"。
2.1 「打开/关闭/开启/关掉/切换 X」如果 X 看起来像设置项或开关（例如颜色反转、WLAN、蓝牙、勿扰），使用 set_toggle；launch_app 只用于明确的应用名称。
3. 输入文字直接输出 type，执行器会自动找输入框；只有必须先点开搜索框或特定输入框时才加 tap。搜索类任务按“打开搜索入口 → 输入关键词 → 点击搜索”排序，不要重复规划多次点击同一个搜索按钮。
4. 用户提到应用名时用 launch_app；明显继续操作当前前台应用时不要重复 launch_app。launch_app 的 app 必须填写桌面/应用列表上实际显示的名称（例如系统浏览器常见标签是「浏览器」），不要自行添加品牌前缀。
5. 最多 12 步，严格按用户顺序；不要输出 finish；禁止规划密码、验证码、支付、删除/清空敏感数据等需用户亲自处理的步骤，遇到则返回 needs_vision 或空 steps。
6. 如果当前前台是桌面/启动器（例如名称含「桌面」或包名含 launcher），或用户只要求搜索/查找某内容但没有指定应用且当前界面没有明确搜索入口，不要规划在桌面上点击「搜索」，也不要启动或点击与搜索词同名的应用/游戏图标；应返回 needs_vision，或先 launch_app 打开对应本机应用（例如浏览器、天气、时钟、日历、计算器、备忘录、联系人、电话、短信、音乐、视频、地图等），只有确实需要使用浏览器/网页搜索时才打开浏览器（使用桌面/应用列表显示的实际应用名，例如「浏览器」）。凡是能用手机本机应用完成的需求，优先使用对应本机应用（系统自带优先），不要改用浏览器搜索；除非用户明确要求搜索/浏览器或本机没有对应应用。
""".trimIndent()

    fun buildUserPrompt(instruction: String, foregroundApp: String, foregroundPackage: String): String = buildString {
        appendLine("用户指令：$instruction")
        if (foregroundApp.isNotBlank()) {
            appendLine("当前前台应用：$foregroundApp（$foregroundPackage）")
        }
        appendLine("只返回 JSON，不要分析或解释。")
    }

    /**
     * Parses a planner response. Returns null when the response is not a valid, safe plan so the
     * caller can fall back to the visual agent loop.
     */
    fun parse(raw: String, instruction: String? = null): ParsedTextPlan? {
        val json = extractJsonObject(raw) ?: return null
        val obj = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
        val needsVision = (obj["needs_vision"] as? JsonPrimitive)?.booleanOrNull == true
        val reason = obj.str("reason").orEmpty().trim().take(160)
        if (needsVision) return ParsedTextPlan(emptyList(), needsVision = true, reason = reason)
        val array = obj["steps"] as? JsonArray ?: return null
        if (array.isEmpty() || array.size > MAX_STEPS) return null
        val steps = ArrayList<PlannedStep>(array.size)
        for (element in array) {
            val stepObj = element as? JsonObject ?: return null
            steps += parseStep(stepObj) ?: return null
        }
        // M4/N-M03/M-04: only a quoted literal attached to an input verb in the user's original
        // instruction authorizes literal typing. Recursively unwrap model-returned outer quotes
        // before placeholder checks; only a matched user-authorised literal may rewrite the actual
        // TYPE argument (用户输入‘内容’，模型返回“内容” => 实际输入 内容；用户明确要求引号时保留字面引号).
        // M-04: multiple authorized literals that normalize to the same text (e.g. ‘内容’ and
        // ““内容””) bind in INPUT-ACTION ORDER to their original spelling; ambiguous normalized
        // candidates without an unambiguous positional mapping fail closed as needsVision.
        val authorizedOccurrences = authorizedInputOccurrences(instruction.orEmpty())
        val typeStepCount = steps.count { it.action == PlanAction.TYPE }
        var typeIndex = 0
        val usedLiteralIndices = mutableSetOf<Int>()
        val resolvedSteps = ArrayList<PlannedStep>(steps.size)
        for (step in steps) {
            if (step.action != PlanAction.TYPE) {
                resolvedSteps += step
                continue
            }
            val position = typeIndex++
            when (
                val binding = resolveAuthorizedLiteral(
                    step.text,
                    step.target,
                    authorizedOccurrences,
                    position,
                    typeStepCount,
                    usedLiteralIndices,
                )
            ) {
                is AuthorizedLiteralBinding.Matched -> {
                    usedLiteralIndices += binding.index
                    val matchedLiteral = binding.literal
                    val matchedOccurrence = authorizedOccurrences.getOrNull(binding.index)
                    val boundTarget = bindAuthorizedInputTarget(step, matchedOccurrence, authorizedOccurrences)
                        ?: return ParsedTextPlan(
                            emptyList(),
                            needsVision = true,
                            reason = "输入目标与指令中的授权输入控件不一致或无法唯一确定，需要先确认输入控件",
                        )
                    var updated = if (matchedLiteral == step.text) step else step.copy(text = matchedLiteral)
                    if (updated.target != boundTarget) updated = updated.copy(target = boundTarget)
                    resolvedSteps += updated
                    continue
                }
                AuthorizedLiteralBinding.Ambiguous -> {
                    return ParsedTextPlan(
                        emptyList(),
                        needsVision = true,
                        reason = "多个授权输入字面量无法按目标与顺序唯一确定，需要先确认输入内容",
                    )
                }
                AuthorizedLiteralBinding.None -> {
                    // M19-10: when the instruction clearly authorizes literal input text and the
                    // model returns different content, never inherit only the target and type the
                    // model's arbitrary replacement. Fail closed and ask for confirmation/replan.
                    if (authorizedOccurrences.isNotEmpty()) {
                        return ParsedTextPlan(
                            emptyList(),
                            needsVision = true,
                            reason = "模型输入内容与用户明确授权的字面量不一致，需要确认输入内容",
                        )
                    }
                }
            }
            if (isScreenContentPlaceholder(step.text)) {
                return ParsedTextPlan(
                    emptyList(),
                    needsVision = true,
                    reason = "输入内容来自屏幕信息（题目/答案/图片等），需要先识别屏幕",
                )
            }
            val boundTarget = bindAuthorizedInputTarget(step, null, authorizedOccurrences)
                ?: return ParsedTextPlan(
                    emptyList(),
                    needsVision = true,
                    reason = "输入目标与指令中的授权输入控件不一致或无法唯一确定，需要先确认输入控件",
                )
            resolvedSteps += if (step.target == boundTarget) step else step.copy(target = boundTarget)
        }
        // M19-10: validate occurrence count as well as target/content; a plan that omits or adds
        // TYPE steps relative to explicitly authorized literals cannot be silently accepted.
        if (authorizedOccurrences.isNotEmpty() &&
            (typeStepCount != authorizedOccurrences.size || usedLiteralIndices.size != authorizedOccurrences.size)
        ) {
            return ParsedTextPlan(
                emptyList(),
                needsVision = true,
                reason = "模型输入步骤与用户授权的输入字面量数量不一致，需要确认输入内容",
            )
        }
        return ParsedTextPlan(resolvedSteps, reason = reason)
    }

    private fun normalizedTargetToken(raw: String): String =
        normalizeTargetToken(PlannedTargetResolver.normalizeTarget(raw))

    /**
     * H8-05: bind the explicit input target extracted from the user's instruction to the final
     * PlannedStep. An omitted model target inherits the authorized target; a conflict or an
     * unbindable multi-target instruction returns null so the caller fails closed as needsVision.
     */
    private fun bindAuthorizedInputTarget(
        step: PlannedStep,
        matchedOccurrence: AuthorizedInputOccurrence?,
        authorized: List<AuthorizedInputOccurrence>,
    ): String? {
        val modelTarget = step.target.trim()
        val hinted = authorized.filter { it.targetHint.isNotBlank() }
        val matchedHint = matchedOccurrence?.targetHint?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { PlannedTargetResolver.normalizeTarget(it) }
            ?.takeIf { it.isNotBlank() }
        if (modelTarget.isNotEmpty()) {
            if (matchedHint != null &&
                normalizedTargetToken(modelTarget) != normalizedTargetToken(matchedHint)
            ) {
                return null
            }
            if (matchedHint == null && hinted.isNotEmpty()) {
                val allowed = hinted.map { PlannedTargetResolver.normalizeTarget(it.targetHint) }
                    .filter { it.isNotBlank() }
                    .distinctBy { normalizedTargetToken(it) }
                if (allowed.isNotEmpty() &&
                    allowed.none { normalizedTargetToken(it) == normalizedTargetToken(modelTarget) }
                ) {
                    return null
                }
            }
            return modelTarget
        }
        if (matchedHint != null) return matchedHint
        if (hinted.isEmpty()) return ""
        val distinctHints = hinted.map { PlannedTargetResolver.normalizeTarget(it.targetHint) }
            .filter { it.isNotBlank() }
            .distinctBy { normalizedTargetToken(it) }
        return if (distinctHints.size == 1) distinctHints.single() else null
    }

    private sealed class AuthorizedLiteralBinding {
        data class Matched(val literal: String, val index: Int) : AuthorizedLiteralBinding()
        data object Ambiguous : AuthorizedLiteralBinding()
        data object None : AuthorizedLiteralBinding()
    }

    private fun resolveAuthorizedLiteral(
        raw: String,
        stepTarget: String,
        authorized: List<AuthorizedInputOccurrence>,
        typePosition: Int,
        typeStepCount: Int,
        usedIndices: Set<Int>,
    ): AuthorizedLiteralBinding {
        if (authorized.isEmpty()) return AuthorizedLiteralBinding.None
        val rawTrim = raw.trim()
        val normalized = stripWrappingQuotes(rawTrim)
        val candidates = authorized.withIndex().filter { (_, occurrence) ->
            occurrence.literal == rawTrim || occurrence.normalized == normalized
        }
        if (candidates.isEmpty()) return AuthorizedLiteralBinding.None
        val target = normalizeTargetToken(stepTarget)
        val hasHint = authorized.any { it.targetHint.isNotBlank() }
        val multiAuthorized = authorized.size > 1
        fun matchedByTarget(): List<IndexedValue<AuthorizedInputOccurrence>> {
            if (target.isEmpty() || !hasHint) return emptyList()
            // H7-05: explicit targets must match the instruction's control hint exactly after
            // normalization; loose substring matching turned 「副标题」 into 「标题」.
            return authorized.withIndex().filter { (_, occurrence) ->
                val hint = normalizeTargetToken(occurrence.targetHint)
                hint.isNotEmpty() && hint == target
            }
        }
        // M5-05: every multi-authorized scenario validates the model target against the
        // instruction's literal/control mapping, including a unique literal candidate, and always
        // checks literal reuse. Conflicts or non-unique mappings fail closed as needsVision.
        if (multiAuthorized) {
            if (target.isNotEmpty() && hasHint) {
                val matched = matchedByTarget()
                if (matched.size != 1) return AuthorizedLiteralBinding.Ambiguous
                val (index, occurrence) = matched.single()
                if (candidates.none { it.index == index }) return AuthorizedLiteralBinding.Ambiguous
                if (index in usedIndices) return AuthorizedLiteralBinding.Ambiguous
                return AuthorizedLiteralBinding.Matched(occurrence.literal, index)
            }
            if (candidates.size == 1) {
                val (index, occurrence) = candidates.single()
                if (authorized.size != typeStepCount || typePosition !in authorized.indices || index != typePosition) {
                    return AuthorizedLiteralBinding.Ambiguous
                }
                if (index in usedIndices) return AuthorizedLiteralBinding.Ambiguous
                return AuthorizedLiteralBinding.Matched(occurrence.literal, index)
            }
            // Normalized literals collide; positional binding is kept only when unambiguous.
            if (authorized.size != typeStepCount || typePosition !in authorized.indices) {
                return AuthorizedLiteralBinding.Ambiguous
            }
            val index = typePosition
            if (candidates.none { it.index == index }) return AuthorizedLiteralBinding.Ambiguous
            if (index in usedIndices) return AuthorizedLiteralBinding.Ambiguous
            return AuthorizedLiteralBinding.Matched(authorized[index].literal, index)
        }
        if (candidates.size == 1) {
            val (index, occurrence) = candidates.single()
            if (index in usedIndices) return AuthorizedLiteralBinding.Ambiguous
            // H7-05: even a unique literal candidate must still validate an explicit target
            // against the instruction's control hint.
            if (target.isNotEmpty() && hasHint) {
                val hint = normalizeTargetToken(occurrence.targetHint)
                if (hint.isEmpty() || hint != target) return AuthorizedLiteralBinding.Ambiguous
            }
            return AuthorizedLiteralBinding.Matched(occurrence.literal, index)
        }
        return AuthorizedLiteralBinding.Ambiguous
    }

    private fun parseStep(obj: JsonObject): PlannedStep? {
        val action = PlanAction.from(obj.str("action")) ?: return null
        val targetRaw = obj.str("target").orEmpty().trim()
        val roleRaw = obj.str("role").orEmpty().trim().lowercase()
        val role = when (roleRaw) {
            "input", "button", "text", "icon" -> roleRaw
            else -> ""
        }
        val app = LaunchAppPolicy.normalizeAppQuery((obj.str("app") ?: obj.str("application")).orEmpty()).take(60)
        val pkg = obj.str("package").orEmpty().trim().take(120)
        val text = obj.str("text").orEmpty().take(MAX_TEXT_LENGTH)
        val url = obj.str("url").orEmpty().trim().take(2000)
        val timeoutMs = ((obj["timeoutMs"] as? JsonPrimitive)?.intOrNull ?: 3000).coerceIn(200, 10_000)
        val rawValue = obj["value"] as? JsonPrimitive
        val toggleValue = when {
            rawValue == null -> null
            rawValue.booleanOrNull != null -> rawValue.booleanOrNull
            else -> when (rawValue.contentOrNull?.trim()?.lowercase()) {
                "true", "on", "开", "开启", "打开" -> true
                "false", "off", "关", "关闭", "关掉" -> false
                else -> null
            }
        }
        var target = PlannedTargetResolver.normalizeTarget(targetRaw).take(MAX_TARGET_LENGTH)
        var key = ""
        var direction = ""
        return when (action) {
            PlanAction.LAUNCH_APP -> {
                if (app.isBlank() && pkg.isBlank()) return null
                // M5-06: an explicit package wins; never retain an extra unverified app label that
                // could later be used to rebuild summaries/errors from the raw model step.
                PlannedStep(
                    action = action,
                    app = if (pkg.isNotBlank()) "" else app,
                    packageName = pkg,
                )
            }
            PlanAction.TAP -> {
                if (target.isBlank() && role != "input") return null
                PlannedStep(action = action, target = target, role = role)
            }
            PlanAction.TYPE -> {
                if (text.isEmpty()) return null
                PlannedStep(action = action, target = target, role = role, text = text)
            }
            PlanAction.CLEAR_TEXT -> PlannedStep(action = action, target = target, role = role)
            PlanAction.SCROLL -> {
                direction = normalizeDirection(obj.str("direction")) ?: return null
                if (direction != "up" && direction != "down") return null
                PlannedStep(action = action, direction = direction)
            }
            PlanAction.SWIPE -> {
                direction = normalizeDirection(obj.str("direction")) ?: return null
                PlannedStep(action = action, direction = direction)
            }
            PlanAction.PRESS_KEY -> {
                key = normalizeKey(obj.str("key")) ?: return null
                PlannedStep(action = action, key = key)
            }
            PlanAction.OPEN_URL -> {
                if (url.isBlank()) return null
                PlannedStep(action = action, url = url)
            }
            PlanAction.WAIT_FOR -> {
                target = target.ifBlank { text.trim().take(MAX_TARGET_LENGTH) }
                if (target.isBlank()) return null
                PlannedStep(action = action, target = target, timeoutMs = timeoutMs)
            }
            PlanAction.SET_TOGGLE -> {
                if (target.isBlank()) return null
                PlannedStep(action = action, target = target, value = toggleValue)
            }
        }
    }

    private fun normalizeKey(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "back", "返回", "返回键", "上一页" -> "back"
        "home", "桌面", "主屏", "主页", "返回桌面" -> "home"
        "recents", "recent", "最近任务", "多任务" -> "recents"
        "notifications", "notification", "通知栏", "下拉通知栏" -> "notifications"
        else -> null
    }

    private fun normalizeDirection(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "up", "上", "向上", "往上", "↑" -> "up"
        "down", "下", "向下", "往下", "↓" -> "down"
        "left", "左", "向左", "往左", "←" -> "left"
        "right", "右", "向右", "往右", "→" -> "right"
        else -> null
    }

    private fun extractJsonObject(raw: String): String? {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return trimmed.substring(start, end + 1)
    }

    private fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
}
