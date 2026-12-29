package dev.droidcue.app.workflow

import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.data.newId
import dev.droidcue.app.provider.ModelException
import dev.droidcue.app.provider.ProviderFactory

class WorkflowDraftGenerator(
    private val settingsStore: SettingsStore,
    private val providerFactory: ProviderFactory,
) {
    suspend fun generate(statement: String): WorkflowDefinition {
        val trimmed = statement.trim()
        if (trimmed.isBlank()) throw ModelException("请先输入自动化执行语句")
        val provider = providerFactory.create(settingsStore.state.value)
        val system = """
你是 DroidCue 自动化流程生成器。把用户的自然语言自动化语句转换成一个 JSON Workflow 草案。
只输出一个 JSON 对象，不要输出 Markdown 或解释。

JSON 字段：
{
  "name": "流程名",
  "trigger": {"type":"schedule|none","kind":"once|daily|workdays|interval","time":"HH:mm 或 null","atMillis":null,"intervalMinutes":null},
  "steps": [ ... ]
}

允许的步骤 type（不要使用其他类型，不要使用 ai_goal）：
- launch_app: {"type":"launch_app","packageName":"包名","timeoutMs":5000}
- tap: {"type":"tap","target":{"text":"可见文本","resourceId":null,"contentDescription":null,"bounds":null},"label":"点击…"}
- long_press: {"type":"long_press","target":{...}}
- type: {"type":"type","target":{...},"text":"输入内容"}
- set_toggle: {"type":"set_toggle","target":{...},"value":true}
- wait_for: {"type":"wait_for","expect":{"type":"visible_text","text":"出现的文本"}}
- scroll: {"type":"scroll","direction":"down"}
- press_key: {"type":"press_key","key":"back|home|recents|notifications"}
- repeat: {"type":"repeat","repeat":{"mode":"count|until","count":2,"until":{"type":"visible_text","text":"特征文本"},"maxIterations":10,"timeoutMs":30000,"intervalMs":500},"steps":[...连续子步骤...]}

规则：
1. 每个普通步骤可带 timeoutMs（100-60000）、retry（0-5）、precondition/expect（{"type":"visible_text","text":"…"} 或 {"type":"checked","selector":{"text":"…"}}）。
2. 涉及“重复/直到出现/循环”的连续步骤使用 repeat 包裹；不要嵌套 repeat。
3. 禁止任何涉及微信 com.tencent.mm 或 weixin:// 的步骤。
4. 不要臆造不存在的包名；常见包名：设置 com.android.settings、时钟 com.android.deskclock、短信 com.android.mms。
5. 只生成草案：不要生成高风险授权、不要开启锁屏执行。
""".trimIndent()
        val raw = provider.complete(system, "自动化语句：$trimmed", maxOutputTokens = 1024)
        val cleaned = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val parsed = runCatching { AppJson.decodeFromString<WorkflowDefinition>(cleaned) }
            .getOrElse { throw ModelException("模型返回的自动化草案不是有效 JSON：${it.message?.take(120)}") }
        val now = System.currentTimeMillis()
        val sanitized = parsed.copy(
            id = newId("wf"),
            name = parsed.name.ifBlank { "新自动化" }.take(40),
            version = 1,
            source = "statement",
            enabled = false,
            draft = true,
            trigger = parsed.trigger.copy(type = parsed.trigger.type.takeIf { it == "schedule" } ?: "none"),
            policy = WorkflowPolicy(
                allowLockedRun = false,
                restoreLockState = true,
                aiFallback = false,
                sendGranted = false,
                deleteGranted = false,
                moneyGranted = false,
                securityGranted = false,
                changeGranted = false,
            ),
            steps = ensureIds(parsed.steps),
            createdAt = now,
            updatedAt = now,
        )
        val errors = WorkflowValidator.validate(sanitized)
        if (errors.isNotEmpty()) {
            throw ModelException("生成的草案未通过校验：${errors.joinToString("；")}")
        }
        return sanitized
    }

    private fun ensureIds(steps: List<WorkflowStep>): List<WorkflowStep> = steps.map { step ->
        step.copy(
            id = step.id.ifBlank { newId("s") },
            steps = ensureIds(step.steps),
        )
    }
}
