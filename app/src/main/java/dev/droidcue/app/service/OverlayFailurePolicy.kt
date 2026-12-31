package dev.droidcue.app.service

import dev.droidcue.app.data.TaskStatus

/**
 * Short, human-readable failure reason shown in the floating overlay after a task/run ends.
 * The full error remains in task history; the overlay only needs one understandable line.
 */
object OverlayFailurePolicy {
    fun message(
        status: TaskStatus,
        errorCode: String?,
        error: String?,
        summary: String?,
        cancelReason: String?,
    ): String {
        if (status == TaskStatus.SUCCEEDED || status == TaskStatus.DONE_UNVERIFIED) return ""
        val code = errorCode.orEmpty().trim().lowercase()
        val cancel = cancelReason.orEmpty().trim().lowercase()
        val detail = summary?.trim().orEmpty().ifBlank { error?.trim().orEmpty() }
        if (code == "confirmation_rejected" || cancel == "confirmation_rejected") return "你已拒绝操作"
        if (code == "confirmation_timeout" || cancel == "confirmation_timeout") return "等待确认超时"
        if (code == "loop_detected") {
            return if (detail.contains("点击")) "点击没有生效，已停止重试" else "操作没有生效，已停止重试"
        }
        if (code == "no_accessibility") return "无障碍服务未连接"
        if (code == "timeout") return "任务超时"
        if (code == "route_budget_exhausted") return "多条路线都未成功"
        if (code == "protected_app" || code == "sensitive_app") return "该应用不允许自动操作"
        if (code == "system_dialog") return "需要你手动处理系统弹窗"
        if (code == "password") return "需要你手动完成密码步骤"
        if (status == TaskStatus.CANCELLED && cancel.isNotBlank()) {
            return when (cancel) {
                "returned_to_app" -> "已因返回 DroidCue 停止"
                "mcp_stop" -> "已通过 MCP 停止"
                else -> "已停止"
            }
        }
        if (code == "perception_error" || code == "snapshot_stale" || code == "screen_scan_incomplete") {
            return if (detail.contains("变化") || detail.contains("过期") || detail.contains("连续")) {
                "界面变化太快，未完成"
            } else {
                simplify(detail).ifBlank { "未能读取当前界面" }
            }
        }
        return simplify(detail).ifBlank { if (status == TaskStatus.CANCELLED) "已停止" else "执行失败" }
    }

    private fun simplify(raw: String): String {
        var text = raw.replace('\n', ' ').replace('\r', ' ').trim()
        text = text.substringBefore("；最近动作").substringBefore("; 最近动作")
        val cut = text.indexOfFirst { it in "。；;：:" }
        if (cut > 0) text = text.substring(0, cut)
        return text.trim().take(22)
    }
}
