package dev.droidcue.app

import dev.droidcue.app.agent.formatStopMessage
import dev.droidcue.app.agent.isRetryableVisionMiss
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentStopMessageTest {
    @Test
    fun includesLastFailureInsteadOfBareLoopMessage() {
        val message = formatStopMessage(
            base = "检测到重复动作循环（tap），已停止以避免循环。",
            lastFailure = "点击「发送消息」失败：snapshot_stale：界面已变化，未执行动作。",
            actionSummary = "点击「发送消息」",
            postcheck = "",
        )
        assertTrue(message.contains("检测到重复动作循环（tap）"))
        assertTrue(message.contains("最近失败：点击「发送消息」失败：snapshot_stale"))
    }

    @Test
    fun repeatedSuccessLoopShowsLastActionAndPostcheck() {
        val message = formatStopMessage(
            base = "检测到重复动作循环（type → tap），已停止以避免循环。",
            lastFailure = null,
            actionSummary = "输入文本到「输入消息…」",
            postcheck = "执行后前台 com.x177plus.orbdrop · 指纹 abc",
        )
        assertTrue(message.contains("最近动作：输入文本到「输入消息…」"))
        assertTrue(message.contains("指纹 abc"))
    }

    @Test
    fun noDetailKeepsBaseMessage() {
        assertEquals(
            "连续 4 步动作失败，已停止以避免循环。",
            formatStopMessage("连续 4 步动作失败，已停止以避免循环。", null, "", ""),
        )
    }

    @Test
    fun visionMissBroaderPhrasesRetryAtHigherResolution() {
        assertTrue(isRetryableVisionMiss("没有看到右上角的叉"))
        assertTrue(isRetryableVisionMiss("截图太模糊，无法识别大叉"))
        assertTrue(isRetryableVisionMiss("未找到关闭按钮"))
        assertFalse(isRetryableVisionMiss("任务已完成"))
    }
}
