package dev.droidcue.app.service

import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.workflow.ActiveRunState

sealed interface OverlayProgress {
    data object None : OverlayProgress
    data object Indeterminate : OverlayProgress
    data class Determinate(val current: Int, val total: Int) : OverlayProgress
}

/** State color for the overlay orbit/edge strip; motion + the label remain the primary cues. */
enum class OverlayTone(val color: Int) {
    Idle(0xFF9FB2AA.toInt()),
    Thinking(0xFF4E9BFF.toInt()),
    Executing(0xFFE4532B.toInt()),
    Paused(0xFFE8A33D.toInt()),
    Success(0xFF34C77B.toInt()),
    Failed(0xFFE5484D.toInt()),
}

internal data class OverlayBarSpec(
    val label: String,
    val actionLabel: String,
    val danger: Boolean,
    val progress: OverlayProgress = OverlayProgress.None,
    val tone: OverlayTone = OverlayTone.Executing,
)

/**
 * Compact single-line overlay content:
 * - live instruction session active and idle: "实时" + "结束"
 * - live instruction session active while a task runs: short task state ("理解" / "执行" / "2/5") + "结束"
 * - scheduled workflow running without live: "自动执行" + "终止"
 * - other task/workflow running without live: "操作中" + "终止"
 * - idle: no bar
 */
internal object OverlayBarPlanner {
    fun spec(
        liveActive: Boolean,
        activeTask: Boolean,
        activeRun: Boolean,
        task: ActiveTaskState? = null,
        run: ActiveRunState? = null,
    ): OverlayBarSpec? {
        val progress = if (activeTask && task != null) taskProgress(task) else OverlayProgress.None
        return when {
            liveActive -> {
                val label = if (activeTask && task != null) taskLabel(task) else "实时"
                OverlayBarSpec(
                    label = label,
                    actionLabel = "结束",
                    danger = false,
                    progress = progress,
                    tone = task?.takeIf { activeTask }?.let { taskTone(it) } ?: OverlayTone.Idle,
                )
            }
            activeTask || activeRun -> {
                val scheduledRun = activeRun && run?.triggerType == "schedule"
                val taskPaused = activeTask && task?.paused == true
                OverlayBarSpec(
                    label = when {
                        taskPaused -> "已暂停"
                        scheduledRun -> "自动执行"
                        else -> "操作中"
                    },
                    actionLabel = "终止",
                    danger = true,
                    progress = progress,
                    tone = when {
                        taskPaused -> OverlayTone.Paused
                        scheduledRun -> OverlayTone.Executing
                        else -> task?.takeIf { activeTask }?.let { taskTone(it) } ?: OverlayTone.Executing
                    },
                )
            }
            else -> null
        }
    }

    private fun taskLabel(task: ActiveTaskState): String {
        if (task.paused) return "已暂停"
        val current = task.planCurrent
        val total = task.planTotal
        if (current != null && total != null && total > 0 && current > 0) {
            return "${current.coerceIn(0, total)}/$total"
        }
        return "执行"
    }

    private fun taskTone(task: ActiveTaskState): OverlayTone = when {
        task.paused -> OverlayTone.Paused
        isThinkingProgress(task.progress) -> OverlayTone.Thinking
        else -> OverlayTone.Executing
    }

    /** Visual-first agent progress texts emitted while a model/vision call is in flight. */
    private fun isThinkingProgress(progress: String): Boolean =
        progress.contains("模型思考中") ||
            progress.contains("视觉定位") ||
            progress.contains("读取当前屏幕")

    private fun taskProgress(task: ActiveTaskState): OverlayProgress {
        val current = task.planCurrent
        val total = task.planTotal
        return if (current != null && total != null && total > 0 && current > 0) {
            OverlayProgress.Determinate(current.coerceIn(0, total), total)
        } else {
            OverlayProgress.Indeterminate
        }
    }
}
