package dev.droidcue.app

import dev.droidcue.app.task.LiveInstructionIntent
import dev.droidcue.app.task.LiveIntentHeuristics
import dev.droidcue.app.task.parseLiveIntentAnswer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveIntentClassifierTest {
    @Test
    fun clearStandaloneCommandsAreNewTasksWithoutModelCall() {
        for (utterance in listOf("返回桌面", "打开设置", "打开电话", "右滑一页", "往左翻一页", "截屏")) {
            val decision = LiveIntentHeuristics.decide("打开 OrbDrop，给 D1159 发消息：你好", utterance)
            assertEquals("expected NEW for $utterance", LiveInstructionIntent.NEW_TASK, decision?.intent)
        }
    }

    @Test
    fun correctionsAndSupplementsAreAppendWithoutModelCall() {
        for (utterance in listOf("改成发给李四", "不是这个", "内容写明天见", "还有把声音调小一点", "等一下，先别发送")) {
            val decision = LiveIntentHeuristics.decide("打开 OrbDrop，给 D1159 发消息：你好", utterance)
            assertEquals("expected APPEND for $utterance", LiveInstructionIntent.CONTINUE_CURRENT, decision?.intent)
        }
    }

    @Test
    fun ambiguousSentencesFallBackToClassifier() {
        assertNull(LiveIntentHeuristics.decide("打开设置", "把亮度调到最高"))
        assertNull(LiveIntentHeuristics.decide("打开 OrbDrop，给 D1159 发消息：你好", "你好"))
    }

    @Test
    fun negatedCommandIsTreatedAsCorrection() {
        assertEquals(
            LiveInstructionIntent.CONTINUE_CURRENT,
            LiveIntentHeuristics.decide("打开设置", "不是打开设置，算了")?.intent,
        )
        assertNull(LiveIntentHeuristics.decide("打开设置", "打开刚才那个页面"))
    }

    @Test
    fun parserAcceptsJsonOrBareWords() {
        assertEquals(LiveInstructionIntent.NEW_TASK, parseLiveIntentAnswer("{\"decision\":\"new\"}"))
        assertEquals(LiveInstructionIntent.CONTINUE_CURRENT, parseLiveIntentAnswer("append"))
        assertEquals(LiveInstructionIntent.NEW_TASK, parseLiveIntentAnswer("NEW"))
        assertNull(parseLiveIntentAnswer("new or append"))
        assertNull(parseLiveIntentAnswer(""))
        assertNull(parseLiveIntentAnswer("不知道"))
    }
}
