package dev.droidcue.app.task

import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.provider.ProviderFactory
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

enum class LiveInstructionIntent {
    CONTINUE_CURRENT,
    NEW_TASK,
}

data class LiveIntentDecision(
    val intent: LiveInstructionIntent,
    val reason: String,
)

internal object LiveIntentHeuristics {
    private val NEW_TASK_PREFIXES = listOf(
        "返回桌面", "回到桌面", "回桌面", "返回主屏", "回到主屏", "回主屏", "返回主页", "回到主页", "回主页",
        "打开", "启动", "运行", "返回上一页", "返回", "打开通知栏", "下拉通知栏", "收起通知栏",
        "截屏", "截图", "录屏", "右滑", "左滑", "上滑", "下滑", "往右", "往左", "向上", "向下",
        "翻页", "翻到", "换一页",
    )

    private val APPEND_MARKERS = listOf(
        "不是", "不对", "错了", "说错", "搞错", "改成", "改为", "换成", "换为", "应该是",
        "我是说", "我是指", "指的是", "继续", "接着", "然后", "还有", "另外", "顺便", "补充",
        "加上", "记得", "注意", "再试", "重新", "重试", "再来", "等一下", "等等", "刚才",
        "这个任务", "当前任务", "上面那个", "先别", "别急", "内容写", "内容是", "内容改",
        "正文", "说的是", "发的是", "发成",
    )

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("[\\s，。！？、,.!?~～\"'“”‘’：:]"), "")

    /** Returns a high-confidence decision, or null when the LLM classifier should decide. */
    fun decide(currentInstruction: String, newText: String): LiveIntentDecision? {
        val text = normalize(newText)
        if (text.isEmpty()) return null
        val current = normalize(currentInstruction)
        val hasNewPrefix = NEW_TASK_PREFIXES.any { text.startsWith(it) }
        val hasAppendMarker = APPEND_MARKERS.any { text.contains(it) }
        if (hasNewPrefix && !hasAppendMarker) {
            return LiveIntentDecision(LiveInstructionIntent.NEW_TASK, "heuristic_new_command")
        }
        if (hasAppendMarker && !hasNewPrefix) {
            return LiveIntentDecision(LiveInstructionIntent.CONTINUE_CURRENT, "heuristic_append")
        }
        if (hasNewPrefix && hasAppendMarker) return null
        // Repeating the same standalone command is a fresh request, not a supplement.
        if (current.isNotBlank() && text == current) {
            return LiveIntentDecision(LiveInstructionIntent.NEW_TASK, "heuristic_repeat")
        }
        return null
    }
}

internal fun parseLiveIntentAnswer(raw: String?): LiveInstructionIntent? {
    val text = raw?.trim()?.lowercase() ?: return null
    if (text.isEmpty()) return null
    val start = text.indexOf('{')
    val end = text.lastIndexOf('}')
    if (start >= 0 && end > start) {
        val parsed = runCatching {
            Json.parseToJsonElement(text.substring(start, end + 1))
                .jsonObject["decision"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        }.getOrNull()
        if (parsed == "new" || parsed == "append") {
            return if (parsed == "new") LiveInstructionIntent.NEW_TASK else LiveInstructionIntent.CONTINUE_CURRENT
        }
    }
    val hasNew = Regex("(?<![a-z])new(?![a-z])").containsMatchIn(text)
    val hasAppend = Regex("(?<![a-z])append(?![a-z])").containsMatchIn(text)
    return when {
        hasNew && !hasAppend -> LiveInstructionIntent.NEW_TASK
        hasAppend && !hasNew -> LiveInstructionIntent.CONTINUE_CURRENT
        else -> null
    }
}

/**
 * Decides whether a live utterance supplements/corrects the running task or is a brand-new command.
 * High-confidence commands are resolved locally; only ambiguous sentences ask the text model (no screenshot).
 */
class LiveInstructionClassifier(
    private val providerFactory: ProviderFactory,
    private val settingsStore: SettingsStore,
    private val timeoutMs: Long = 1800L,
) {
    suspend fun classify(current: ActiveTaskState, newText: String): LiveIntentDecision {
        val text = newText.trim()
        if (text.isEmpty()) return LiveIntentDecision(LiveInstructionIntent.CONTINUE_CURRENT, "empty")
        LiveIntentHeuristics.decide(current.instruction, text)?.let { return it }
        val provider = runCatching { providerFactory.create(settingsStore.state.value) }.getOrNull()
            ?: return LiveIntentDecision(LiveInstructionIntent.CONTINUE_CURRENT, "fallback_no_model")
        val prompt = buildString {
            appendLine("当前正在执行的任务：${current.instruction.take(300)}")
            appendLine("当前进度：${current.progress.take(80)}")
            appendLine("最近动作：${current.steps.lastOrNull()?.actionSummary?.take(80) ?: "无"}")
            appendLine("用户最新一句话：${text.take(300)}")
            appendLine()
            append("请判断用户最新一句话的意图：append 表示继续/补充/修正当前任务；new 表示开始一个与当前任务无关的新任务。只输出一个词：append 或 new。不确定时输出 append。")
        }
        val answer = withTimeoutOrNull(timeoutMs) {
            runCatching { provider.complete(CLASSIFIER_SYSTEM, prompt, maxOutputTokens = 16) }.getOrNull()
        }
        return when (parseLiveIntentAnswer(answer)) {
            LiveInstructionIntent.NEW_TASK -> LiveIntentDecision(LiveInstructionIntent.NEW_TASK, "model")
            LiveInstructionIntent.CONTINUE_CURRENT -> LiveIntentDecision(LiveInstructionIntent.CONTINUE_CURRENT, "model")
            null -> LiveIntentDecision(LiveInstructionIntent.CONTINUE_CURRENT, "fallback_append")
        }
    }

    private companion object {
        const val CLASSIFIER_SYSTEM = "你是实时语音指令意图分类器。只输出 append 或 new，不要解释。"
    }
}
