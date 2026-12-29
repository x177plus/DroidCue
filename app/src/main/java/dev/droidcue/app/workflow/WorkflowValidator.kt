package dev.droidcue.app.workflow

import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.safety.ProtectedApps

object WorkflowValidator {
    val SUPPORTED_TYPES = setOf(
        "launch_app", "tap", "long_press", "type", "set_toggle",
        "scroll", "swipe", "press_key", "wait_for", "repeat",
    )

    fun validate(workflow: WorkflowDefinition): List<String> = validateSteps(workflow.steps, topLevel = true)

    fun validateSteps(steps: List<WorkflowStep>, topLevel: Boolean): List<String> {
        val errors = mutableListOf<String>()
        if (topLevel && steps.isEmpty()) errors += "流程至少需要 1 个步骤"
        steps.forEachIndexed { index, step ->
            val where = if (topLevel) "第 ${index + 1} 步" else "子步骤 ${index + 1}"
            if (step.type !in SUPPORTED_TYPES) {
                errors += "$where 使用了不支持的步骤类型：${step.type}"
            }
            if (ProtectedApps.isHardProtected(step.packageName)) {
                errors += "$where 指向硬保护名单 App（微信 com.tencent.mm），禁止保存"
            }
            val serialized = step.target?.display.orEmpty() + " " + step.url.orEmpty() + " " + (step.text.orEmpty())
            if (serialized.contains("com.tencent.mm", ignoreCase = true) ||
                serialized.contains("weixin://", ignoreCase = true) ||
                serialized.contains("wechat://", ignoreCase = true)
            ) {
                errors += "$where 涉及微信/weixin 链接，硬保护名单禁止保存"
            }
            if (step.timeoutMs !in 100..60_000) errors += "$where 超时需在 0.1–60 秒之间"
            if (step.retry !in 0..5) errors += "$where 重试次数需在 0–5 之间"
            if (step.isRepeat) {
                val repeat = step.repeat
                if (repeat == null) {
                    errors += "$where 是重复块但缺少重复设置"
                } else {
                    if (repeat.mode !in setOf("count", "until")) errors += "$where 重复模式只能是固定次数或直到特征出现"
                    if (repeat.mode == "count" && repeat.count !in 1..50) errors += "$where 固定次数需在 1–50 之间"
                    if (repeat.mode == "until" && (repeat.until == null || (repeat.until.text.isNullOrBlank() && (repeat.until.selector == null || repeat.until.selector.isEmpty)))) {
                        errors += "$where 「直到特征出现」必须设置特征文本或选择器"
                    }
                    if (repeat.maxIterations !in 1..50) errors += "$where 最多尝试次数需在 1–50 之间"
                    if (repeat.timeoutMs !in 500..300_000) errors += "$where 重复超时需在 0.5–300 秒之间"
                    if (repeat.intervalMs !in 100..10_000) errors += "$where 重复间隔需在 100–10000ms 之间"
                }
                if (step.steps.isEmpty()) errors += "$where 重复块内至少需要 1 个步骤"
                if (step.steps.any { it.isRepeat }) errors += "$where 不允许嵌套重复块"
                errors += validateSteps(step.steps, topLevel = false)
            } else {
                when (step.type) {
                    "launch_app" -> if (step.packageName.isNullOrBlank()) errors += "$where 打开应用缺少包名"
                    "tap", "long_press", "type", "set_toggle" -> {
                        val target = step.target
                        if (target == null || target.isEmpty) {
                            errors += "$where 缺少目标选择器"
                        } else if (target.isWeak && parseBounds(target.bounds) == null) {
                            errors += "$where 仅坐标目标需要合法的 bounds（left,top,right,bottom）"
                        }
                        if (step.type == "type" && step.text.isNullOrBlank()) {
                            errors += "$where 缺少要输入的文本（不能为空白；清空请添加清空动作）"
                        }
                    }
                    "scroll", "swipe" -> if (step.direction !in setOf("up", "down", "back", "forward")) errors += "$where 方向需为 up 或 down"
                    "press_key" -> if (step.key !in setOf("back", "home", "recents", "notifications")) errors += "$where 按键需为 back/home/recents/notifications"
                    "wait_for" -> if (step.expect == null && step.precondition == null) errors += "$where 等待步骤需要设置特征"
                }
            }
        }
        return errors
    }

    fun stepTargetText(step: WorkflowStep): String = when (step.type) {
        "tap", "long_press", "set_toggle" ->
            dev.droidcue.app.safety.RiskTextPolicy.join(step.target?.text, step.target?.contentDescription)
        "type" -> step.target?.text.orEmpty()
        "launch_app" -> step.packageName.orEmpty()
        "wait_for" -> (step.expect ?: step.precondition)?.text.orEmpty()
        else -> step.label
    }

    fun selectorForStep(step: WorkflowStep): Selector? = step.target
}
