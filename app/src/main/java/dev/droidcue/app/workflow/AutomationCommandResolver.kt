package dev.droidcue.app.workflow

import dev.droidcue.app.data.WorkflowDefinition
import java.util.Locale

sealed interface AutomationResolution {
    data class Run(val workflow: WorkflowDefinition, val matchedName: String) : AutomationResolution
    data class Error(val message: String) : AutomationResolution
    data object None : AutomationResolution
}

/**
 * Resolves "execute automation A" instructions locally, before any model/UI automation.
 *
 * Order is intentional and matches how people speak:
 * 1. Find an existing automation name anywhere in the instruction.
 * 2. Inspect the surrounding words; only explicit execution phrasing counts as a run command.
 *
 * This keeps "打开 A" / "点击 A 看详情" on the normal path (the user may want to inspect A),
 * while "执行 A" / "运行自动化中的 A 任务" starts the saved workflow with zero model latency.
 */
object AutomationCommandResolver {
    const val MAX_NAME_LENGTH = 40

    private val WHITESPACE = Regex("\\s+")
    private val ASCII_TOKEN = Regex("(?<![a-z0-9])(?:run|execute|launch)(?![a-z0-9])")
    private val EXEC_VERBS = listOf("执行", "运行", "跑", "启动", "调用", "触发", "开始", "播放")

    // Longest-first replacement avoids leaving fragments such as "我的" -> "我".
    private val STRIPPABLE = (
        EXEC_VERBS +
            listOf(
                "这个自动化", "那个自动化", "我的自动化",
                "自动化", "工作流", "流程", "任务",
                "这个", "那个", "我的", "名为", "叫做", "名叫", "名称是",
                "里面", "里的", "中的", "请帮我", "帮我", "帮忙", "麻烦", "请你",
                "给我", "把", "一下", "一遍", "一次", "现在", "立刻", "马上",
                "这", "那", "里", "中", "的", "请", "下", "吧", "啊", "呀", "了", "是", "叫",
                "run", "execute", "launch",
            )
        ).sortedByDescending { it.length }

    fun normalizeName(name: String): String =
        name.trim().lowercase(Locale.ROOT).replace(WHITESPACE, " ")

    fun validateName(
        name: String,
        existing: List<WorkflowDefinition>,
        editingId: String? = null,
    ): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "流程名称不能为空"
        if (trimmed.length > MAX_NAME_LENGTH) return "流程名称最多 $MAX_NAME_LENGTH 个字符"
        if (trimmed.none { it.isLetterOrDigit() }) return "流程名称需包含文字或数字"
        val normalized = normalizeName(trimmed)
        if (existing.any { it.id != editingId && normalizeName(it.name) == normalized }) {
            return "已有同名流程「$trimmed」，请换一个名称"
        }
        return null
    }

    fun resolve(instruction: String, workflows: List<WorkflowDefinition>): AutomationResolution {
        val text = normalizeName(instruction)
        if (text.isEmpty()) return AutomationResolution.None
        val groups = workflows
            .filter { it.name.isNotBlank() }
            .groupBy { normalizeName(it.name) }
            .filterKeys { it.isNotEmpty() }
        if (groups.isEmpty()) return AutomationResolution.None

        val candidates = groups.mapNotNull { (normalizedName, defs) ->
            val index = findOccurrence(text, normalizedName) ?: return@mapNotNull null
            Candidate(normalizedName, defs, index)
        }.sortedWith(compareByDescending<Candidate> { it.normalized.length }.thenBy { it.index })
        if (candidates.isEmpty()) return AutomationResolution.None

        // Longest matching name wins; surrounding words must be a pure "run this automation" phrase.
        val chosen = candidates.firstOrNull { isDirectExecution(text, it.normalized, it.index) }
            ?: return AutomationResolution.None
        if (chosen.workflows.size > 1) {
            return AutomationResolution.Error("有多个同名自动化「${chosen.workflows.first().name}」，请先改名后再调用")
        }
        val workflow = chosen.workflows.first()
        if (workflow.draft) {
            return AutomationResolution.Error("自动化「${workflow.name}」还是草案，请先到自动化详情保存后再调用")
        }
        return AutomationResolution.Run(workflow, workflow.name)
    }

    private data class Candidate(
        val normalized: String,
        val workflows: List<WorkflowDefinition>,
        val index: Int,
    )

    private fun isDirectExecution(text: String, normalizedName: String, index: Int): Boolean {
        val withoutName = text.removeRange(index, index + normalizedName.length)
        val hasExecutionVerb = EXEC_VERBS.any { withoutName.contains(it) } || ASCII_TOKEN.containsMatchIn(withoutName)
        if (!hasExecutionVerb) return false
        var residual = withoutName
        do {
            val before = residual
            for (token in STRIPPABLE) {
                if (token.isNotEmpty() && residual.contains(token)) residual = residual.replace(token, "")
            }
        } while (residual != before)
        return residual.none { it.isLetterOrDigit() }
    }

    private fun findOccurrence(text: String, needle: String): Int? {
        if (needle.isEmpty()) return null
        val hasAscii = needle.any { isAsciiWordChar(it) }
        var from = 0
        while (true) {
            val index = text.indexOf(needle, from)
            if (index < 0) return null
            if (!hasAscii) return index
            val before = text.getOrNull(index - 1)
            val after = text.getOrNull(index + needle.length)
            val beforeOk = before == null || !isAsciiWordChar(before)
            val afterOk = after == null || !isAsciiWordChar(after)
            if (beforeOk && afterOk) return index
            from = index + 1
        }
    }

    private fun isAsciiWordChar(c: Char): Boolean =
        c in 'a'..'z' || c in '0'..'9'
}
