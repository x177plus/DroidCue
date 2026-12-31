package dev.droidcue.app.task

import dev.droidcue.app.context.ContextLexicon
import dev.droidcue.app.context.PreviousAppPolicy
import dev.droidcue.app.context.RelativeInstructionPolicy
import dev.droidcue.app.context.StandaloneCommandPolicy
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.voice.VoiceCommandRouter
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
    private val NEW_TASK_PREFIXES = ContextLexicon.NEW_TASK_PREFIXES
    private val APPEND_MARKERS = ContextLexicon.APPEND_MARKERS

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("[\\s，。！？、,.!?~～\"'“”‘’：:]"), "")

    /** Returns a high-confidence decision, or null when the LLM classifier should decide. */
    fun decide(currentInstruction: String, newText: String): LiveIntentDecision? {
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return null
        val text = normalize(trimmed)
        val current = normalize(currentInstruction)
        // Bare pause words (including 等等/先别/停止一下/停下一下) are task control, never an
        // append; longer corrections like "等一下，先别发送" are not exact pause phrases.
        if (VoiceCommandRouter.matchPause(trimmed, isFinal = true)) {
            return null
        }
        // T0: only genuinely independent standalone commands short-circuit NEW_TASK; literal tap
        // commands (including standalone "取消") stay with the append classifier while active.
        if (StandaloneCommandPolicy.isActivePreemptable(trimmed)) {
            return LiveIntentDecision(LiveInstructionIntent.NEW_TASK, "heuristic_new_command")
        }
        // T1: previous-app phrases are locally resolved by the router; here they are a new command.
        if (PreviousAppPolicy.matches(trimmed)) {
            return LiveIntentDecision(LiveInstructionIntent.NEW_TASK, "heuristic_previous_app")
        }
        // Relative corrections/retries ("向下移一点再滑动一次", "点击一次", "再执行一次") always append.
        if (RelativeInstructionPolicy.looksRelativeAdjustment(trimmed)) {
            return LiveIntentDecision(LiveInstructionIntent.CONTINUE_CURRENT, "heuristic_relative_append")
        }
        val hasNewPrefix = NEW_TASK_PREFIXES.any { text.startsWith(it) }
        val hasAppendMarker = APPEND_MARKERS.any { text.contains(it) }
        // Prefixes are only an ambiguity signal now: "把亮度调到最高" / "打开刚才那个页面" stay for the model.
        if (hasNewPrefix && !hasAppendMarker) return null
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
        // No model available: an active "打开…" prefix sentence intentionally falls back to
        // append (conservative) instead of forcing NEW_TASK without a classifier decision.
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
