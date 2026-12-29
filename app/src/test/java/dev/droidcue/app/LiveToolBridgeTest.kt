package dev.droidcue.app

import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.realtime.LiveActionExecutor
import dev.droidcue.app.realtime.LiveExecutionResult
import dev.droidcue.app.realtime.LiveLog
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveToolBridge
import dev.droidcue.app.realtime.LiveToolContext
import dev.droidcue.app.realtime.LiveToolOutcome
import dev.droidcue.app.realtime.RealtimeToolCall
import dev.droidcue.app.realtime.RealtimeToolElement
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveToolBridgeTest {
    private val settings = AppSettings(
        confirmSend = true,
        confirmSecurity = true,
        confirmChange = true,
        confirmDelete = true,
        confirmMoney = true,
    )

    private class FakeExecutor(
        var result: LiveExecutionResult = LiveExecutionResult(true, "ok", "已执行"),
        var error: Exception? = null,
    ) : LiveActionExecutor {
        val calls = mutableListOf<Pair<RealtimeToolCall, Boolean>>()
        var lastContext: LiveToolContext? = null

        override suspend fun execute(
            call: RealtimeToolCall,
            context: LiveToolContext,
            approvedByUser: Boolean,
        ): LiveExecutionResult {
            calls += call to approvedByUser
            lastContext = context
            error?.let { throw it }
            return result
        }
    }

    private fun element(
        id: Int = 1,
        label: String = "WLAN",
        checkable: Boolean = false,
        checked: Boolean = false,
        source: String = "tree",
    ) = RealtimeToolElement(id, label, checkable, checked, false, source)

    private fun snapshot(
        packageName: String = "com.example.app",
        elements: List<RealtimeToolElement> = listOf(element()),
        hasSensitiveField: Boolean = false,
        summary: String = "[界面快照] snapshot_id=A1 前台=$packageName",
    ) = LiveScreenSnapshot(
        snapshotId = "A1",
        packageName = packageName,
        fingerprint = "fp1",
        hasSensitiveField = hasSensitiveField,
        secureBlocked = false,
        summary = summary,
        elements = elements,
    )

    private fun context(
        snapshot: LiveScreenSnapshot? = snapshot(),
        appSettings: AppSettings = settings,
        blockedCode: String? = null,
        blockedMessage: String? = null,
        blockedPackageName: String = "",
        sensitiveFieldPage: Boolean = false,
        elements: List<RealtimeToolElement>? = null,
    ) = LiveToolContext(
        settings = appSettings,
        snapshot = if (elements != null) snapshot?.copy(elements = elements) else snapshot,
        blockedCode = blockedCode,
        blockedMessage = blockedMessage,
        blockedPackageName = blockedPackageName,
        sensitiveFieldPage = sensitiveFieldPage,
    )

    private fun call(name: String, args: JsonObject = JsonObject(emptyMap()), id: String = "c1") =
        // Models must echo the current snapshot_id; helper mirrors that for snapshot-dependent tools.
        RealtimeToolCall(
            id,
            name,
            if (name in setOf("launch_app", "open_url", "finish") || args.containsKey("snapshotId")) {
                args
            } else {
                JsonObject(args + ("snapshotId" to kotlinx.serialization.json.JsonPrimitive("A1")))
            },
        )

    @Test
    fun approvedConfirmationExecutesActionAndReturnsFreshScreenSummary() = runBlocking {
        val executor = FakeExecutor()
        val fresh = snapshot(packageName = "com.android.settings", summary = "[界面快照] snapshot_id=A2")
        executor.result = LiveExecutionResult(
            ok = true,
            status = LiveToolOutcome.STATUS_OK,
            message = "点击「发送」 · 已执行",
            screenSummary = fresh.summary,
            screenSnapshot = fresh,
        )
        var confirmations = 0
        var seenRequest: ConfirmationRequest? = null
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { request, _ ->
                confirmations++
                seenRequest = request
                ConfirmationChoice.APPROVED
            },
            executor = executor,
        )
        val sendContext = context(elements = listOf(element(label = "发送")))
        val outcome = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 1) }),
            sendContext,
        )
        assertEquals(1, confirmations)
        assertEquals("发送", seenRequest?.riskLabel)
        assertEquals("点击「发送」", seenRequest?.action)
        assertEquals(60_000L, seenRequest?.timeoutMs)
        assertEquals(1, executor.calls.size)
        assertEquals(true, executor.calls.single().second)
        assertTrue(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_OK, outcome.status)
        assertEquals(fresh.summary, outcome.screenSummary)
        assertSame(fresh, outcome.screenSnapshot)
    }

    @Test
    fun deniedConfirmationNeverExecutes() = runBlocking {
        val executor = FakeExecutor()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = executor,
        )
        val outcome = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 1) }),
            context(elements = listOf(element(label = "发送"))),
        )
        assertFalse(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_DENIED, outcome.status)
        assertTrue(outcome.message.contains("拒绝"))
        assertTrue(executor.calls.isEmpty())
        val response = outcome.toFunctionResponse()["response"]!!.jsonObject
        assertEquals(false, response["retryable"]!!.jsonPrimitive.booleanOrNull)
    }

    @Test
    fun confirmationTimeoutAutoDeniesWithoutExecuting() = runBlocking {
        val executor = FakeExecutor()
        val manager = ConfirmationManager()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { request, _ -> manager.request(request) },
            executor = executor,
            confirmationTimeoutMs = 50L,
        )
        val outcome = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 1) }),
            context(elements = listOf(element(label = "发送"))),
        )
        assertFalse(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_TIMEOUT, outcome.status)
        assertTrue(outcome.message.contains("自动拒绝"))
        assertTrue(executor.calls.isEmpty())
        assertFalse(manager.hasPending())
    }

    @Test
    fun wechatCurrentScreenIsBlockedBeforeConfirmationOrExecution() = runBlocking {
        val executor = FakeExecutor()
        var confirmations = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> confirmations++; ConfirmationChoice.APPROVED },
            executor = executor,
        )
        val outcome = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 1) }),
            context(snapshot = snapshot(packageName = "com.tencent.mm")),
        )
        assertFalse(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, outcome.status)
        assertTrue(outcome.message.contains("微信"))
        assertNull(outcome.screenSummary)
        assertNull(outcome.screenSnapshot)
        assertEquals(0, confirmations)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun launchingWechatOrOpeningWeixinUrlIsBlocked() = runBlocking {
        val executor = FakeExecutor()
        var confirmations = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> confirmations++; ConfirmationChoice.APPROVED },
            executor = executor,
        )
        val launch = bridge.handle(
            call("launch_app", buildJsonObject { put("package", "com.tencent.mm") }),
            context(),
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, launch.status)
        val url = bridge.handle(
            call("open_url", buildJsonObject { put("url", "weixin://dl/chat") }),
            context(),
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, url.status)
        assertEquals(0, confirmations)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun sensitiveAppIsBlocked() = runBlocking {
        val executor = FakeExecutor()
        var confirmations = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> confirmations++; ConfirmationChoice.APPROVED },
            executor = executor,
        )
        val outcome = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 1) }),
            context(snapshot = snapshot(packageName = "com.eg.android.AlipayGphone")),
        )
        assertFalse(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_SENSITIVE, outcome.status)
        assertEquals(0, confirmations)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun blockedScreenContextRejectsAllActions() = runBlocking {
        val executor = FakeExecutor()
        var confirmations = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> confirmations++; ConfirmationChoice.APPROVED },
            executor = executor,
        )
        val outcome = bridge.handle(
            call("press_key", buildJsonObject { put("key", "back") }),
            context(snapshot = null, blockedCode = LiveToolOutcome.STATUS_BLOCKED_PROTECTED, blockedMessage = "微信硬保护"),
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, outcome.status)
        assertEquals(0, confirmations)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun passwordPageRequiresUserAndNeverExecutes() = runBlocking {
        val executor = FakeExecutor()
        var confirmations = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> confirmations++; ConfirmationChoice.APPROVED },
            executor = executor,
        )
        val outcome = bridge.handle(
            call("type", buildJsonObject { put("elementId", 1); put("text", "123456") }),
            context(snapshot = snapshot(hasSensitiveField = true), sensitiveFieldPage = true),
        )
        assertFalse(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_NEEDS_USER, outcome.status)
        assertTrue(outcome.message.contains("密码"))
        assertEquals(0, confirmations)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun readOnlyActionsSkipConfirmationEvenWhenConfirmationSettingsAreOn() = runBlocking {
        val executor = FakeExecutor()
        var confirmations = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> confirmations++; ConfirmationChoice.DENIED },
            executor = executor,
        )
        val scroll = bridge.handle(
            call("scroll", buildJsonObject { put("direction", "down") }),
            context(),
        )
        assertTrue(scroll.ok)
        assertEquals(LiveToolOutcome.STATUS_OK, scroll.status)
        val pressKey = bridge.handle(
            call("press_key", buildJsonObject { put("key", "back") }),
            context(),
        )
        assertTrue(pressKey.ok)
        assertEquals(0, confirmations)
        assertEquals(2, executor.calls.size)
        assertFalse(executor.calls[0].second)
    }

    @Test
    fun editableInputFocusAndTypingSkipConfirmationButSendButtonStillConfirms() = runBlocking {
        val executor = FakeExecutor()
        var confirmations = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> confirmations++; ConfirmationChoice.APPROVED },
            executor = executor,
        )
        val input = RealtimeToolElement(
            id = 1, label = "发送消息", editable = true, clickable = true, source = "tree",
        )
        val send = RealtimeToolElement(
            id = 2, label = "发送", editable = false, clickable = true, source = "tree",
        )
        val chat = context(elements = listOf(input, send))
        val focus = bridge.handle(call("tap", buildJsonObject { put("elementId", 1) }, "c1"), chat)
        assertTrue(focus.message, focus.ok)
        val typing = bridge.handle(
            call("type", buildJsonObject { put("elementId", 1); put("text", "你好") }, "c2"),
            chat,
        )
        assertTrue(typing.message, typing.ok)
        assertEquals("input focus/typing must not require confirmation", 0, confirmations)

        val sent = bridge.handle(call("tap", buildJsonObject { put("elementId", 2) }, "c3"), chat)
        assertTrue(sent.message, sent.ok)
        assertEquals("the actual send button must still require confirmation", 1, confirmations)
        assertEquals(3, executor.calls.size)
    }

    @Test
    fun unknownToolMissingElementAndInvalidSchemaAreRejected() = runBlocking {
        val executor = FakeExecutor()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = executor,
        )
        assertEquals(LiveToolOutcome.STATUS_ERROR, bridge.handle(call("delete_all"), context()).status)
        assertEquals(
            LiveToolOutcome.STATUS_ERROR,
            bridge.handle(call("set_toggle", buildJsonObject { put("value", true) }), context()).status,
        )
        val missingElement = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 99) }),
            context(),
        )
        assertEquals(LiveToolOutcome.STATUS_ERROR, missingElement.status)
        assertTrue(missingElement.message.contains("99"))
        val ocrInput = bridge.handle(
            call("type", buildJsonObject { put("elementId", 2); put("text", "x") }),
            context(elements = listOf(element(id = 2, source = "ocr"))),
        )
        assertEquals(LiveToolOutcome.STATUS_ERROR, ocrInput.status)
        val noSnapshot = bridge.handle(
            call("tap", buildJsonObject { put("x", 100); put("y", 200) }),
            context(snapshot = null),
        )
        assertEquals(LiveToolOutcome.STATUS_ERROR, noSnapshot.status)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun waitIsScreenIndependentOnSelfUiAndSkipsConfirmation() = runBlocking {
        val executor = FakeExecutor()
        var confirmations = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ ->
                confirmations++
                ConfirmationChoice.DENIED
            },
            executor = executor,
        )
        val selfBlocked = context(
            snapshot = null,
            blockedCode = ScreenAccessPolicy.CODE_SELF_APP,
            blockedMessage = "DroidCue 自身界面不会被采集或操作",
        )
        val outcome = bridge.handle(
            RealtimeToolCall("w1", "wait", buildJsonObject { put("ms", 300) }),
            selfBlocked,
        )
        assertTrue(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_OK, outcome.status)
        assertEquals(0, confirmations)
        assertEquals(1, executor.calls.size)
        val call = executor.calls[0].first
        assertEquals("wait", call.name)
        assertEquals(300, call.arguments["ms"]?.jsonPrimitive?.content?.toInt())
        assertNull(outcome.screenSummary)
    }

    @Test
    fun launchAppByAppNameResolvesAndNormalizesPackage() = runBlocking {
        val executor = FakeExecutor()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = executor,
            launchAppResolver = { name ->
                if (name.equals("设置", ignoreCase = true)) {
                    LaunchAppPolicy.Match.Unique("com.android.settings")
                } else {
                    LaunchAppPolicy.Match.NotFound
                }
            },
        )
        val outcome = bridge.handle(
            call("launch_app", buildJsonObject { put("app", "设置") }),
            context(),
        )
        assertTrue(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_OK, outcome.status)
        assertEquals(1, executor.calls.size)
        val executed = executor.calls.single().first
        assertEquals("launch_app", executed.name)
        assertEquals("com.android.settings", executed.arguments["package"]?.jsonPrimitive?.content)
        assertNull(executed.arguments["app"])
    }

    @Test
    fun launchAppByAppNameBlocksProtectedAndSensitiveAfterResolution() = runBlocking {
        val executor = FakeExecutor()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = executor,
            launchAppResolver = { name ->
                when (name) {
                    "微信" -> LaunchAppPolicy.Match.Unique("com.tencent.mm")
                    "支付宝" -> LaunchAppPolicy.Match.Unique("com.eg.android.AlipayGphone")
                    else -> LaunchAppPolicy.Match.NotFound
                }
            },
        )
        val wechat = bridge.handle(call("launch_app", buildJsonObject { put("app", "微信") }), context())
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, wechat.status)
        assertTrue(wechat.message.contains("微信"))
        val alipay = bridge.handle(call("launch_app", buildJsonObject { put("app", "支付宝") }), context())
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_SENSITIVE, alipay.status)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun launchAppByAppNameResolvesSystemDialogAndDirectPackageIsEquallyBlocked() = runBlocking {
        val executor = FakeExecutor()
        val audits = mutableListOf<List<String>>()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = executor,
            launchAppResolver = { name ->
                if (name == "安装程序") LaunchAppPolicy.Match.Unique("com.android.packageinstaller")
                else null
            },
            audit = { actionType, risk, decision, targetPackage ->
                audits += listOf(actionType, risk, decision, targetPackage)
            },
        )
        val byName = bridge.handle(call("launch_app", buildJsonObject { put("app", "安装程序") }), context())
        assertEquals(LiveToolOutcome.STATUS_NEEDS_USER, byName.status)
        assertEquals(ScreenAccessPolicy.CODE_SYSTEM_DIALOG, byName.screenBlockCode)
        assertTrue(byName.message.contains("com.android.packageinstaller"))
        val byPackage = bridge.handle(
            call("launch_app", buildJsonObject { put("package", "com.android.packageinstaller") }),
            context(),
        )
        assertEquals(LiveToolOutcome.STATUS_NEEDS_USER, byPackage.status)
        assertEquals(ScreenAccessPolicy.CODE_SYSTEM_DIALOG, byPackage.screenBlockCode)
        assertTrue(executor.calls.isEmpty())
        assertEquals(2, audits.size)
        // M-07: app-name resolution is system-verified; an unverified direct package is NOT a
        // list-exception bypass and must be audited as unknown.
        assertEquals(listOf("launch_app", "security", "blocked_system_dialog", "com.android.packageinstaller"), audits[0])
        assertEquals(listOf("launch_app", "security", "blocked_system_dialog", "unknown"), audits[1])
    }

    @Test
    fun earlyProtectedAndSensitiveLaunchBlocksCarryStructuredAuditWithoutExecutorCall() = runBlocking {
        val executor = FakeExecutor()
        val audits = mutableListOf<List<String>>()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = executor,
            launchAppResolver = { name ->
                when (name) {
                    "微信" -> LaunchAppPolicy.Match.Unique("com.tencent.mm")
                    "支付宝" -> LaunchAppPolicy.Match.Unique("com.eg.android.AlipayGphone")
                    "设置" -> LaunchAppPolicy.Match.Unique("com.android.settings")
                    else -> LaunchAppPolicy.Match.NotFound
                }
            },
            audit = { actionType, risk, decision, targetPackage ->
                audits += listOf(actionType, risk, decision, targetPackage)
            },
        )
        val wechat = bridge.handle(call("launch_app", buildJsonObject { put("app", "微信") }), context())
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, wechat.status)
        val alipay = bridge.handle(call("launch_app", buildJsonObject { put("app", "支付宝") }), context())
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_SENSITIVE, alipay.status)
        assertTrue(executor.calls.isEmpty())
        assertEquals(2, audits.size)
        val wechatAudit = audits[0]
        assertEquals("launch_app", wechatAudit[0])
        assertEquals("安全设置", wechatAudit[1])
        assertEquals("blocked_protected_app", wechatAudit[2])
        assertEquals("com.tencent.mm", wechatAudit[3])
        assertEquals(4, wechatAudit.size)
        val alipayAudit = audits[1]
        assertEquals("安全设置", alipayAudit[1])
        assertEquals("blocked_sensitive_app", alipayAudit[2])
        assertEquals("com.eg.android.AlipayGphone", alipayAudit[3])

        // Successful path is audited by the executor, not duplicated by the bridge early callback.
        val ok = bridge.handle(call("launch_app", buildJsonObject { put("app", "设置") }), context())
        assertTrue(ok.ok)
        assertEquals(1, executor.calls.size)
        assertEquals(2, audits.size)
        assertEquals("com.android.settings", executor.calls.single().first.arguments["package"]?.jsonPrimitive?.content)
    }

    @Test
    fun launchAppDirectPackageIsCanonicalizedByResolverAndPreservedWhenUnmatched() = runBlocking {
        val executor = FakeExecutor()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = executor,
            launchAppPackageNormalizer = { pkg ->
                LaunchAppPolicy.normalizePackage(
                    pkg,
                    listOf(LaunchAppPolicy.Entry("com.taobao.taobao", "淘宝")),
                )
            },
        )
        val canonical = bridge.handle(
            call("launch_app", buildJsonObject { put("package", "COM.TAOBAO.TAOBAO") }),
            context(),
        )
        assertTrue(canonical.ok)
        assertEquals("com.taobao.taobao", executor.calls.last().first.arguments["package"]?.jsonPrimitive?.content)

        // No launcher entry (e.g. system component) keeps the explicit package unchanged.
        val raw = bridge.handle(
            call("launch_app", buildJsonObject { put("package", "com.system.NoLauncher") }),
            context(),
        )
        assertTrue(raw.ok)
        assertEquals("com.system.NoLauncher", executor.calls.last().first.arguments["package"]?.jsonPrimitive?.content)
    }

    @Test
    fun launchAppByAppNameResolutionFailuresDoNotExecute() = runBlocking {
        val executor = FakeExecutor()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = executor,
            launchAppResolver = { name ->
                when (name) {
                    "不存在" -> LaunchAppPolicy.Match.NotFound
                    "重名" -> LaunchAppPolicy.Match.Ambiguous(listOf("com.example.a", "com.example.b"))
                    else -> null
                }
            },
        )
        val missing = bridge.handle(call("launch_app", buildJsonObject { put("app", "不存在") }), context())
        assertFalse(missing.ok)
        assertTrue(missing.message.contains("找不到应用『不存在』"))
        val ambiguous = bridge.handle(call("launch_app", buildJsonObject { put("app", "重名") }), context())
        assertFalse(ambiguous.ok)
        assertTrue(ambiguous.message.contains("匹配到多个应用『重名』"))
        assertTrue(ambiguous.message.contains("com.example.a"))
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun finishReturnsSummaryWithoutExecutionOrConfirmation() = runBlocking {
        val executor = FakeExecutor()
        var confirmations = 0
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> confirmations++; ConfirmationChoice.DENIED },
            executor = executor,
        )
        val outcome = bridge.handle(
            call("finish", buildJsonObject { put("summary", "已打开设置") }),
            context(),
        )
        assertTrue(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_OK, outcome.status)
        assertEquals("已打开设置", outcome.message)
        assertEquals(0, confirmations)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun l1ExplicitPackageDoesNotMixInDisplayNameMatching() = runBlocking {
        val executor = FakeExecutor()
        val entries = listOf(
            LaunchAppPolicy.Entry("com.example.App", "应用A"),
            LaunchAppPolicy.Entry("com.other.B", "com.example.app"),
        )
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = executor,
            launchAppPackageNormalizer = { pkg -> LaunchAppPolicy.normalizePackage(pkg, entries) },
        )
        val outcome = bridge.handle(
            call("launch_app", buildJsonObject { put("package", "COM.EXAMPLE.APP") }),
            context(),
        )
        assertTrue(outcome.ok)
        assertEquals("com.example.App", executor.calls.single().first.arguments["package"]?.jsonPrimitive?.content)
    }

    @Test
    fun m7AuditUsesFixedTemplateWithoutFreeTextOrUrlAndDoesNotDuplicateSuccess() = runBlocking {
        val lines = mutableListOf<String>()
        val fakeExecutor = FakeExecutor()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = fakeExecutor,
            audit = { actionType, risk, decision, targetPackage ->
                lines += LiveLog.auditLine(actionType, risk, decision, targetPackage)
            },
        )
        val waitOutcome = bridge.handle(
            RealtimeToolCall(
                "c1",
                "wait_for",
                buildJsonObject {
                    put("snapshotId", "A1")
                    put("text", "用户隐私 com.tencent.mm token=TOPSECRET")
                },
            ),
            context(),
        )
        assertFalse(waitOutcome.ok)
        assertEquals(1, lines.size)
        val waitLine = lines.single()
        assertTrue(waitLine.contains("action=wait_for"))
        assertTrue(waitLine.contains("label=等待文字出现"))
        assertTrue(waitLine.contains("decision=blocked_protected_app"))
        assertTrue(waitLine.contains("risk="))
        assertTrue(waitLine.contains("target=com.example.app"))
        assertFalse(waitLine.contains("用户隐私"))
        assertFalse(waitLine.contains("TOPSECRET"))
        assertFalse(waitLine.contains("com.tencent.mm"))

        lines.clear()
        val urlOutcome = bridge.handle(
            RealtimeToolCall(
                "c2",
                "open_url",
                buildJsonObject { put("url", "weixin://dl/chat?secret=URLSECRET") },
            ),
            context(),
        )
        assertFalse(urlOutcome.ok)
        assertEquals(1, lines.size)
        val urlLine = lines.single()
        assertTrue(urlLine.contains("action=open_url"))
        assertTrue(urlLine.contains("label=打开链接"))
        assertTrue(urlLine.contains("decision=blocked_protected_app"))
        assertTrue(urlLine.contains("target=com.tencent.mm"))
        assertFalse(urlLine.contains("URLSECRET"))
        assertFalse(urlLine.contains("weixin://"))

        // Success path is audited by the executor, never duplicated by the bridge, and its fixed
        // structured line contains no control names/free text.
        lines.clear()
        val okOutcome = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 1) }),
            context(elements = listOf(element(label = "机密控件名"))),
        )
        assertTrue(okOutcome.ok)
        assertTrue(fakeExecutor.calls.isNotEmpty())
        assertTrue(lines.isEmpty())
        val successLine = LiveLog.auditLine("tap", "只读", "approved_by_user", "com.example.app")
        assertTrue(successLine.contains("action=tap"))
        assertTrue(successLine.contains("label=点击"))
        assertTrue(successLine.contains("risk=只读"))
        assertTrue(successLine.contains("decision=approved_by_user"))
        assertTrue(successLine.contains("target=com.example.app"))
        assertFalse(successLine.contains("机密控件名"))
    }

    @Test
    fun m8BlockedAuditUsesDedicatedBlockedPackageWhenSnapshotCleared() = runBlocking {
        val audits = mutableListOf<List<String>>()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = FakeExecutor(),
            audit = { actionType, risk, decision, targetPackage ->
                audits += listOf(actionType, risk, decision, targetPackage)
            },
        )
        val blocked = context(
            snapshot = null,
            blockedCode = LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
            blockedMessage = "当前应用受保护",
            blockedPackageName = "com.tencent.mm",
        )
        val outcome = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 1) }),
            blocked,
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_PROTECTED, outcome.status)
        assertEquals(1, audits.size)
        assertEquals("com.tencent.mm", audits.single()[3])
        assertEquals("blocked_protected_app", audits.single()[2])
        assertEquals("tap", audits.single()[0])
        assertEquals("com.tencent.mm", outcome.blockedPackageName)
    }

    @Test
    fun m8OldQueuedOrdinarySnapshotNeverMisattributesBlockedAudit() = runBlocking {
        val audits = mutableListOf<List<String>>()
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.DENIED },
            executor = FakeExecutor(),
            audit = { actionType, risk, decision, targetPackage ->
                audits += listOf(actionType, risk, decision, targetPackage)
            },
        )
        val staleBatchContext = context(
            snapshot = snapshot(packageName = "com.example.oldapp"),
            blockedCode = LiveToolOutcome.STATUS_BLOCKED_SENSITIVE,
            blockedMessage = "敏感 App",
            blockedPackageName = "com.eg.android.AlipayGphone",
        )
        val outcome = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 1) }),
            staleBatchContext,
        )
        assertEquals(LiveToolOutcome.STATUS_BLOCKED_SENSITIVE, outcome.status)
        assertEquals(1, audits.size)
        assertEquals("com.eg.android.AlipayGphone", audits.single()[3])
        assertEquals("blocked_sensitive_app", audits.single()[2])
        assertFalse(audits.single().contains("com.example.oldapp"))
    }

    @Test
    fun staleSnapshotFromExecutorPropagatesFreshSummaryAndRetryableFlag() = runBlocking {
        val executor = FakeExecutor()
        val fresh = snapshot(summary = "[界面快照] snapshot_id=A9")
        executor.result = LiveExecutionResult(
            ok = false,
            status = LiveToolOutcome.STATUS_SNAPSHOT_STALE,
            message = "界面已变化，未执行动作。",
            screenSummary = fresh.summary,
            screenSnapshot = fresh,
        )
        val bridge = LiveToolBridge(
            safetyGate = SafetyGate(),
            awaitConfirmation = { _, _ -> ConfirmationChoice.APPROVED },
            executor = executor,
        )
        val outcome = bridge.handle(
            call("tap", buildJsonObject { put("elementId", 1) }),
            context(),
        )
        assertFalse(outcome.ok)
        assertEquals(LiveToolOutcome.STATUS_SNAPSHOT_STALE, outcome.status)
        assertTrue(outcome.retryable)
        assertEquals(fresh.summary, outcome.screenSummary)
        assertSame(fresh, outcome.screenSnapshot)
        val response = outcome.toFunctionResponse()["response"]!!.jsonObject
        assertEquals("snapshot_stale", response["status"]!!.jsonPrimitive.content)
        assertEquals("true", response["retryable"]!!.jsonPrimitive.content)
        assertNotNull(response["screen_summary"])
    }
}
