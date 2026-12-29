package dev.droidcue.app.service

import dev.droidcue.app.task.ConfirmationPhraseRouter

/**
 * Keeps the overlay transcript tied to the current command:
 * - live partial speech is shown while listening;
 * - the finalized command stays visible only while its task/workflow is running;
 * - when idle again the previous command is cleared (history lives in 记录).
 */
internal object OverlayTranscriptPolicy {
    fun transcript(
        phoneLive: Boolean,
        webLiveActive: Boolean,
        taskActive: Boolean,
        runActive: Boolean,
        phonePartial: String,
        phoneLast: String?,
        webPartial: String,
        webLast: String?,
        realtimeLive: Boolean = false,
        realtimeText: String = "",
    ): String {
        val active = taskActive || runActive
        return when {
            phoneLive -> phonePartial.ifBlank { if (active) commandLine(phoneLast) else "" }
            webLiveActive -> webPartial.ifBlank { if (active) commandLine(webLast) else "" }
            realtimeLive -> realtimeText.trim()
            else -> ""
        }
    }

    /**
     * Final overlay transcript: live speech keeps its existing strategy; when no live session is
     * active and a scheduled workflow is running automatically, show the workflow name line.
     */
    fun displayTranscript(
        liveActive: Boolean,
        baseTranscript: String,
        runActive: Boolean,
        runTriggerType: String?,
        runWorkflowName: String?,
    ): String {
        if (liveActive) return baseTranscript
        if (runActive && runTriggerType == "schedule") return scheduledRunLine(runWorkflowName)
        return baseTranscript
    }

    fun scheduledRunLine(workflowName: String?): String {
        val name = workflowName?.trim()?.takeIf { it.isNotEmpty() } ?: "未命名流程"
        return "流程「$name」正在自动执行"
    }

    /** Confirmation answers ("允许"/"拒绝") are never commands and must not linger on the overlay bar. */
    private fun commandLine(last: String?): String {
        val text = last?.trim().orEmpty()
        if (text.isEmpty()) return ""
        return if (ConfirmationPhraseRouter.match(text) != null) "" else text
    }
}
