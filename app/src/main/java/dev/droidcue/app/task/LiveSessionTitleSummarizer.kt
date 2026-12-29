package dev.droidcue.app.task

import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.LiveSessionRecord
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.liveSessionSourceLabel
import dev.droidcue.app.provider.ProviderFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Asynchronously upgrades a finished live session title with a text-only model summary.
 * The synchronous fallback title is already saved by LiveSessionTracker; any failure, timeout or
 * missing API key simply keeps that fallback.
 */
class LiveSessionTitleSummarizer(
    private val db: AppDatabase,
    private val settingsStore: SettingsStore,
    private val providerFactory: ProviderFactory,
    private val scope: CoroutineScope,
    private val isModelConfigured: () -> Boolean = { true },
    private val timeoutMs: Long = 8_000L,
) {
    fun schedule(session: LiveSessionRecord, tasks: List<TaskRecord>) {
        if (!isModelConfigured() || !shouldSummarize(tasks)) return
        val sessionId = session.id
        val prompt = buildUserPrompt(session, tasks)
        val fallbackTitle = session.title?.trim().orEmpty()
        scope.launch {
            val raw = runCatching {
                withTimeoutOrNull(timeoutMs) {
                    val provider = providerFactory.create(settingsStore.state.value)
                    provider.complete(SYSTEM, prompt, maxOutputTokens = 64)
                }
            }.getOrNull() ?: return@launch
            val title = sanitizeTitle(raw)
            if (title.isNotBlank() && title != fallbackTitle) {
                db.updateLiveSessionTitle(sessionId, title)
            }
        }
    }

    companion object {
        const val MAX_TITLE_CHARS = 16
        private const val MAX_TASKS = 20

        private val SYSTEM = """
你是 DroidCue 的记录标题生成器。请根据实时指令会话里的用户指令和实际动作，概括整个会话做了什么，生成一个简短、具体的中文标题。
要求：
- 不超过 12 个汉字；
- 使用动作短语，例如「打开设置并连接 WLAN」「桌面与通知栏操作」；
- 不要标点、引号、编号、解释或“标题：”前缀；
- 只输出标题文本。
""".trimIndent()

        fun shouldSummarize(tasks: List<TaskRecord>): Boolean = tasks
            .asSequence()
            .map { it.instruction.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(2)
            .count() >= 2

        fun buildUserPrompt(session: LiveSessionRecord, tasks: List<TaskRecord>): String = buildString {
            appendLine("实时指令会话（${liveSessionSourceLabel(session.source)}，共 ${tasks.size} 次指令）：")
            tasks.take(MAX_TASKS).forEachIndexed { index, task ->
                val instruction = task.instruction.trim().replace(Regex("\\s+"), " ").take(120)
                val actions = task.steps
                    .asSequence()
                    .mapNotNull {
                        it.actionSummary.trim()
                            .replace(Regex("\\s+"), " ")
                            .takeIf { action -> action.isNotEmpty() }
                    }
                    .distinct()
                    .take(4)
                    .joinToString("；")
                    .take(160)
                append(index + 1)
                append(". 指令：")
                append(instruction.ifBlank { "（无）" })
                if (actions.isNotEmpty()) {
                    append("；实际动作：")
                    append(actions)
                }
                appendLine()
            }
            appendLine("请只输出一个不超过 12 个汉字的标题。")
        }

        fun sanitizeTitle(raw: String): String {
            val line = raw.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?: return ""
            var title = line
                .removePrefix("**标题：")
                .removePrefix("**标题:**")
                .removePrefix("标题：")
                .removePrefix("标题:")
                .trimStart('-', '•', ' ')
            title = title.trim('*', '#', '`', '"', '\'', '“', '”', '‘', '’', ' ')
            title = title.trimEnd('。', '！', '!', '？', '?', '.', '，', ',', '；', ';', '：', ':', '、')
            title = title.trim('*', '#', '`', '"', '\'', '“', '”', '‘', '’', ' ')
            title = title.replace(Regex("\\s+"), " ").trim()
            return title.take(MAX_TITLE_CHARS).trim()
        }
    }
}
