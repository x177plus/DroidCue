package dev.droidcue.app

import android.app.Application
import android.graphics.Rect
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.LiveTargetScope
import dev.droidcue.app.accessibility.PageContextEvidence
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.VisibleWindowPackages
import dev.droidcue.app.accessibility.fingerprintOf
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentCallbacks
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentOutcome
import dev.droidcue.app.agent.AgentPrompts
import dev.droidcue.app.agent.FastCommandKind
import dev.droidcue.app.agent.FastCommands
import dev.droidcue.app.agent.OverlayEdgeControl
import dev.droidcue.app.agent.TaskMemoryCard
import dev.droidcue.app.agent.TaskMemoryPolicy
import dev.droidcue.app.agent.TaskMemoryStore
import dev.droidcue.app.agent.TextPlanner
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.LiveWindowObservation
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelException
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * P3-0 visual-first routing: actionable instructions no longer block on a screenshot-free
 * TextPlanner call. The first model request is the visual decision carrying the original
 * instruction, live UI tree and screenshot, and it directly executes the first tool call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VisualFirstRoutingTest {
    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
    }

    @Test
    fun complexMultiStepInstructionStartsVisualFirstWithScreenshotTreeAndExecutesSteps() = runBlocking {
        val instruction = "打开设置页面并找到WLAN开关然后关闭"
        assertNull("legacy FastCommands must not match this complex instruction", FastCommands.matchPlan(instruction))
        assertFalse(TextPlanner.requiresFullVisualLoop(instruction))

        val s1 = snapshot("s1", listOf(element(0, "设置首页", clickable = false), element(1, "打开", clickable = true)))
        val s2 = snapshot("s2", listOf(element(0, "设置已打开", clickable = false), element(2, "WLAN", clickable = true)))
        val s3 = snapshot("s3", listOf(element(0, "WLAN 已关闭", clickable = false)))
        val h = harness(
            decisions = listOf(
                { tapElement("s1", 1) },
                { tapElement("s2", 2) },
                { finishCall("已完成", "WLAN 已关闭") },
            ),
            configure = { service ->
                service.current = s1
                service.nextSnapshots += s2
                service.nextSnapshots += s3
            },
        )

        val outcome = h.engine.run(instruction, h.callbacks())

        assertTrue("expected success, got $outcome", outcome is AgentOutcome.Success)
        assertEquals("no screenshot-free text planning call may run", 0, h.provider.completeCalls.get())
        assertEquals("first request is the visual decision and continues on the next screen", 3, h.provider.decideTurns.size)
        assertEquals(AgentPrompts.SYSTEM, h.provider.decideSystemPrompts.first())
        val first = h.provider.decideTurns.first()
        assertEquals("first request must carry the original instruction", instruction, first.instruction)
        assertEquals("first request must carry the screenshot", screenshotBase64("s1"), first.screenshotBase64)
        assertTrue(
            "first capture must request includeScreenshot=true: ${h.service.captureIncludeScreenshot}",
            h.service.captureIncludeScreenshot.firstOrNull() == true,
        )
        assertEquals(1080, first.screenshotWidth)
        assertTrue("first request must carry the UI tree: ${first.snapshotPrompt}",
            first.snapshotPrompt.contains("snapshot_id=s1") &&
                first.snapshotPrompt.contains("设置首页") &&
                first.snapshotPrompt.contains("打开"))
        assertTrue("first tool call must be executed", h.service.actions.isNotEmpty())
        assertEquals(listOf("tapElement:打开", "tapElement:WLAN"), h.service.actions)
        val second = h.provider.decideTurns[1]
        assertEquals("next request must observe the new screen", "s2", second.snapshotPrompt
            .lineSequence()
            .firstOrNull { it.contains("snapshot_id=") }
            ?.substringAfter("snapshot_id="))
        assertTrue("next request carries the updated tree", second.snapshotPrompt.contains("WLAN"))
        assertTrue("no text-planning progress may be emitted: ${h.progress}",
            h.progress.none { it.contains("理解指令") || it.contains("文字计划") || it.contains("文本计划") })
    }

    @Test
    fun actionableInstructionThatPreviouslyUsedTextPlannerEntersVisualLoopDirectly() = runBlocking {
        val instruction = "把亮度调到最高"
        assertNull("legacy FastCommands must not match", FastCommands.matchPlan(instruction))
        val h = harness(
            decisions = listOf({ finishCall("已完成", "亮度已调整") }),
            configure = { service ->
                service.current = snapshot("s1", listOf(element(0, "亮度", clickable = true)))
            },
        )

        h.engine.run(instruction, h.callbacks())

        assertEquals("no screenshot-free text planning call may run", 0, h.provider.completeCalls.get())
        val first = h.provider.decideTurns.single()
        assertEquals(instruction, first.instruction)
        assertEquals(screenshotBase64("s1"), first.screenshotBase64)
        assertTrue(
            "first capture must request includeScreenshot=true: ${h.service.captureIncludeScreenshot}",
            h.service.captureIncludeScreenshot.firstOrNull() == true,
        )
        assertTrue(first.snapshotPrompt.contains("亮度"))
        assertTrue(h.progress.none { it.contains("正在理解指令并生成文字计划") })
    }

    @Test
    fun fastCommandZeroModelPathStillWinsBeforeVisualRouting() = runBlocking {
        val h = harness(
            decisions = emptyList(),
            configure = { service ->
                service.current = snapshot("s1", listOf(element(0, "设置", clickable = true)))
                service.nextSnapshots += snapshot("s2", listOf(element(0, "已进入设置", clickable = false)))
            },
        )

        val outcome = h.engine.run("点击设置", h.callbacks())

        assertTrue("local fast tap must still succeed, got $outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf("tapElement:设置"), h.service.actions)
        assertEquals(0, h.provider.completeCalls.get())
        assertTrue("local fast path must not ask the model", h.provider.decideTurns.isEmpty())
        assertEquals("provider must not even be created for a completed fast command", 0, h.createCalls.get())
    }

    @Test
    fun fastScreenlessNavigationStillSkipsModelAndCapture() = runBlocking {
        val h = harness(decisions = emptyList())

        val outcome = h.engine.run("返回桌面", h.callbacks())

        assertTrue("fast home must succeed, got $outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf("key:home"), h.service.actions)
        assertEquals(0, h.service.captureCalls.get())
        assertEquals(0, h.provider.completeCalls.get())
        assertTrue(h.provider.decideTurns.isEmpty())
        assertEquals(0, h.createCalls.get())
    }

    @Test
    fun fastCommandFallbackEntersVisualLoopDirectlyWithoutTextPlan() = runBlocking {
        val instruction = "返回"
        assertEquals(FastCommandKind.PRESS_KEY, FastCommands.match(instruction)?.kind)
        val h = harness(
            decisions = listOf({ finishCall("已完成", "继续页面") }),
            configure = { service ->
                service.failKey = "back"
                service.current = snapshot("s1", listOf(element(0, "继续页面", clickable = false), element(1, "继续", clickable = true)))
            },
        )

        h.engine.run(instruction, h.callbacks())

        assertEquals("fast fallback must go visual-first without text planning", 0, h.provider.completeCalls.get())
        val first = h.provider.decideTurns.single()
        assertTrue("first request carries original instruction: ${first.instruction}", first.instruction.contains(instruction))
        assertTrue(
            "fast failure note carried as untrusted context: ${first.instruction}",
            first.instruction.contains("本地规则试执行记录") && first.instruction.contains("未完成原因"),
        )
        assertEquals("first request carries screenshot", screenshotBase64("s1"), first.screenshotBase64)
        assertTrue("first request carries live tree", first.snapshotPrompt.contains("snapshot_id=s1") && first.snapshotPrompt.contains("继续"))
        assertTrue(h.progress.any { it.contains("本地规则未完成") })
        assertTrue("no text-planning progress may be emitted: ${h.progress}",
            h.progress.none { it.contains("理解指令") || it.contains("文字计划") || it.contains("文本计划") })
    }

    @Test
    fun contextContinuationStillSkipsFastCommandsAndSendsContextWithVisualFirstRequest() = runBlocking {
        val h = harness(
            decisions = listOf({ finishCall("已完成", "设置页面") }),
            configure = { service ->
                service.current = snapshot(
                    "s1",
                    listOf(element(0, "设置页面", clickable = false), element(1, "设置", clickable = true)),
                )
            },
        )
        val context = "上一任务上下文：已完成第一步"

        h.engine.run("点击设置", h.callbacks(), contextBlock = context)

        assertEquals("context continuation must not call text planner", 0, h.provider.completeCalls.get())
        val first = h.provider.decideTurns.single()
        assertTrue("first request carries original instruction: ${first.instruction}", first.instruction.contains("点击设置"))
        assertTrue("first request carries the trusted context block", first.instruction.contains(context))
        assertEquals(screenshotBase64("s1"), first.screenshotBase64)
        assertTrue(first.snapshotPrompt.contains("snapshot_id=s1"))
        assertTrue("context follow-up must skip FastCommands: ${h.service.actions}", h.service.actions.isEmpty())
    }

    @Test
    fun screenReadingAnswerTaskStillSkipsFastCommandsAndStartsWithScreenshot() = runBlocking {
        val instruction = "点击屏幕上的答案"
        assertTrue(TextPlanner.requiresFullVisualLoop(instruction))
        assertEquals(FastCommandKind.TAP_TEXT, FastCommands.match(instruction)?.kind)
        val h = harness(
            decisions = listOf(
                { tapElement("s1", 1) },
                { finishCall("已提交答案", "答案已提交") },
            ),
            configure = { service ->
                service.current = snapshot(
                    "s1",
                    listOf(element(0, "题目", clickable = false), element(1, "屏幕上的答案", clickable = true)),
                )
                service.nextSnapshots += snapshot("s2", listOf(element(0, "答案已提交", clickable = false)))
            },
        )

        val outcome = h.engine.run(instruction, h.callbacks())

        assertTrue("expected success, got $outcome", outcome is AgentOutcome.Success)
        assertEquals("screen-reading task must not call text planner", 0, h.provider.completeCalls.get())
        assertEquals("must enter the visual loop instead of local FastCommands tap", 2, h.provider.decideTurns.size)
        val first = h.provider.decideTurns.first()
        assertEquals(instruction, first.instruction)
        assertEquals(screenshotBase64("s1"), first.screenshotBase64)
        assertTrue(first.snapshotPrompt.contains("屏幕上的答案"))
        assertEquals(listOf("tapElement:屏幕上的答案"), h.service.actions)
    }

    @Test
    fun closeAndPositionalVisualTapStillUseDirectVisionLocatorWithoutTextPlan() = runBlocking {
        listOf("关闭右上角的叉" to false, "切换第二个标签" to true).forEach { (instruction, withScreenshot) ->
            assertTrue(
                "expected visual shortcut for $instruction",
                FastCommands.looksVisualTapOnly(instruction) || FastCommands.looksLikeCloseIconInstruction(instruction),
            )
            val h = harness(
                decisions = listOf({ visionTapElement(1) }),
                configure = { service ->
                    val base = snapshot(
                        "s1",
                        listOf(element(0, "页面标题", clickable = false), element(1, "×", clickable = true)),
                    )
                    // A corner close target crops the screenshot first; tree-only keeps the same
                    // direct-vision locator path without image decoding in the JVM test.
                    service.current = if (withScreenshot) {
                        base
                    } else {
                        base.copy(screenshotBase64 = null, screenshotWidth = 0, screenshotHeight = 0)
                    }
                    service.nextSnapshots += snapshot("s2", listOf(element(0, "已切换", clickable = false)))
                },
            )

            val outcome = h.engine.run(instruction, h.callbacks())

            assertTrue("direct vision tap must succeed for $instruction, got $outcome", outcome is AgentOutcome.Success)
            assertEquals("direct vision path must not call text planner for $instruction", 0, h.provider.completeCalls.get())
            assertEquals("single direct vision locate call for $instruction", 1, h.provider.decideTurns.size)
            assertTrue(
                "direct vision system prompt expected: ${h.provider.decideSystemPrompts.single()}",
                h.provider.decideSystemPrompts.single().contains("视觉定位器"),
            )
            val turn = h.provider.decideTurns.single()
            if (withScreenshot) {
                assertTrue("direct vision locator must carry a screenshot", !turn.screenshotBase64.isNullOrBlank())
            } else {
                assertNull(turn.screenshotBase64)
            }
            assertTrue("direct locator keeps the user goal: ${turn.instruction}", turn.instruction.contains("用户总目标：$instruction"))
            assertEquals(1, h.service.actions.size)
            assertTrue(h.service.actions.single().startsWith("tapElement:"))
            assertTrue(h.progress.any { it.contains("视觉定位") })
            assertTrue(h.progress.none { it.contains("正在理解指令并生成文字计划") || it.contains("文字计划") })
        }
    }

    @Test
    fun ownOverlayControlStillRunsDeterministicallyWithoutModelOrCapture() = runBlocking {
        val overlayCalls = mutableListOf<Boolean>()
        val overlay = OverlayEdgeControl { collapse ->
            overlayCalls += collapse
            true
        }
        val h = harness(decisions = emptyList(), overlay = overlay)

        val outcome = h.engine.run("把本应用的悬浮窗上滑收起", h.callbacks())

        assertTrue("overlay control must succeed, got $outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf(true), overlayCalls)
        assertEquals("overlay control must not read the target screen", 0, h.service.captureCalls.get())
        assertEquals(0, h.provider.completeCalls.get())
        assertTrue(h.provider.decideTurns.isEmpty())
        assertEquals(0, h.createCalls.get())
    }

    @Test
    fun missingApiKeyStillFailsBeforeAnyScreenOrModelWork() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val settings = SettingsStore(app)
        val secure = SecureStore(app)
        secure.remove(SecureStore.API_KEY)
        val service = Robolectric.buildService(RoutingService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val engine = AgentEngine(
            settingsStore = settings,
            secureStore = secure,
            safetyGate = SafetyGate(),
            providerFactory = ProviderFactory(secure),
            snapshotOcr = null,
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )
        val instruction = "帮我把亮度调到最高"
        assertNull(FastCommands.matchPlan(instruction))

        val outcome = engine.run(instruction, plainCallbacks())

        assertTrue("expected no_api_key failure, got $outcome", outcome is AgentOutcome.Failed)
        assertEquals("no_api_key", (outcome as AgentOutcome.Failed).code)
        assertTrue("missing API key message expected: ${outcome.message}", outcome.message.contains("API Key"))
        assertEquals("provider failure must happen before screen capture", 0, service.captureCalls.get())
        assertTrue(service.actions.isEmpty())
    }

    @Test
    fun modelConfigCreationErrorStillReportsModelConfig() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val settings = SettingsStore(app)
        val secure = SecureStore(app)
        val service = Robolectric.buildService(RoutingService::class.java).create().get()
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = throw IllegalStateException("模型配置损坏")
        }
        val engine = AgentEngine(
            settingsStore = settings,
            secureStore = secure,
            safetyGate = SafetyGate(),
            providerFactory = factory,
            snapshotOcr = null,
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )
        val instruction = "帮我把亮度调到最高"
        assertNull(FastCommands.matchPlan(instruction))

        val outcome = engine.run(instruction, plainCallbacks())

        assertTrue("expected model_config failure, got $outcome", outcome is AgentOutcome.Failed)
        assertEquals("model_config", (outcome as AgentOutcome.Failed).code)
        assertTrue("config error message expected: ${outcome.message}", outcome.message.contains("模型配置损坏"))
        assertEquals(0, service.captureCalls.get())
        assertTrue(service.actions.isEmpty())
    }

    @Test
    fun visualFirstTapStillGoesThroughConfirmationGateBeforeDispatch() = runBlocking {
        val h = harness(
            decisions = listOf(
                { tapElement("s1", 1) },
                { finishCall("已删除", "已删除") },
            ),
            configure = { service ->
                service.current = snapshot(
                    "s1",
                    listOf(element(0, "记录A", clickable = false), element(1, "删除", clickable = true)),
                )
                service.nextSnapshots += snapshot("s2", listOf(element(0, "已删除", clickable = false)))
            },
        )
        h.settings.update {
            it.copy(confirmDelete = true, confirmSend = false, confirmSecurity = false, confirmChange = false, confirmMoney = false)
        }

        val outcome = h.engine.run("帮我把这条记录删掉", h.callbacks())

        assertTrue("expected success after approval, got $outcome", outcome is AgentOutcome.Success)
        assertEquals("delete tap must require confirmation", 1, h.confirmationRequests.size)
        assertEquals("approved tap must dispatch once", 1, h.service.tapAttempts.get())
        assertEquals(0, h.provider.completeCalls.get())
    }

    @Test
    fun cancelBeforeStartStillStopsBeforeFastPathAndModel() = runBlocking {
        val h = harness(decisions = listOf({ finishCall("不应执行", "") }))

        val outcome = h.engine.run("帮我把亮度调到最高", h.callbacks(isCancelled = { true }))

        assertEquals(AgentOutcome.Cancelled("cancelled_by_user"), outcome)
        assertEquals(0, h.service.captureCalls.get())
        assertEquals(0, h.createCalls.get())
        assertEquals(0, h.provider.completeCalls.get())
        assertTrue(h.provider.decideTurns.isEmpty())
    }

    @Test
    fun pauseBeforeFirstVisualDecisionStillHoldsModelCall() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var beforeStepCalls = 0
        val h = harness(
            decisions = listOf({ finishCall("已完成", "页面") }),
            configure = { service ->
                service.current = snapshot(
                    "s1",
                    listOf(element(0, "页面", clickable = false), element(1, "继续", clickable = true)),
                )
            },
        )
        val callbacks = h.callbacks(beforeStep = {
            beforeStepCalls++
            if (beforeStepCalls == 2) {
                entered.complete(Unit)
                gate.await()
            }
        })

        val job = async(Dispatchers.Default) { h.engine.run("帮我把亮度调到最高", callbacks) }
        withTimeout(5_000) { entered.await() }
        assertTrue("no model decision may run while paused", h.provider.decideTurns.isEmpty())
        assertEquals(0, h.provider.completeCalls.get())
        assertEquals("no capture may run while paused before the visual loop", 0, h.service.captureCalls.get())
        gate.complete(Unit)
        val outcome = withTimeout(5_000) { job.await() }

        assertTrue("resumed visual task must finish, got $outcome", outcome is AgentOutcome.Success)
        assertEquals(1, h.provider.decideTurns.size)
        assertEquals(0, h.provider.completeCalls.get())
    }

    @Test
    fun firstCaptureBlockedNonSelfAppFailsWithCodeAndAudit() = runBlocking {
        listOf(
            Triple("com.example.protected", "protected_app", "命中保护名单"),
            Triple("com.example.sensitive", "sensitive_app", "敏感应用禁止自动操作"),
        ).forEach { (pkg, code, message) ->
            val h = harness(
                decisions = listOf({ finishCall("不应执行", "") }),
                configure = { service ->
                    service.current = snapshot("s1", listOf(element(0, "页面", clickable = false)))
                    service.captureOverride = CaptureResult.Blocked(pkg, code, message)
                },
            )

            val outcome = h.engine.run("帮我把亮度调到最高", h.callbacks())

            assertTrue("expected failure for $code, got $outcome", outcome is AgentOutcome.Failed)
            assertEquals(code, (outcome as AgentOutcome.Failed).code)
            assertEquals(message, outcome.message)
            assertTrue("blocked capture must not call the model", h.provider.decideTurns.isEmpty())
            assertEquals(1, h.service.captureCalls.get())
            assertTrue(
                "blocked capture must audit blocked_$code: ${h.audits}",
                h.audits.any { it.decision == "blocked_$code" && it.target == pkg },
            )
        }
    }

    @Test
    fun firstCaptureErrorReturnsPerceptionError() = runBlocking {
        val h = harness(
            decisions = listOf({ finishCall("不应执行", "") }),
            configure = { service ->
                service.current = snapshot("s1", listOf(element(0, "页面", clickable = false)))
                service.captureOverride = CaptureResult.Error("界面不可读")
            },
        )

        val outcome = h.engine.run("帮我把亮度调到最高", h.callbacks())

        assertTrue("expected perception failure, got $outcome", outcome is AgentOutcome.Failed)
        assertEquals("perception_error", (outcome as AgentOutcome.Failed).code)
        assertEquals("界面不可读", outcome.message)
        assertTrue("error capture must not call the model", h.provider.decideTurns.isEmpty())
        assertTrue("error progress should be reported: ${h.progress}", h.progress.any { it.contains("无法读取屏幕") })
    }

    @Test
    fun firstDecisionMultipleToolCallsExecuteWithBatchContinuityAndReadback() = runBlocking {
        val s1 = snapshot(
            "s1",
            listOf(element(0, "设置首页", clickable = false), element(1, "打开", clickable = true), element(2, "保存", clickable = true)),
        )
        // First tap only bumps contentVersion (same fingerprint) so BatchContinuity executes the
        // second call in the same decision with a fresh readback between them.
        val s1v2 = s1.copy(id = "s1", contentVersion = 2L, timestamp = 2L)
        val h = harness(
            decisions = listOf(
                {
                    ModelDecision(
                        null,
                        listOf(
                            ModelToolCall(
                                "tap_1",
                                "tap",
                                buildJsonObject {
                                    put("snapshotId", "s1")
                                    put("elementId", 1)
                                },
                            ),
                            ModelToolCall(
                                "tap_2",
                                "tap",
                                buildJsonObject {
                                    put("snapshotId", "s1")
                                    put("elementId", 2)
                                },
                            ),
                        ),
                    )
                },
                { finishCall("已完成", "两步完成") },
            ),
            configure = { service ->
                service.current = s1
                service.nextSnapshots += s1v2
            },
        )

        val outcome = h.engine.run("依次点击打开然后保存", h.callbacks())

        assertTrue("expected success, got $outcome", outcome is AgentOutcome.Success)
        assertEquals(listOf("tapElement:打开", "tapElement:保存"), h.service.actions)
        assertEquals("first decision is one visual batch, then finish", 2, h.provider.decideTurns.size)
        assertTrue(
            "each batch action must read back: captures=${h.service.captureCalls.get()}",
            h.service.captureCalls.get() >= 3,
        )
        assertTrue("both batch steps must be reported: ${h.steps.map { it.actionSummary }}",
            h.steps.count { it.result == "success" && it.actionSummary.contains("点击「") } >= 2)
        assertTrue(
            "continuation readback must be captured without screenshots only for readback? first capture had screenshot",
            h.service.captureIncludeScreenshot.firstOrNull() == true,
        )
    }

    // ------------------------------------------------------------------

    private class RecordingProvider(
        decisions: List<() -> ModelDecision>,
    ) : ModelProvider {
        private val pending = decisions.toMutableList()
        override val displayName: String = "recording"
        val decideTurns = CopyOnWriteArrayList<ModelTurn>()
        val decideSystemPrompts = CopyOnWriteArrayList<String>()
        val completeCalls = AtomicInteger(0)

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            decideSystemPrompts += systemPrompt
            decideTurns += turn
            val next = if (pending.isEmpty()) {
                ModelDecision(
                    null,
                    listOf(
                        ModelToolCall(
                            "finish",
                            "finish",
                            buildJsonObject { put("summary", "默认完成") },
                        ),
                    ),
                )
            } else {
                pending.removeAt(0)()
            }
            return next
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = """{"needs_vision":true,"reason":"production routing must not call the text planner"}""".also {
            completeCalls.incrementAndGet()
        }
    }

    private class RoutingService : DroidCueAccessibilityService() {
        @Volatile var current: UiSnapshot = snapshot("s0", listOf(element(0, "页面", clickable = false)))
        val nextSnapshots = CopyOnWriteArrayList<UiSnapshot>()
        val actions = CopyOnWriteArrayList<String>()
        val captureCalls = AtomicInteger(0)
        val captureIncludeScreenshot = CopyOnWriteArrayList<Boolean>()
        val captureMaxSides = CopyOnWriteArrayList<Int>()
        val tapAttempts = AtomicInteger(0)
        @Volatile var failKey: String? = null
        @Volatile var captureOverride: CaptureResult? = null

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = false
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = current.packageName
        override fun visibleWindowPackages(): List<String> = current.windowPackages
        override fun readVisibleWindowPackages(): VisibleWindowPackages =
            VisibleWindowPackages(true, current.windowPackages)

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult {
            captureCalls.incrementAndGet()
            captureIncludeScreenshot += includeScreenshot
            captureMaxSides += screenshotMaxSide
            captureOverride?.let { return it }
            return CaptureResult.Ok(current)
        }

        override suspend fun performTapElement(
            element: ScreenElement,
            preferGesture: Boolean,
            guard: ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            tapAttempts.incrementAndGet()
            actions += "tapElement:${element.readableName}"
            if (nextSnapshots.isNotEmpty()) current = nextSnapshots.removeAt(0)
            return ActionResult.Success("已点击 ${element.readableName}", dispatched = true)
        }

        override suspend fun performGlobalAction(
            key: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            actions += "key:$key"
            if (key == failKey) return ActionResult.Failure("按键失败：$key")
            return ActionResult.Success("已执行按键 $key", dispatched = true)
        }

        override suspend fun launchApp(
            packageName: String,
            guard: ActionDispatchGuard?,
        ): ActionResult {
            actions += "launch:$packageName"
            return ActionResult.Success("已启动 $packageName", dispatched = true)
        }

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: ElementTargetSpec?,
        ): PageContextEvidence? {
            if (expectedPackage.isNotBlank() && current.packageName != expectedPackage) return null
            return pageContextEvidence(current.packageName, current.elements, target, true)
        }

        override suspend fun returnToForeground(
            packageName: String,
            timeoutMs: Long,
            guard: ActionDispatchGuard?,
            deadlineElapsedMs: Long?,
        ): Boolean = true

        override fun observeLiveWindowIdentity(expectedPackage: String): LiveWindowObservation? {
            if (expectedPackage.isNotBlank() && current.packageName != expectedPackage) return null
            return LiveWindowObservation(current.packageName, current.windowIdentity)
        }

        override suspend fun resolveLiveTargetScope(selector: dev.droidcue.app.data.Selector?): LiveTargetScope {
            val target = selector?.let { current.find(it) }
            return LiveTargetScope(
                status = if (target != null) TargetLookupStatus.FOUND else TargetLookupStatus.NOT_FOUND,
                target = target,
                elements = current.elements,
                packageName = current.packageName,
                windowVersion = current.windowVersion,
                contentVersion = current.contentVersion,
                windowIdentity = current.windowIdentity,
            )
        }
    }

    private data class AuditRecord(
        val action: String,
        val decision: String,
        val target: String,
        val summary: String,
    )

    private class Harness(
        val engine: AgentEngine,
        val service: RoutingService,
        val provider: RecordingProvider,
        val settings: SettingsStore,
        val createCalls: AtomicInteger,
    ) {
        val progress = CopyOnWriteArrayList<String>()
        val steps = CopyOnWriteArrayList<TaskStepData>()
        val confirmationRequests = CopyOnWriteArrayList<ConfirmationRequest>()
        val audits = CopyOnWriteArrayList<AuditRecord>()

        fun callbacks(
            isCancelled: () -> Boolean = { false },
            confirmationChoice: ConfirmationChoice = ConfirmationChoice.APPROVED,
            beforeStep: suspend () -> Unit = {},
        ): AgentCallbacks = AgentCallbacks(
            isCancelled = isCancelled,
            awaitConfirmation = { request ->
                confirmationRequests += request
                confirmationChoice
            },
            consumeExtraInstruction = { null },
            onStep = { steps += it },
            onProgress = { progress += it },
            onAudit = { action, _, decision, target, summary ->
                audits += AuditRecord(action, decision, target, summary)
            },
            beforeStep = beforeStep,
        )
    }

    private fun harness(
        decisions: List<() -> ModelDecision>,
        configure: (RoutingService) -> Unit = {},
        overlay: OverlayEdgeControl? = null,
        taskMemoryStore: TaskMemoryStore? = null,
    ): Harness {
        val app = RuntimeEnvironment.getApplication() as Application
        val settings = SettingsStore(app)
        settings.update {
            it.copy(
                confirmSend = false,
                confirmSecurity = false,
                confirmChange = false,
                confirmDelete = false,
                confirmMoney = false,
            )
        }
        val secure = SecureStore(app)
        val service = Robolectric.buildService(RoutingService::class.java).create().get()
        configure(service)
        DroidCueAccessibilityService.setInstanceForTest(service)
        val provider = RecordingProvider(decisions)
        val createCalls = AtomicInteger(0)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider {
                createCalls.incrementAndGet()
                return provider
            }
        }
        val engine = AgentEngine(
            settingsStore = settings,
            secureStore = secure,
            safetyGate = SafetyGate(),
            providerFactory = factory,
            snapshotOcr = null,
            elapsedClock = { System.nanoTime() / 1_000_000L },
            overlayEdgeControl = overlay,
            taskMemoryStore = taskMemoryStore,
        )
        return Harness(engine, service, provider, settings, createCalls)
    }

    private fun memoryCard(instruction: String, packageName: String = APP_PACKAGE): TaskMemoryCard =
        TaskMemoryPolicy.buildCard(
            instruction = instruction,
            packageName = packageName,
            steps = listOf(WorkflowStep(type = "tap", label = "点击 打开", packageName = packageName)),
            failedBranches = emptyList(),
            treeJson = "{}",
            treeSummary = "探索树：共访问 1 个界面",
            now = 1_000L,
        )

    private class RecordingMemoryStore(private val card: TaskMemoryCard) : TaskMemoryStore {
        val findCalls = AtomicInteger(0)
        val saveCalls = AtomicInteger(0)
        val markUsedCalls = AtomicInteger(0)

        override suspend fun findMatch(instruction: String, now: Long, packageName: String?): TaskMemoryCard {
            findCalls.incrementAndGet()
            return card
        }

        override suspend fun save(card: TaskMemoryCard, dataEpoch: Long?) {
            saveCalls.incrementAndGet()
        }

        override suspend fun markUsed(id: String, now: Long, dataEpoch: Long?) {
            markUsedCalls.incrementAndGet()
        }
    }

    @Test
    fun taskMemoryIsNotQueriedOrSavedForExternalSourceTasks() = runBlocking {
        val instruction = "打开设置页面并找到WLAN开关然后关闭"
        val s1 = snapshot("s1", listOf(element(0, "设置首页", clickable = false), element(1, "打开", clickable = true)))
        val s2 = snapshot("s2", listOf(element(0, "设置已打开", clickable = false), element(2, "WLAN", clickable = true)))
        val s3 = snapshot("s3", listOf(element(0, "WLAN 已关闭", clickable = false)))
        val memoryStore = RecordingMemoryStore(memoryCard(instruction))
        val h = harness(
            decisions = listOf(
                { tapElement("s1", 1) },
                { tapElement("s2", 2) },
                { finishCall("已完成", "WLAN 已关闭") },
            ),
            configure = { service ->
                service.current = s1
                service.nextSnapshots += s2
                service.nextSnapshots += s3
            },
            taskMemoryStore = memoryStore,
        )
        // External sources (MCP / Web / Live / Realtime) pass allowTaskMemory=false.
        val outcome = h.engine.run(instruction, h.callbacks(), allowTaskMemory = false)
        assertTrue("expected success, got $outcome", outcome is AgentOutcome.Success)
        assertEquals("external source must not query task memory", 0, memoryStore.findCalls.get())
        assertEquals("external source must not save task memory", 0, memoryStore.saveCalls.get())
        assertEquals(0, memoryStore.markUsedCalls.get())
        assertTrue(
            "external source must never show the memory reuse confirmation",
            h.confirmationRequests.none { it.title.contains("发现上次成功的路线") },
        )
    }

    @Test
    fun phoneAppTaskOffersAndSavesTaskMemoryCard() = runBlocking {
        val instruction = "打开设置页面并找到WLAN开关然后关闭"
        val s1 = snapshot("s1", listOf(element(0, "设置首页", clickable = false), element(1, "打开", clickable = true)))
        val s2 = snapshot("s2", listOf(element(0, "设置已打开", clickable = false), element(2, "WLAN", clickable = true)))
        val s3 = snapshot("s3", listOf(element(0, "WLAN 已关闭", clickable = false)))
        val memoryStore = RecordingMemoryStore(memoryCard(instruction))
        val h = harness(
            decisions = listOf(
                { tapElement("s1", 1) },
                { tapElement("s2", 2) },
                { finishCall("已完成", "WLAN 已关闭") },
            ),
            configure = { service ->
                service.current = s1
                service.nextSnapshots += s2
                service.nextSnapshots += s3
            },
            taskMemoryStore = memoryStore,
        )
        val outcome = h.engine.run(instruction, h.callbacks(), allowTaskMemory = true)
        assertTrue("expected success, got $outcome", outcome is AgentOutcome.Success)
        assertEquals(1, memoryStore.findCalls.get())
        assertEquals(
            "phone App task must ask before reusing the previous route",
            1,
            h.confirmationRequests.count { it.title.contains("发现上次成功的路线") },
        )
        assertEquals("successful phone App task saves the memory card", 1, memoryStore.saveCalls.get())
        assertEquals(1, memoryStore.markUsedCalls.get())
        assertNotNull((outcome as AgentOutcome.Success).exploreTree)
    }

    @Test
    fun plainTextSuccessCarriesExplorationTree() = runBlocking {
        val s1 = snapshot("s1", listOf(element(0, "设置首页", clickable = false), element(1, "打开", clickable = true)))
        val s2 = snapshot("s2", listOf(element(0, "设置已打开", clickable = false)))
        val h = harness(
            decisions = listOf(
                { tapElement("s1", 1) },
                { ModelDecision("设置已打开", emptyList()) },
            ),
            configure = { service ->
                service.current = s1
                service.nextSnapshots += s2
            },
        )
        val outcome = h.engine.run("打开设置页面并找到WLAN开关然后关闭", h.callbacks())
        assertTrue("expected plain-text success, got $outcome", outcome is AgentOutcome.Success)
        val success = outcome as AgentOutcome.Success
        assertNotNull("plain-text success must carry the exploration tree", success.exploreTree)
        assertTrue(success.exploreTree!!.contains("探索树"))
    }

    @Test
    fun failedTaskKeepsExplorationTree() = runBlocking {
        val s1 = snapshot("s1", listOf(element(0, "设置首页", clickable = false), element(1, "打开", clickable = true)))
        val s2 = snapshot("s2", listOf(element(0, "设置已打开", clickable = false)))
        val h = harness(
            decisions = listOf(
                { tapElement("s1", 1) },
                { throw ModelException("boom") },
            ),
            configure = { service ->
                service.current = s1
                service.nextSnapshots += s2
            },
        )
        val outcome = h.engine.run("打开设置页面并找到WLAN开关然后关闭", h.callbacks())
        assertTrue("expected model failure, got $outcome", outcome is AgentOutcome.Failed)
        val failed = outcome as AgentOutcome.Failed
        assertNotNull("failed task must carry the exploration tree", failed.exploreTree)
        assertTrue(failed.exploreTree!!.contains("探索树"))
    }

    private fun plainCallbacks(): AgentCallbacks = AgentCallbacks(
        isCancelled = { false },
        awaitConfirmation = { ConfirmationChoice.APPROVED },
        consumeExtraInstruction = { null },
        onStep = {},
        onProgress = {},
        onAudit = { _, _, _, _, _ -> },
    )

    private fun tapElement(snapshotId: String, elementId: Int): ModelDecision = ModelDecision(
        null,
        listOf(
            ModelToolCall(
                "tap_$elementId",
                "tap",
                buildJsonObject {
                    put("snapshotId", snapshotId)
                    put("elementId", elementId)
                },
            ),
        ),
    )

    private fun visionTapElement(elementId: Int): ModelDecision = ModelDecision(
        null,
        listOf(
            ModelToolCall(
                "vision_tap",
                "tap",
                buildJsonObject { put("elementId", elementId) },
            ),
        ),
    )

    private fun finishCall(summary: String, evidence: String): ModelDecision = ModelDecision(
        null,
        listOf(
            ModelToolCall(
                "finish",
                "finish",
                buildJsonObject {
                    put("summary", summary)
                    if (evidence.isNotBlank()) put("evidence", evidence)
                },
            ),
        ),
    )

    companion object {
        private const val APP_PACKAGE = "com.example.demo"

        private fun screenshotBase64(id: String): String =
            java.util.Base64.getEncoder().encodeToString("fake-screenshot-$id".toByteArray(Charsets.UTF_8))

        private fun element(
            id: Int,
            text: String,
            clickable: Boolean,
        ): ScreenElement = ScreenElement(
            id = id,
            text = text,
            description = "",
            hint = "",
            viewId = "id/view_$id",
            className = if (clickable) "android.widget.Button" else "android.widget.TextView",
            bounds = Rect(100, 100 + id * 160, 900, 220 + id * 160),
            clickable = clickable,
            longClickable = false,
            scrollable = false,
            editable = false,
            checkable = false,
            checked = false,
            enabled = true,
            packageName = APP_PACKAGE,
        )

        private fun snapshot(id: String, elements: List<ScreenElement>): UiSnapshot = UiSnapshot(
            id = id,
            packageName = APP_PACKAGE,
            windowPackages = listOf(APP_PACKAGE),
            width = 1080,
            height = 2400,
            rotation = 0,
            timestamp = 1L,
            elements = elements,
            pageText = elements.joinToString("\n") { it.text },
            fingerprint = fingerprintOf(APP_PACKAGE, elements),
            busy = false,
            hasSensitiveField = false,
            screenshotBase64 = screenshotBase64(id),
            screenshotWidth = 1080,
            screenshotHeight = 2400,
            windowIdentity = "id=1|title=Demo|class=DemoActivity",
            windowVersion = 1L,
            contentVersion = 1L,
            secureProbed = true,
        )
    }
}
