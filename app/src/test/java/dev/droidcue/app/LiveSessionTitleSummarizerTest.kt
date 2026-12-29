package dev.droidcue.app

import dev.droidcue.app.data.LiveSessionRecord
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.task.LiveSessionTitleSummarizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSessionTitleSummarizerTest {
    private fun task(instruction: String, action: String = "点击") = TaskRecord(
        id = "t_$instruction",
        source = "web",
        instruction = instruction,
        startedAt = 1_000,
        finishedAt = 2_000,
        steps = listOf(TaskStepData(seq = 1, actionSummary = action)),
    )

    @Test
    fun summarizesOnlyWhenThereAreAtLeastTwoDistinctInstructions() {
        assertFalse(LiveSessionTitleSummarizer.shouldSummarize(emptyList()))
        assertFalse(LiveSessionTitleSummarizer.shouldSummarize(listOf(task("返回桌面"))))
        assertFalse(LiveSessionTitleSummarizer.shouldSummarize(listOf(task("返回桌面"), task(" 返回桌面 "))))
        assertTrue(LiveSessionTitleSummarizer.shouldSummarize(listOf(task("返回桌面"), task("上滑一页"))))
    }

    @Test
    fun buildUserPromptIncludesInstructionsAndActualActions() {
        val session = LiveSessionRecord(id = "live_1", source = "web", startedAt = 1_000)
        val prompt = LiveSessionTitleSummarizer.buildUserPrompt(
            session,
            listOf(
                task("返回桌面", "按下按键 home"),
                task("打开设置", "已打开设置"),
            ),
        )
        assertTrue(prompt.contains("网页实时"))
        assertTrue(prompt.contains("共 2 次指令"))
        assertTrue(prompt.contains("1. 指令：返回桌面；实际动作：按下按键 home"))
        assertTrue(prompt.contains("2. 指令：打开设置；实际动作：已打开设置"))
    }

    @Test
    fun sanitizeTitleStripsPrefixQuotesPunctuationAndNewlines() {
        assertEquals("打开设置并连接WLAN", LiveSessionTitleSummarizer.sanitizeTitle("标题：打开设置并连接WLAN。\n解释"))
        assertEquals("整理桌面快捷方式", LiveSessionTitleSummarizer.sanitizeTitle("**\"整理桌面快捷方式\"**"))
        assertEquals("桌面与通知栏操作", LiveSessionTitleSummarizer.sanitizeTitle("- “桌面与通知栏操作”！"))
        assertEquals("", LiveSessionTitleSummarizer.sanitizeTitle("   \n  "))
        val long = "一二三四五六七八九十一二三四五六七八九十"
        assertEquals(16, LiveSessionTitleSummarizer.sanitizeTitle(long).length)
    }
}
