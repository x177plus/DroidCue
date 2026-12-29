package dev.droidcue.app

import dev.droidcue.app.service.OverlayTranscriptPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayTranscriptPolicyTest {
    @Test
    fun previousCommandIsClearedAfterTaskFinishes() {
        assertEquals(
            "",
            OverlayTranscriptPolicy.transcript(
                phoneLive = true,
                webLiveActive = false,
                taskActive = false,
                runActive = false,
                phonePartial = "",
                phoneLast = "返回桌面",
                webPartial = "",
                webLast = null,
            ),
        )
        assertEquals(
            "返回桌面",
            OverlayTranscriptPolicy.transcript(
                phoneLive = true,
                webLiveActive = false,
                taskActive = true,
                runActive = false,
                phonePartial = "",
                phoneLast = "返回桌面",
                webPartial = "",
                webLast = null,
            ),
        )
    }

    @Test
    fun newPartialSpeechStillShowsWhileLiveIsIdle() {
        assertEquals(
            "上滑一页",
            OverlayTranscriptPolicy.transcript(
                phoneLive = true,
                webLiveActive = false,
                taskActive = false,
                runActive = false,
                phonePartial = "上滑一页",
                phoneLast = "返回桌面",
                webPartial = "",
                webLast = null,
            ),
        )
    }

    @Test
    fun confirmationAnswerDoesNotLingerWhileTaskIsActive() {
        assertEquals(
            "",
            OverlayTranscriptPolicy.transcript(
                phoneLive = true,
                webLiveActive = false,
                taskActive = true,
                runActive = false,
                phonePartial = "",
                phoneLast = "允许",
                webPartial = "",
                webLast = null,
            ),
        )
        assertEquals(
            "",
            OverlayTranscriptPolicy.transcript(
                phoneLive = false,
                webLiveActive = true,
                taskActive = true,
                runActive = false,
                phonePartial = "",
                phoneLast = null,
                webPartial = "",
                webLast = "拒绝",
            ),
        )
        assertEquals(
            "打开颜色反转",
            OverlayTranscriptPolicy.transcript(
                phoneLive = false,
                webLiveActive = true,
                taskActive = true,
                runActive = false,
                phonePartial = "",
                phoneLast = null,
                webPartial = "",
                webLast = "打开颜色反转",
            ),
        )
    }

    @Test
    fun webLiveFollowsSameActiveAndIdleRules() {
        assertEquals(
            "返回桌面",
            OverlayTranscriptPolicy.transcript(
                phoneLive = false,
                webLiveActive = true,
                taskActive = false,
                runActive = true,
                phonePartial = "",
                phoneLast = null,
                webPartial = "",
                webLast = "返回桌面",
            ),
        )
        assertEquals(
            "",
            OverlayTranscriptPolicy.transcript(
                phoneLive = false,
                webLiveActive = true,
                taskActive = false,
                runActive = false,
                phonePartial = "",
                phoneLast = null,
                webPartial = "",
                webLast = "返回桌面",
            ),
        )
    }

    @Test
    fun scheduledRunShowsAutoExecutingWorkflowNameLine() {
        assertEquals(
            "流程「每日签到」正在自动执行",
            OverlayTranscriptPolicy.displayTranscript(
                liveActive = false,
                baseTranscript = "",
                runActive = true,
                runTriggerType = "schedule",
                runWorkflowName = "每日签到",
            ),
        )
    }

    @Test
    fun manualRunDoesNotOverrideTranscriptLine() {
        assertEquals(
            "现有文本",
            OverlayTranscriptPolicy.displayTranscript(
                liveActive = false,
                baseTranscript = "现有文本",
                runActive = true,
                runTriggerType = "manual",
                runWorkflowName = "每日签到",
            ),
        )
    }

    @Test
    fun liveTranscriptStrategyIsKeptForScheduledRun() {
        assertEquals(
            "打开设置",
            OverlayTranscriptPolicy.displayTranscript(
                liveActive = true,
                baseTranscript = "打开设置",
                runActive = true,
                runTriggerType = "schedule",
                runWorkflowName = "每日签到",
            ),
        )
    }

    @Test
    fun blankWorkflowNameFallsBackForScheduledRunLine() {
        assertEquals("流程「未命名流程」正在自动执行", OverlayTranscriptPolicy.scheduledRunLine("  "))
    }
}
