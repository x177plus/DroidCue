package dev.droidcue.app

import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.service.OverlayBarPlanner
import dev.droidcue.app.service.OverlayProgress
import dev.droidcue.app.service.OverlayTone
import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.workflow.ActiveRunState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayBarPlannerTest {
    @Test
    fun liveTakesPriorityAndUsesRealtimeEndButton() {
        val spec = OverlayBarPlanner.spec(liveActive = true, activeTask = true, activeRun = false)
        assertEquals("实时", spec?.label)
        assertEquals("结束", spec?.actionLabel)
        assertFalse(spec?.danger ?: true)
    }

    @Test
    fun activeTaskUsesCompactStopBar() {
        val spec = OverlayBarPlanner.spec(liveActive = false, activeTask = true, activeRun = false)
        assertEquals("操作中", spec?.label)
        assertEquals("终止", spec?.actionLabel)
        assertTrue(spec?.danger ?: false)
    }

    @Test
    fun activeWorkflowUsesCompactStopBar() {
        val spec = OverlayBarPlanner.spec(liveActive = false, activeTask = false, activeRun = true)
        assertEquals("操作中", spec?.label)
        assertEquals("终止", spec?.actionLabel)
    }

    @Test
    fun idleHasNoOverlayBar() {
        assertNull(OverlayBarPlanner.spec(liveActive = false, activeTask = false, activeRun = false))
    }

    @Test
    fun liveIdleHasNoProgressStrip() {
        val spec = OverlayBarPlanner.spec(liveActive = true, activeTask = false, activeRun = false)
        assertEquals("实时", spec?.label)
        assertEquals(OverlayProgress.None, spec?.progress)
        assertEquals(OverlayTone.Idle, spec?.tone)
    }

    @Test
    fun liveTaskWithZeroCompletedStepsShowsWorkingState() {
        val task = ActiveTaskState(
            id = "t0",
            instruction = "点击右上角的叉",
            source = TaskSource.VOICE,
            planCurrent = 0,
            planTotal = 1,
            progress = "计划执行 1/1：点击右上角的叉",
        )
        val spec = OverlayBarPlanner.spec(liveActive = true, activeTask = true, activeRun = false, task = task)
        assertEquals("执行", spec?.label)
        assertEquals(OverlayProgress.Indeterminate, spec?.progress)
    }

    @Test
    fun liveTaskShowsDeterminatePlanProgress() {
        val task = ActiveTaskState(
            id = "t1",
            instruction = "打开设置",
            source = TaskSource.VOICE,
            planCurrent = 2,
            planTotal = 5,
        )
        val spec = OverlayBarPlanner.spec(liveActive = true, activeTask = true, activeRun = false, task = task)
        assertEquals("2/5", spec?.label)
        assertEquals("结束", spec?.actionLabel)
        assertEquals(OverlayProgress.Determinate(2, 5), spec?.progress)
    }

    @Test
    fun liveTaskShowsIndeterminateAndThinkingToneForVisualFirstProgress() {
        listOf(
            "读取当前屏幕",
            "模型思考中 · 步骤 1/30",
            "模型思考中 · 步骤 2/30",
            "视觉定位：关闭",
            "视觉定位：右上角的叉",
        ).forEachIndexed { index, progress ->
            val task = ActiveTaskState(
                id = "t_think_$index",
                instruction = "把亮度调高",
                source = TaskSource.VOICE,
                progress = progress,
            )
            val spec = OverlayBarPlanner.spec(liveActive = true, activeTask = true, activeRun = false, task = task)
            assertEquals("progress=$progress label", "执行", spec?.label)
            assertEquals("progress=$progress progress", OverlayProgress.Indeterminate, spec?.progress)
            assertEquals("progress=$progress tone", OverlayTone.Thinking, spec?.tone)
        }

        val executing = ActiveTaskState(
            id = "t_exec",
            instruction = "把亮度调高",
            source = TaskSource.VOICE,
            progress = "已执行：点击「确定」",
        )
        val executingSpec = OverlayBarPlanner.spec(liveActive = true, activeTask = true, activeRun = false, task = executing)
        assertEquals("执行", executingSpec?.label)
        assertEquals(OverlayProgress.Indeterminate, executingSpec?.progress)
        assertEquals(OverlayTone.Executing, executingSpec?.tone)
    }

    @Test
    fun nonLiveTaskKeepsOperationLabelAndProgress() {
        val task = ActiveTaskState(
            id = "t4",
            instruction = "打开设置",
            source = TaskSource.APP,
            planCurrent = 1,
            planTotal = 3,
        )
        val spec = OverlayBarPlanner.spec(liveActive = false, activeTask = true, activeRun = false, task = task)
        assertEquals("操作中", spec?.label)
        assertEquals("终止", spec?.actionLabel)
        assertEquals(OverlayProgress.Determinate(1, 3), spec?.progress)
        assertEquals(OverlayTone.Executing, spec?.tone)
    }

    @Test
    fun pausedTaskShowsPausedLabelAndToneInLiveAndPlainBars() {
        val task = ActiveTaskState(
            id = "t_paused",
            instruction = "打开设置",
            source = TaskSource.VOICE,
            paused = true,
            progress = dev.droidcue.app.task.TaskEngine.PAUSED_PROGRESS,
        )
        val liveSpec = OverlayBarPlanner.spec(liveActive = true, activeTask = true, activeRun = false, task = task)
        assertEquals("已暂停", liveSpec?.label)
        assertEquals(OverlayTone.Paused, liveSpec?.tone)
        assertEquals("结束", liveSpec?.actionLabel)

        val plainSpec = OverlayBarPlanner.spec(liveActive = false, activeTask = true, activeRun = false, task = task)
        assertEquals("已暂停", plainSpec?.label)
        assertEquals(OverlayTone.Paused, plainSpec?.tone)
        assertEquals("终止", plainSpec?.actionLabel)
    }

    private fun runState(triggerType: String, name: String = "每日签到") = ActiveRunState(
        id = "r1",
        workflowId = "wf1",
        workflowName = name,
        workflowVersion = 1,
        triggerType = triggerType,
        manual = ManualRepeatSpec(),
    )

    @Test
    fun scheduledRunShowsAutoExecutingBarWithStopAction() {
        val spec = OverlayBarPlanner.spec(
            liveActive = false,
            activeTask = false,
            activeRun = true,
            run = runState("schedule"),
        )
        assertEquals("自动执行", spec?.label)
        assertEquals("终止", spec?.actionLabel)
        assertTrue(spec?.danger ?: false)
        assertEquals(OverlayTone.Executing, spec?.tone)
    }

    @Test
    fun manualRunKeepsGenericOperationLabel() {
        val spec = OverlayBarPlanner.spec(
            liveActive = false,
            activeTask = false,
            activeRun = true,
            run = runState("manual"),
        )
        assertEquals("操作中", spec?.label)
        assertEquals("终止", spec?.actionLabel)
        assertTrue(spec?.danger ?: false)
    }

    @Test
    fun activeRunWithoutRunStateKeepsLegacyLabel() {
        val spec = OverlayBarPlanner.spec(liveActive = false, activeTask = false, activeRun = true, run = null)
        assertEquals("操作中", spec?.label)
        assertEquals("终止", spec?.actionLabel)
    }

    @Test
    fun liveStillTakesPriorityOverScheduledRun() {
        val spec = OverlayBarPlanner.spec(
            liveActive = true,
            activeTask = false,
            activeRun = true,
            run = runState("schedule"),
        )
        assertEquals("实时", spec?.label)
        assertEquals("结束", spec?.actionLabel)
    }
}
