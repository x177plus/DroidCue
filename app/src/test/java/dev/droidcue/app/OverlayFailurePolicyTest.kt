package dev.droidcue.app

import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.service.OverlayFailurePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayFailurePolicyTest {
    @Test
    fun loopDetectedHasShortActionableMessage() {
        val msg = OverlayFailurePolicy.message(
            status = TaskStatus.FAILED,
            errorCode = "loop_detected",
            error = null,
            summary = "检测到重复动作循环（tap），已停止以避免循环。；最近动作：点击「指尖捕鱼」（执行后前台 com.bbk.launcher2 · 指纹 0121999d7819）",
            cancelReason = null,
        )
        assertEquals("点击没有生效，已停止重试", msg)
    }

    @Test
    fun successHasNoFailureMessage() {
        assertEquals(
            "",
            OverlayFailurePolicy.message(TaskStatus.SUCCEEDED, null, null, "已返回桌面", null),
        )
    }

    @Test
    fun longGenericErrorIsShortened() {
        val msg = OverlayFailurePolicy.message(
            status = TaskStatus.FAILED,
            errorCode = "other_error",
            error = "目标元素「某个很长的按钮名字」不存在或已消失。请重新观察当前界面后再试；详细信息见记录页",
            summary = null,
            cancelReason = null,
        )
        assertTrue(msg.isNotBlank())
        assertTrue(msg.length <= 22)
        assertTrue(!msg.contains("详细信息"))
    }

    @Test
    fun cancelledReasonsAreHumanReadable() {
        assertEquals(
            "你已拒绝操作",
            OverlayFailurePolicy.message(TaskStatus.CANCELLED, null, null, "用户拒绝确认", "confirmation_rejected"),
        )
        assertEquals(
            "已通过 MCP 停止",
            OverlayFailurePolicy.message(TaskStatus.CANCELLED, null, null, null, "mcp_stop"),
        )
    }
}
