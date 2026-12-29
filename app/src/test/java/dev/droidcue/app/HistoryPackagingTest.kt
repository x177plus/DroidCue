package dev.droidcue.app

import dev.droidcue.app.data.LiveSessionRecord
import dev.droidcue.app.data.RecordKind
import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.RunRecord
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.buildHistoryItems
import dev.droidcue.app.data.resolveHistoryRecordId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryPackagingTest {
    private fun step(seq: Int = 1, actor: String = "fast") = TaskStepData(
        seq = seq,
        actor = actor,
        actionJson = """{"tool":"tap"}""",
        actionSummary = "点击",
        result = "success",
        elapsedMs = 100,
    )

    private fun task(
        id: String,
        sessionId: String? = null,
        instruction: String = "打开设置",
        status: TaskStatus = TaskStatus.DONE_UNVERIFIED,
        handling: String = "fast",
        createdAt: Long = 1_000,
        steps: List<TaskStepData> = listOf(step()),
    ) = TaskRecord(
        id = id,
        source = if (sessionId != null) "voice" else "app",
        instruction = instruction,
        status = status,
        createdAt = createdAt,
        startedAt = createdAt,
        finishedAt = createdAt + 500,
        steps = steps,
        handling = handling,
        sessionId = sessionId,
    )

    private fun segment(
        id: String,
        sessionId: String? = null,
        createdAt: Long = 2_000,
        title: String = "录制片段",
    ) = RecordedSegment(
        id = id,
        title = title,
        source = "phone",
        startedAt = createdAt,
        endedAt = createdAt + 300,
        createdAt = createdAt,
        sessionId = sessionId,
    )

    @Test
    fun groupsLiveTasksAndRecordingsUnderOneRow() {
        val session = LiveSessionRecord(
            id = "live_1",
            source = "phone",
            status = TaskStatus.DONE_UNVERIFIED,
            startedAt = 1_000,
            endedAt = 9_000,
            createdAt = 1_000,
        )
        val t1 = task("t1", "live_1", instruction = "打开设置", handling = "fast", createdAt = 1_100)
        val t2 = task(
            id = "t2",
            sessionId = "live_1",
            instruction = "把亮度调到最高",
            status = TaskStatus.SUCCEEDED,
            handling = "ai",
            createdAt = 3_000,
            steps = listOf(step(1, "ai"), step(2, "ai")),
        )
        val s1 = segment("s1", "live_1", createdAt = 2_000, title = "第一段")
        val s2 = segment("s2", "live_1", createdAt = 4_000, title = "第二段")
        val standaloneTask = task("t3", null, instruction = "单次任务", createdAt = 5_000)
        val standaloneSegment = segment("s3", null, createdAt = 6_000)
        val run = RunRecord(
            id = "r1",
            workflowId = "wf1",
            workflowVersion = 1,
            workflowName = "我的流程",
            triggerType = "manual",
            status = TaskStatus.SUCCEEDED,
            startedAt = 7_000,
            totalElapsedMs = 700,
        )

        val items = buildHistoryItems(
            sessions = listOf(session),
            tasks = listOf(t1, t2, standaloneTask),
            runs = listOf(run),
            segments = listOf(s1, s2, standaloneSegment),
            now = 20_000,
        )

        assertEquals(4, items.size)
        assertEquals(setOf("live_1", "t3", "r1", "s3"), items.map { it.id }.toSet())

        val live = items.first { it.id == "live_1" }
        assertEquals(RecordKind.LIVE, live.kind)
        assertEquals("打开设置、把亮度调到最高", live.title)
        assertEquals("实时指令", live.sourceLabel)
        assertEquals(8_000L, live.elapsedMs)
        assertEquals("mixed", live.handling)
        assertEquals(listOf("t1", "t2"), live.childTasks.map { it.id })
        assertEquals(listOf("s1", "s2"), live.recordings.map { it.id })
        assertEquals(3, live.steps.size)
        assertEquals(2, live.recordings.size)

        assertEquals(RecordKind.TASK, items.first { it.id == "t3" }.kind)
        assertEquals(RecordKind.SEGMENT, items.first { it.id == "s3" }.kind)
        assertEquals(RecordKind.RUN, items.first { it.id == "r1" }.kind)
    }

    @Test
    fun liveWithoutRecordingsHasNoRecordingBadgeDataAndWebFallbackTitle() {
        val emptyWeb = LiveSessionRecord(
            id = "live_web",
            source = "web",
            status = TaskStatus.RUNNING,
            startedAt = 10_000,
            endedAt = null,
            createdAt = 10_000,
        )
        val items = buildHistoryItems(
            sessions = listOf(emptyWeb),
            tasks = emptyList(),
            runs = emptyList(),
            segments = emptyList(),
            now = 12_000,
        )
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals(RecordKind.LIVE, item.kind)
        assertEquals("网页实时指令", item.title)
        assertEquals("网页实时", item.sourceLabel)
        assertTrue(item.recordings.isEmpty())
        assertEquals(2_000L, item.elapsedMs)
        assertEquals("ai", item.handling)
    }

    @Test
    fun resolveHistoryRecordIdMapsChildTaskAndRecordingToPackedLiveRow() {
        val session = LiveSessionRecord(id = "live_1", source = "phone", startedAt = 1_000, endedAt = 2_000)
        val task = task("t1", "live_1", createdAt = 1_100)
        val segment = segment("s1", "live_1", createdAt = 1_500)
        val items = buildHistoryItems(listOf(session), listOf(task), emptyList(), listOf(segment))

        assertEquals("live_1", resolveHistoryRecordId(items, "live_1"))
        assertEquals("live_1", resolveHistoryRecordId(items, "t1"))
        assertEquals("live_1", resolveHistoryRecordId(items, "s1"))
        assertNull(resolveHistoryRecordId(items, "missing"))
    }

    @Test
    fun storedAiTitleOverridesProvisionalTitle() {
        val session = LiveSessionRecord(
            id = "live_ai",
            source = "phone",
            startedAt = 1_000,
            endedAt = 2_000,
            title = "整理桌面快捷方式",
        )
        val tasks = listOf(
            task("t1", "live_ai", instruction = "返回桌面", createdAt = 1_100),
            task("t2", "live_ai", instruction = "上滑一页", createdAt = 1_500),
        )
        val item = buildHistoryItems(listOf(session), tasks, emptyList(), emptyList()).single()
        assertEquals("整理桌面快捷方式", item.title)
    }

    @Test
    fun liveHandlingRecordWhenOnlyRecordingExists() {
        val session = LiveSessionRecord(id = "live_rec", source = "phone", startedAt = 1_000, endedAt = 2_000)
        val segment = segment("s1", "live_rec", createdAt = 1_200)
        val item = buildHistoryItems(listOf(session), emptyList(), emptyList(), listOf(segment)).single()
        assertEquals("record", item.handling)
        assertEquals(1, item.recordings.size)
    }
}
