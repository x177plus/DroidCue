package dev.droidcue.app

import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.record.RecordedStepEvent
import dev.droidcue.app.record.RecordingController
import dev.droidcue.app.record.SegmentSink
import dev.droidcue.app.record.segmentTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingControllerTest {
    private class FakeSink : SegmentSink {
        val saved = mutableListOf<RecordedSegment>()
        override fun saveSegment(segment: RecordedSegment) {
            saved += segment
        }
    }

    private fun step(label: String = "点击「WLAN」") = WorkflowStep(
        type = "tap",
        label = label,
        packageName = "com.android.settings",
        target = Selector(text = "WLAN", bounds = "10,20,30,40"),
    )

    private fun event(
        taskId: String = "t_1",
        instruction: String = "打开设置",
        summary: String = "点击「WLAN」",
        workflowStep: WorkflowStep? = step(),
        tool: String = "tap",
        at: Long = 1_000L,
    ) = RecordedStepEvent(
        taskId = taskId,
        source = TaskSource.VOICE,
        instruction = instruction,
        tool = tool,
        argsJson = """{"tool":"tap"}""",
        summary = summary,
        targetSummary = "com.android.settings",
        packageName = "com.android.settings",
        workflowStep = workflowStep,
        at = at,
    )

    @Test
    fun collectsCrossTaskStepsAndSavesSegment() {
        val sink = FakeSink()
        var now = 1_000L
        val controller = RecordingController(
            sink = sink,
            clock = { now },
            idGenerator = { "seg_fixed" },
        )
        assertTrue(controller.start("phone"))
        assertEquals(1_000L, controller.state.value.startedAt)
        assertEquals("phone", controller.state.value.source)
        assertTrue(controller.state.value.active)

        controller.onStepEvent(event(taskId = "t_1", instruction = "打开设置", summary = "打开 设置", workflowStep = step("打开 设置"), at = 1_100L))
        controller.onStepEvent(event(taskId = "t_1", instruction = "打开设置", summary = "点击「WLAN」", at = 1_200L))
        controller.onStepEvent(event(taskId = "t_2", instruction = "把亮度调到最高", summary = "滚动页面 down", workflowStep = step("滚动"), at = 1_300L))
        assertEquals(3, controller.state.value.stepCount)

        now = 2_500L
        val segment = controller.stop()
        assertNotNull(segment)
        segment!!
        assertEquals("seg_fixed", segment.id)
        assertEquals("phone", segment.source)
        assertEquals("打开设置", segment.instruction)
        assertEquals("打开设置", segment.title)
        assertEquals(1_000L, segment.startedAt)
        assertEquals(2_500L, segment.endedAt)
        assertEquals(2_500L, segment.createdAt)
        assertEquals(listOf(1, 2, 3), segment.actions.map { it.seq })
        assertEquals(listOf("打开设置", "打开设置", "把亮度调到最高"), segment.actions.map { it.instruction })
        assertEquals(listOf(1_100L, 1_200L, 1_300L), segment.actions.map { it.at })
        assertEquals("点击「WLAN」", segment.actions[1].summary)
        assertEquals("com.android.settings", segment.actions[1].packageName)
        assertEquals("tap", segment.actions[1].tool)
        assertEquals(listOf(segment), sink.saved)
        assertFalse(controller.state.value.active)
        assertEquals(0, controller.state.value.stepCount)
    }

    @Test
    fun discardsEmptyRecording() {
        val sink = FakeSink()
        val controller = RecordingController(sink, clock = { 10L }, idGenerator = { "seg" })
        assertNull(controller.stop())
        assertTrue(controller.start("web"))
        // Steps without a convertible workflow step do not count.
        controller.onStepEvent(event(workflowStep = null, tool = "clear_text", summary = "清空"))
        controller.onStepEvent(event(workflowStep = null, tool = "wait_for", summary = "等待"))
        assertEquals(0, controller.state.value.stepCount)
        assertNull(controller.stop())
        assertTrue(sink.saved.isEmpty())
        assertFalse(controller.state.value.active)
    }

    @Test
    fun ignoresEventsWhenInactiveAndHandlesDoubleStartAndCancel() {
        val sink = FakeSink()
        val controller = RecordingController(sink, clock = { 50L }, idGenerator = { "seg" })
        controller.onStepEvent(event())
        assertFalse(controller.state.value.active)
        assertEquals(0, controller.state.value.stepCount)

        assertTrue(controller.start("phone"))
        assertFalse(controller.start("web"))
        controller.onStepEvent(event())
        assertEquals(1, controller.state.value.stepCount)
        assertEquals("phone", controller.state.value.source)

        controller.cancel()
        assertFalse(controller.state.value.active)
        assertEquals(0, controller.state.value.stepCount)
        assertNull(controller.stop())
        assertTrue(sink.saved.isEmpty())
    }

    @Test
    fun attachesActiveLiveSessionToRecordedSegment() {
        val sink = FakeSink()
        val controller = RecordingController(
            sink = sink,
            clock = { 100L },
            idGenerator = { "seg_live" },
            liveSessionIdProvider = { "live_session_1" },
        )
        assertTrue(controller.start("phone"))
        controller.onStepEvent(event())
        val segment = controller.stop()
        assertNotNull(segment)
        assertEquals("live_session_1", segment!!.sessionId)
        assertEquals("live_session_1", sink.saved.single().sessionId)
    }

    @Test
    fun titleUsesFirstInstructionPrefixAndFallback() {
        val long = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十"
        val step = step()
        val longActions = listOf(
            dev.droidcue.app.data.RecordedAction(seq = 1, instruction = "  $long  ", workflowStep = step),
        )
        assertEquals("一二三四五六七八九十一二三四五六七八九十一二三四", segmentTitle(longActions))

        val blankActions = listOf(
            dev.droidcue.app.data.RecordedAction(seq = 1, instruction = "   ", workflowStep = step),
        )
        assertEquals("实时指令片段", segmentTitle(blankActions))
        assertEquals("实时指令片段", segmentTitle(emptyList()))
    }
}
