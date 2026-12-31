package dev.droidcue.app.context

import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.provider.ProviderFactory
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

enum class ContextRouteKind {
    NEW_TASK,
    CONTINUATION,
    PREVIOUS_APP,
    REJECTED,
}

data class ContextRouteDecision(
    val kind: ContextRouteKind,
    val instruction: String,
    val intent: ContextIntent? = null,
    val intentLabel: String = "",
    val contextBlock: String? = null,
    val continuedFromTaskId: String? = null,
    val previousPackage: String? = null,
    val reason: String = "",
    val errorMessage: String? = null,
) {
    val isContinuation: Boolean get() = kind == ContextRouteKind.CONTINUATION
}

sealed interface ContextIdleResult {
    data class Decided(val decision: ContextRouteDecision) : ContextIdleResult
    data class NeedsClassifier(val context: ContextState) : ContextIdleResult
}

sealed interface ContextActivePreempt {
    data class Replace(val reason: String, val previousPackage: String? = null) : ContextActivePreempt
    data class Reject(val message: String) : ContextActivePreempt
}

fun interface ContextIntentClassifierApi {
    suspend fun classify(instruction: String, context: ContextState): ContextIntent
}

/** T3: one tiny text-only classification for ambiguous idle follow-ups with a valid context. */
class ContextIntentClassifier(
    private val providerFactory: ProviderFactory,
    private val settingsStore: SettingsStore,
    private val timeoutMs: Long = 1700L,
) : ContextIntentClassifierApi {
    override suspend fun classify(instruction: String, context: ContextState): ContextIntent {
        val provider = runCatching { providerFactory.create(settingsStore.state.value) }.getOrNull()
            ?: return ContextIntent.NEW_TASK
        val answer = withTimeoutOrNull(timeoutMs) {
            runCatching {
                provider.complete(
                    CONTEXT_INTENT_SYSTEM,
                    buildContextIntentPrompt(instruction, context),
                    maxOutputTokens = 24,
                )
            }.getOrNull()
        }
        return parseContextIntentAnswer(answer)
    }

    companion object {
        const val CONTEXT_INTENT_SYSTEM =
            "你是实时指令接续分类器。只输出 JSON：{\"intent\":\"new|retry|continue|adjust|modify\"}，不要解释。"
    }
}

fun buildContextIntentPrompt(instruction: String, context: ContextState): String = buildString {
    val action = context.lastAction?.semanticOnly()?.display()?.take(120) ?: "无"
    appendLine(
        "上一任务：目标=${ContextSanitizer.clean(context.goal, ContextLimits.MAX_GOAL_CHARS)}" +
            "；最近动作=$action；状态=${context.status}",
    )
    context.lastFailure?.let { failure ->
        val code = failure.errorCode?.let { "($it)" }.orEmpty()
        appendLine("上次失败：${ContextSanitizer.clean(failure.error, 80)}$code")
    }
    appendLine("用户本句：${ContextSanitizer.clean(instruction, 120)}")
    append("只输出 JSON：{\"intent\":\"new|retry|continue|adjust|modify\"}；不确定输出 new。")
}

fun parseContextIntentAnswer(raw: String?): ContextIntent {
    val text = raw?.trim()?.lowercase().orEmpty()
    if (text.isEmpty()) return ContextIntent.NEW_TASK
    val start = text.indexOf('{')
    val end = text.lastIndexOf('}')
    if (start >= 0 && end > start) {
        val parsed = runCatching {
            val obj = Json.parseToJsonElement(text.substring(start, end + 1)).jsonObject
            (obj["intent"] ?: obj["decision"])?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        }.getOrNull()
        if (parsed != null) return mapContextIntentWord(parsed) ?: ContextIntent.NEW_TASK
    }
    val found = Regex("(?<![a-z])(new|retry|continue|resume|adjust|modify)(?![a-z])")
        .findAll(text)
        .map { it.groupValues[1] }
        .toSet()
    if (found.size != 1) return ContextIntent.NEW_TASK
    return mapContextIntentWord(found.first()) ?: ContextIntent.NEW_TASK
}

private fun mapContextIntentWord(word: String): ContextIntent? = when (word) {
    "new", "new_task" -> ContextIntent.NEW_TASK
    "retry", "retry_task" -> ContextIntent.RETRY_TASK
    "continue", "continue_task", "resume" -> ContextIntent.CONTINUE_TASK
    "adjust", "adjust_action" -> ContextIntent.ADJUST_ACTION
    "modify", "modify_instruction" -> ContextIntent.MODIFY_INSTRUCTION
    else -> null
}

/**
 * Shared T0-T3 routing for idle/active live instructions.
 * Priority: T0 standalone command -> T1 previous-app anchor -> active task routing -> idle T2/T3.
 */
class ContextInstructionResolver(
    private val stateProvider: () -> ContextState?,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val epochProvider: () -> Long? = { null },
    private val screenProvider: () -> ContextScreenSnapshot? = { null },
    private val classifier: ContextIntentClassifierApi? = null,
) {
    private fun now(): Long = clock()
    private fun epoch(): Long? = epochProvider()

    private fun freshState(): ContextState? {
        val state = stateProvider() ?: return null
        return state.takeIf { ContextKeyPolicy.isFresh(it, now(), epoch()) }
    }

    private fun validContinuationState(sessionId: String? = null): ContextState? {
        val state = freshState() ?: return null
        if (!ContextContinuationPolicy.isValidForContinuation(state, now(), epoch())) return null
        // Live sessions are a context boundary: a different live session never inherits the old one.
        if (!sessionId.isNullOrBlank() && !state.sessionId.isNullOrBlank() && state.sessionId != sessionId) {
            return null
        }
        return state
    }

    private fun newTask(instruction: String, reason: String): ContextRouteDecision =
        ContextRouteDecision(
            kind = ContextRouteKind.NEW_TASK,
            instruction = instruction,
            intent = ContextIntent.NEW_TASK,
            intentLabel = ContextIntentLabels.of(ContextIntent.NEW_TASK),
            contextBlock = null,
            reason = reason,
        )

    private fun rejected(instruction: String, message: String, reason: String): ContextRouteDecision =
        ContextRouteDecision(
            kind = ContextRouteKind.REJECTED,
            instruction = instruction,
            reason = reason,
            errorMessage = message,
        )

    private fun previousAppDecision(instruction: String): ContextRouteDecision {
        val state = freshState()
        val screen = runCatching { screenProvider() }.getOrNull()
        val previous = ContextScreenPolicy.previousAppPackage(state, screen)
        return if (previous != null) {
            ContextRouteDecision(
                kind = ContextRouteKind.PREVIOUS_APP,
                instruction = instruction,
                intentLabel = "返回上一个应用",
                previousPackage = previous,
                reason = "previous_app",
            )
        } else {
            rejected(instruction, "没有可返回的上一个应用", "no_previous_app")
        }
    }

    private fun continuationDecision(
        instruction: String,
        intent: ContextIntent,
        state: ContextState,
        reason: String,
    ): ContextRouteDecision {
        val block = ContextInjector.build(
            state = state,
            intent = intent,
            now = now(),
            currentEpoch = epoch(),
            currentScreen = runCatching { screenProvider() }.getOrNull(),
        ) ?: return newTask(instruction, "context_unavailable")
        return ContextRouteDecision(
            kind = ContextRouteKind.CONTINUATION,
            instruction = instruction,
            intent = intent,
            intentLabel = ContextIntentLabels.of(intent),
            contextBlock = block,
            continuedFromTaskId = state.taskId.takeIf { it.isNotBlank() },
            reason = reason,
        )
    }

    private fun evaluateIdle(text: String, sessionId: String? = null): ContextIdleResult {
        val trimmed = text.trim()
        // T0: exact standalone commands never read/inject context or call a classifier.
        if (StandaloneCommandPolicy.isStandalone(trimmed)) {
            return ContextIdleResult.Decided(newTask(trimmed, "standalone_command"))
        }
        // T1: system anchor "返回上一个软件" is resolved locally from the app stack.
        if (PreviousAppPolicy.matches(trimmed)) {
            return ContextIdleResult.Decided(previousAppDecision(trimmed))
        }
        val state = validContinuationState(sessionId)
            ?: return ContextIdleResult.Decided(newTask(trimmed, "no_context"))
        // T2: strong templates (zero model calls).
        val strongIntent = ContextIntentHeuristics.decide(trimmed)
            ?: return ContextIdleResult.NeedsClassifier(state)
        return ContextIdleResult.Decided(continuationDecision(trimmed, strongIntent, state, "heuristic"))
    }

    /** T0/T1/T2 only (no model call); ambiguous sentences become conservative NEW_TASK. */
    fun resolveIdleConservative(text: String, sessionId: String? = null): ContextRouteDecision {
        val trimmed = text.trim()
        return when (val result = evaluateIdle(trimmed, sessionId)) {
            is ContextIdleResult.Decided -> result.decision
            is ContextIdleResult.NeedsClassifier -> newTask(trimmed, "conservative_new")
        }
    }

    /** T0/T1/T2 synchronous check; T3 ambiguous sentences require [resolveIdle]. */
    fun resolveIdleSync(text: String, sessionId: String? = null): ContextIdleResult = evaluateIdle(text.trim(), sessionId)

    suspend fun resolveIdle(
        text: String,
        sessionId: String? = null,
        shouldContinue: () -> Boolean = { true },
    ): ContextRouteDecision {
        val trimmed = text.trim()
        return when (val result = evaluateIdle(trimmed, sessionId)) {
            is ContextIdleResult.Decided -> result.decision
            is ContextIdleResult.NeedsClassifier -> {
                if (!shouldContinue()) return newTask(trimmed, "revoked")
                val intent = runCatching {
                    classifier?.classify(trimmed, result.context) ?: ContextIntent.NEW_TASK
                }.getOrNull() ?: ContextIntent.NEW_TASK
                if (!shouldContinue()) return newTask(trimmed, "revoked")
                val current = validContinuationState(sessionId)
                if (current == null || current.taskId != result.context.taskId) {
                    return newTask(trimmed, "context_changed")
                }
                if (intent == ContextIntent.NEW_TASK) {
                    newTask(trimmed, if (classifier == null) "no_classifier" else "classifier_new")
                } else {
                    continuationDecision(trimmed, intent, current, "classifier")
                }
            }
        }
    }

    /**
     * T0/T1 preemption while a task is active. Returns null when the active classifier should decide.
     * T1 still requires a known previous package; otherwise the active task is left untouched.
     */
    fun activePreempt(text: String): ContextActivePreempt? {
        val trimmed = text.trim()
        if (StandaloneCommandPolicy.isActivePreemptable(trimmed)) {
            return ContextActivePreempt.Replace(reason = "standalone_command")
        }
        if (PreviousAppPolicy.matches(trimmed)) {
            val state = freshState()
            val screen = runCatching { screenProvider() }.getOrNull()
            val previous = ContextScreenPolicy.previousAppPackage(state, screen)
                ?: return ContextActivePreempt.Reject("没有可返回的上一个应用")
            return ContextActivePreempt.Replace(reason = "previous_app", previousPackage = previous)
        }
        return null
    }
}
