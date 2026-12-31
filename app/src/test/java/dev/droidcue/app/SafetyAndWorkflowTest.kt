package dev.droidcue.app

import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.RepeatSpec
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.voice.VoiceCommandRouter
import dev.droidcue.app.workflow.WorkflowValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyAndWorkflowTest {
    private val gate = SafetyGate()
    private val settings = AppSettings()

    @Test
    fun wechatIsAlwaysHardBlocked() {
        val policy = WorkflowPolicy(
            sendGranted = true, deleteGranted = true, moneyGranted = true,
            securityGranted = true, changeGranted = true, allowLockedRun = true,
        )
        val result = gate.assess("打开 App 微信", "微信", "com.tencent.mm", settings, policy, readOnly = true)
        assertTrue(result.hardProtected)
        assertEquals(RiskLevel.SECURITY, result.level)
    }

    @Test
    fun weixinUrlIsHardBlocked() {
        val result = gate.assess("打开链接", "weixin://dl/moments", "com.android.chrome", settings)
        assertTrue(result.hardProtected)
        val result2 = gate.assess("open url", "intent://x#Intent;package=com.tencent.mm;end", "com.android.chrome", settings)
        assertTrue(result2.hardProtected)
    }

    @Test
    fun sensitiveWalletIsBlocked() {
        val result = gate.assess("打开应用", "", "com.huawei.wallet", settings, readOnly = true)
        assertEquals(RiskLevel.SECURITY, result.level)
        assertFalse(result.hardProtected)
        assertTrue(result.reason.contains("敏感"))
    }

    @Test
    fun readOnlyActionsNeverRequireConfirmation() {
        val result = gate.assess("等待「已开启」出现", "已开启", "com.android.settings", settings, readOnly = true)
        assertEquals(RiskLevel.NONE, result.level)
        assertFalse(result.mustConfirm)
        val launch = gate.assess("打开应用 com.android.settings", "com.android.settings", "com.android.settings", settings, readOnly = true)
        assertEquals(RiskLevel.NONE, launch.level)
    }

    @Test
    fun moneyAndDeleteCannotBeRelaxed() {
        val grants = WorkflowPolicy(deleteGranted = true, moneyGranted = true, changeGranted = false)
        val pay = gate.assess("确认支付 ¥39", "立即支付", "com.example.shop", settings, grants)
        assertEquals(RiskLevel.MONEY, pay.level)
        assertTrue(pay.mustConfirm)
        val delete = gate.assess("删除这条记录", "删除", "com.example.app", settings, grants)
        assertEquals(RiskLevel.DELETE, delete.level)
        assertTrue(delete.mustConfirm)
    }

    @Test
    fun changeRiskRespectsSettingsAndWorkflowGrants() {
        // Change confirmation is opt-in now: off by default, on when the user enables it.
        val risky = gate.assess("切换开关「勿扰模式」", "勿扰模式", "com.android.settings", settings.copy(confirmChange = true))
        assertEquals(RiskLevel.CHANGE, risky.level)
        assertTrue(risky.mustConfirm)
        val relaxedBySettings = gate.assess("切换开关「勿扰模式」", "勿扰模式", "com.android.settings", settings)
        assertFalse(relaxedBySettings.mustConfirm)
        val grantedByWorkflow = gate.assess(
            "切换开关「勿扰模式」", "勿扰模式", "com.android.settings",
            settings, WorkflowPolicy(changeGranted = true),
        )
        assertFalse(grantedByWorkflow.mustConfirm)
    }

    @Test
    fun sendRiskRespectsSendSetting() {
        val send = gate.assess("点击「发送」", "发送", "com.example.chat", settings)
        assertEquals(RiskLevel.SEND, send.level)
        assertTrue(send.mustConfirm)
        val relaxed = gate.assess("点击「发送」", "发送", "com.example.chat", settings.copy(confirmSend = false))
        assertFalse(relaxed.mustConfirm)
    }

    @Test
    fun validatorRejectsWechatStepsAndNestedRepeat() {
        val wechat = WorkflowDefinition(
            name = "bad",
            steps = listOf(WorkflowStep(type = "launch_app", packageName = "com.tencent.mm")),
        )
        val wechatErrors = WorkflowValidator.validate(wechat)
        assertTrue(wechatErrors.any { it.contains("微信") })

        val nested = WorkflowDefinition(
            name = "nested",
            steps = listOf(
                WorkflowStep(
                    type = "repeat",
                    repeat = RepeatSpec(mode = "count", count = 2),
                    steps = listOf(
                        WorkflowStep(
                            type = "repeat",
                            repeat = RepeatSpec(mode = "count", count = 2),
                            steps = listOf(WorkflowStep(type = "press_key", key = "back")),
                        )
                    ),
                )
            ),
        )
        assertTrue(WorkflowValidator.validate(nested).any { it.contains("嵌套") })
    }

    @Test
    fun validatorEnforcesRepeatBoundsAndUntilFeature() {
        val tooMany = WorkflowDefinition(
            name = "many",
            steps = listOf(
                WorkflowStep(
                    type = "repeat",
                    repeat = RepeatSpec(mode = "count", count = 51),
                    steps = listOf(WorkflowStep(type = "press_key", key = "home")),
                )
            ),
        )
        assertTrue(WorkflowValidator.validate(tooMany).any { it.contains("1–50") })

        val missingFeature = WorkflowDefinition(
            name = "until",
            steps = listOf(
                WorkflowStep(
                    type = "repeat",
                    repeat = RepeatSpec(mode = "until", until = null, maxIterations = 10, timeoutMs = 30_000),
                    steps = listOf(WorkflowStep(type = "press_key", key = "home")),
                )
            ),
        )
        assertTrue(WorkflowValidator.validate(missingFeature).any { it.contains("特征") })
    }

    @Test
    fun validatorRejectsBlankTypeTextAtSaveTime() {
        val blank = WorkflowDefinition(
            name = "blank-type",
            steps = listOf(
                WorkflowStep(type = "type", target = Selector(text = "输入框"), text = "   "),
            ),
        )
        val blankErrors = WorkflowValidator.validate(blank)
        assertTrue(blankErrors.any { it.contains("缺少要输入的文本") && it.contains("清空") })
        val empty = WorkflowDefinition(
            name = "empty-type",
            steps = listOf(
                WorkflowStep(type = "type", target = Selector(text = "输入框"), text = ""),
            ),
        )
        assertTrue(WorkflowValidator.validate(empty).any { it.contains("缺少要输入的文本") })
        val valid = WorkflowDefinition(
            name = "valid-type",
            steps = listOf(
                WorkflowStep(type = "type", target = Selector(text = "输入框"), text = "你好"),
            ),
        )
        assertTrue(WorkflowValidator.validate(valid).isEmpty())
    }

    @Test
    fun validWorkflowPasses() {
        val wf = WorkflowDefinition(
            name = "daily dnd",
            steps = listOf(
                WorkflowStep(type = "launch_app", packageName = "com.android.settings"),
                WorkflowStep(type = "tap", target = Selector(text = "声音和振动")),
                WorkflowStep(
                    type = "repeat",
                    repeat = RepeatSpec(
                        mode = "until",
                        until = Feature(type = "visible_text", text = "已开启"),
                        maxIterations = 10,
                        timeoutMs = 30_000,
                        intervalMs = 500,
                    ),
                    steps = listOf(WorkflowStep(type = "wait_for", expect = Feature(type = "visible_text", text = "已开启"))),
                ),
            ),
        )
        assertTrue(WorkflowValidator.validate(wf).isEmpty())
    }

    @Test
    fun voiceControlCommandsSeparateCancelPauseAndResume() {
        // Long explicit cancel phrases still fire on partial results.
        assertTrue(VoiceCommandRouter.matchCancel("请帮我终止操作", isFinal = false))
        assertTrue(VoiceCommandRouter.matchCancel("不要做了", isFinal = false))
        assertTrue(VoiceCommandRouter.matchCancel("取消任务", isFinal = true))
        assertTrue(VoiceCommandRouter.matchCancel("取消当前任务", isFinal = true))
        assertTrue(VoiceCommandRouter.matchCancel("停止任务", isFinal = true))
        assertTrue(VoiceCommandRouter.matchCancel("结束任务", isFinal = true))
        // "取消" alone is an on-screen Cancel button click, not a stop command.
        assertFalse(VoiceCommandRouter.matchCancel("取消", isFinal = true))
        assertFalse(VoiceCommandRouter.matchCancel("取消一下", isFinal = true))
        assertFalse(VoiceCommandRouter.matchCancel("点击取消", isFinal = true))
        // Short pause words are final-only and no longer cancel.
        assertFalse(VoiceCommandRouter.matchPause("停下", isFinal = false))
        assertFalse(VoiceCommandRouter.matchPause("停", isFinal = false))
        for (pause in listOf("停下", "停下吧", "停", "停止", "停一下", "暂停", "等一下", "等下", "先别动", "慢着")) {
            assertFalse("pause word must not cancel: $pause", VoiceCommandRouter.matchCancel(pause, isFinal = true))
            assertTrue("expected pause: $pause", VoiceCommandRouter.matchPause(pause, isFinal = true))
            assertEquals(
                "expected PAUSE classification for $pause",
                VoiceCommandRouter.ControlCommand.PAUSE,
                VoiceCommandRouter.classify(pause, isFinal = true),
            )
        }
        assertFalse(VoiceCommandRouter.matchPause("停车场", isFinal = true))
        assertFalse(VoiceCommandRouter.matchPause("停止录屏", isFinal = true))
        assertFalse(VoiceCommandRouter.matchPause("帮我打开设置", isFinal = true))
        // Pure resume words (caller decides RESUME vs CONTEXT CONTINUE from paused state).
        for (resume in listOf("继续", "继续吧", "接着来", "好了", "恢复")) {
            assertTrue("expected resume: $resume", VoiceCommandRouter.matchResume(resume, isFinal = true))
            assertFalse(VoiceCommandRouter.matchCancel(resume, isFinal = true))
            assertFalse(VoiceCommandRouter.matchPause(resume, isFinal = true))
            assertEquals(
                "expected RESUME classification for $resume",
                VoiceCommandRouter.ControlCommand.RESUME,
                VoiceCommandRouter.classify(resume, isFinal = true),
            )
        }
        // Instructions carrying new content are not pure resume words.
        assertFalse(VoiceCommandRouter.matchResume("继续往下滑", isFinal = true))
        assertFalse(VoiceCommandRouter.matchResume("继续", isFinal = false))
        assertEquals(
            VoiceCommandRouter.ControlCommand.NONE,
            VoiceCommandRouter.classify("继续往下滑", isFinal = true),
        )
    }

    @Test
    fun lockCredentialValidation() {
        assertNull(LockCredentialManager.validate("pin", "1234"))
        assertNull(LockCredentialManager.validate("pin", "123456789012"))
        assertNotNull(LockCredentialManager.validate("pin", "123"))
        assertNotNull(LockCredentialManager.validate("pin", "12ab"))
        assertNull(LockCredentialManager.validate("pattern", "0,1,4,5"))
        assertNotNull(LockCredentialManager.validate("pattern", "0,1,2"))
        assertNotNull(LockCredentialManager.validate("pattern", "0,0,4,5"))
        assertNotNull(LockCredentialManager.validate("pattern", "0,1,9,5"))
        assertNotNull(LockCredentialManager.validate("unknown", "x"))
    }
}
