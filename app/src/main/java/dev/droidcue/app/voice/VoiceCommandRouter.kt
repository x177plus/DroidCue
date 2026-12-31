package dev.droidcue.app.voice

/**
 * Task-control phrases shared by phone live voice, typed overlay input and web live text.
 *
 * - [ControlCommand.CANCEL]: long explicit stop phrases ("终止操作/停止任务/取消任务"...), fired
 *   even on partial results. Standalone "取消" is intentionally NOT a cancel phrase: it usually
 *   means clicking the on-screen Cancel button.
 * - [ControlCommand.PAUSE]: short final utterances ("停下/停/停止/停一下/暂停/等一下/先别动/慢着").
 *   They pause the active task at a safe boundary instead of cancelling, appending or starting a
 *   new task.
 * - [ControlCommand.RESUME]: pure resume words ("继续/接着来/好了/恢复"...). While a task is paused
 *   they resume the same task; in any other state they fall through to the existing append /
 *   context-CONTINUE routing, so the caller decides based on the paused state.
 */
object VoiceCommandRouter {
    enum class ControlCommand { NONE, CANCEL, PAUSE, RESUME }

    private val CANCEL_PHRASES = listOf(
        "终止操作", "停止操作", "停止任务", "取消任务", "取消当前任务", "取消操作", "不要做了", "别做了", "结束任务",
    )
    private val PAUSE_PHRASES = setOf(
        "停", "停下", "停下来", "停止", "停一下", "停一停", "先停一下", "停止一下", "停下一下",
        "暂停", "暂停一下", "暂停任务", "暂停操作",
        "暂停当前任务", "先暂停", "先暂停一下", "等一下", "等下", "等一等", "等等",
        "先别", "先别动", "别动", "慢着",
    )
    private val RESUME_PHRASES = setOf(
        "继续", "继续吧", "继续来", "继续做", "继续执行", "继续干", "继续弄", "继续操作", "继续任务",
        "继续当前任务", "继续刚才", "继续刚才的", "继续上一个",
        "接着", "接着吧", "接着来", "接着做", "接着干", "接着执行", "接着操作", "接着上一个", "接着当前任务",
        "好了", "好啦", "恢复", "恢复吧", "恢复一下", "恢复任务", "恢复执行", "恢复刚才", "恢复刚才的",
    )

    fun normalize(text: String): String =
        text.lowercase().replace(Regex("[\\s，。！？、,.!?~～\"'“”‘’]"), "")

    /** Strips polite lead-ins/trailing particles and punctuation for exact short commands. */
    private fun normalizeCommand(text: String): String {
        var normalized = normalize(text).replace(Regex("[：:]"), "")
        normalized = normalized.replace(Regex("^(?:(?:请帮我|帮我|麻烦你|麻烦|帮忙|请))+"), "")
        return normalized.replace(Regex("[吧呀啊]+$"), "")
    }

    /** Long explicit stop phrases only (safe on partial results). */
    fun matchCancel(text: String, isFinal: Boolean = true): Boolean {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return false
        return CANCEL_PHRASES.any { normalized.contains(it) }
    }

    /** Short pause commands (final results only, exact after polite particles are stripped). */
    fun matchPause(text: String, isFinal: Boolean): Boolean {
        if (!isFinal) return false
        val command = normalizeCommand(text)
        return command.isNotEmpty() && command in PAUSE_PHRASES
    }

    /** Pure resume words (final results only). Caller only resumes when the task is paused. */
    fun matchResume(text: String, isFinal: Boolean): Boolean {
        if (!isFinal) return false
        val command = normalizeCommand(text)
        return command.isNotEmpty() && command in RESUME_PHRASES
    }

    /** Single classification in priority order: cancel -> pause -> resume -> none. */
    fun classify(text: String, isFinal: Boolean = true): ControlCommand = when {
        matchCancel(text, isFinal) -> ControlCommand.CANCEL
        matchPause(text, isFinal) -> ControlCommand.PAUSE
        matchResume(text, isFinal) -> ControlCommand.RESUME
        else -> ControlCommand.NONE
    }
}
