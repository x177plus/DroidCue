package dev.droidcue.app

import android.app.Application
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ElementBounds
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.InputActionPolicy
import dev.droidcue.app.accessibility.LiveTargetScope
import dev.droidcue.app.accessibility.PageContextEvidence
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.SelectorTargetResolver
import dev.droidcue.app.accessibility.TargetLookupStatus
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.agent.AgentEngine
import dev.droidcue.app.agent.AgentTaskBudget
import dev.droidcue.app.agent.WorkflowAiRepairRunner
import dev.droidcue.app.agent.WorkflowRepairActionFact
import dev.droidcue.app.agent.WorkflowRepairOutcome
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.agent.WorkflowRepairVerifyContext
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.RunRecord
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.perception.RecognizedText
import dev.droidcue.app.perception.SnapshotOcrEnricher
import dev.droidcue.app.perception.TextRecognizer
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchDecision
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.DispatchDenyResultPolicy
import dev.droidcue.app.execution.DispatchOutcomePolicy
import dev.droidcue.app.execution.DispatchPhase
import dev.droidcue.app.execution.LiveWindowObservation
import dev.droidcue.app.execution.RelockController
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelProvider
import dev.droidcue.app.provider.ModelToolCall
import dev.droidcue.app.provider.ModelTurn
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.provider.ToolSpec
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.safety.WorkflowRepairOriginalRisk
import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.task.McpSubmitResult
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.workflow.ActiveRunState
import dev.droidcue.app.workflow.AiRepairDraftBuilder
import dev.droidcue.app.workflow.AiRepairRecordCodec
import dev.droidcue.app.workflow.RepairableFailureKind
import dev.droidcue.app.workflow.RunStart
import dev.droidcue.app.workflow.WorkflowFallbackResolution
import dev.droidcue.app.workflow.WorkflowFallbackSession
import dev.droidcue.app.workflow.WorkflowRepairVerifyPolicy
import dev.droidcue.app.workflow.WorkflowRunner
import dev.droidcue.app.workflow.WorkflowTargetLookup
import dev.droidcue.app.workflow.WorkflowTargetPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * FR-W16 round-3 integration tests using the REAL production path:
 * WorkflowRunner -> WorkflowFallbackSession -> AgentEngine.repair -> WorkflowRepairLoopController
 * -> AgentEngine.executeTool -> real AppDatabase SQLite (run_steps/task_steps) -> TaskEngine.
 * Only the Android accessibility platform boundary (fake DroidCueAccessibilityService) and the
 * model provider are replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FrW16Round3IntegrationTest {
    companion object {
        private var securityProviderNames: Set<String> = emptySet()

        @org.junit.BeforeClass
        @JvmStatic
        fun captureSecurityProviders() {
            securityProviderNames = java.security.Security.getProviders().map { it.name }.toSet()
        }

        @org.junit.AfterClass
        @JvmStatic
        fun restoreSecurityProviders() {
            // Robolectric installs Conscrypt/BC providers globally; restore JVM providers so pure
            // JVM TLS tests later in the same worker exercise the production JDK provider path.
            java.security.Security.getProviders()
                .map { it.name }
                .filter { it !in securityProviderNames }
                .forEach { java.security.Security.removeProvider(it) }
        }
    }

    private val createdServices = mutableListOf<DroidCueAccessibilityService>()
    private val createdScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
        createdScopes.forEach { runCatching { it.cancel() } }
        createdServices.forEach { svc ->
            runCatching { svc.testClockOverride = null }
        }
    }

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private fun element(
        id: Int,
        text: String = "",
        description: String = "",
        viewId: String = "",
        className: String = "android.widget.TextView",
        bounds: String? = "10,10,90,90",
        clickable: Boolean = true,
        editable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        scrollable: Boolean = false,
        packageName: String = "com.android.settings",
        source: String = "tree",
        formContext: String = "",
    ): ScreenElement = ScreenElement(
        id = id,
        text = text,
        description = description,
        hint = "",
        viewId = viewId,
        className = className,
        bounds = bounds?.split(",")?.map { it.toInt() }?.let {
            if (it.size == 4) android.graphics.Rect(it[0], it[1], it[2], it[3]) else null
        },
        clickable = clickable,
        longClickable = false,
        scrollable = scrollable,
        editable = editable,
        checkable = checkable,
        checked = checked,
        enabled = true,
        packageName = packageName,
        source = source,
        formContext = formContext,
    )

    private fun snapshot(
        id: String = "s1",
        packageName: String = "com.android.settings",
        pageText: String = "",
        elements: List<ScreenElement> = emptyList(),
        fingerprint: String = "fp-$id",
        windowIdentity: String = "id=1|title=Main|class=MainActivity",
        windowPackages: List<String> = listOf(packageName),
        secureBlocked: Boolean = false,
        secureProbed: Boolean = true,
        contentVersion: Long = 1L,
        windowVersion: Long = 1L,
        screenshotBase64: String? = null,
        screenshotWidth: Int = 0,
        screenshotHeight: Int = 0,
    ): UiSnapshot = UiSnapshot(
        id = id,
        packageName = packageName,
        windowPackages = windowPackages,
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = elements.map { e ->
            if (e.windowIdentity.isBlank()) e.copy(windowIdentity = windowIdentity) else e
        },
        pageText = pageText,
        fingerprint = fingerprint,
        busy = false,
        hasSensitiveField = false,
        screenshotBase64 = screenshotBase64,
        screenshotWidth = screenshotWidth,
        screenshotHeight = screenshotHeight,
        secureBlocked = secureBlocked,
        secureProbed = secureProbed,
        windowVersion = windowVersion,
        contentVersion = contentVersion,
        windowIdentity = windowIdentity,
    )

    class FakeAccessibilityService : DroidCueAccessibilityService() {
        @Volatile
        var current: UiSnapshot = UiSnapshot(
            id = "boot", packageName = "", windowPackages = emptyList(), width = 1000, height = 1000,
            rotation = 0, timestamp = 0, elements = emptyList(), pageText = "", fingerprint = "",
            busy = false, hasSensitiveField = false,
        )
        @Volatile var captureOverride: (() -> CaptureResult)? = null
        @Volatile var onCapture: (() -> Unit)? = null
        val actions = CopyOnWriteArrayList<String>()
        val dispatchedActions = CopyOnWriteArrayList<String>()
        val captureCount = java.util.concurrent.atomic.AtomicInteger(0)
        val screenshotCaptureCount = java.util.concurrent.atomic.AtomicInteger(0)
        val scrollConstraintCalls = CopyOnWriteArrayList<String>()
        @Volatile var liveSwipeTargetsAfterOverlay: (() -> List<dev.droidcue.app.safety.RiskTarget>)? = null
        @Volatile var liveScopeOverride: ((Selector?) -> LiveTargetScope?)? = null
        @Volatile var actionFailure: ((String) -> ActionResult.Failure?)? = null
        @Volatile var packageSwitchOnTap: String? = null
        @Volatile var inputTextOverride: String? = null
        @Volatile var afterTap: (() -> Unit)? = null
        @Volatile var afterTapAt: (() -> Unit)? = null
        @Volatile var afterLaunch: (() -> Unit)? = null
        @Volatile var afterReturnToForeground: (() -> Unit)? = null
        @Volatile var toggleNoOp: Boolean = false
        @Volatile var locked: Boolean = false
        /** Simulates a real service post-dispatch readback safety block after ACTION_SET_TEXT. */
        @Volatile var typePostDispatchBlock: ActionResult? = null
        /** Simulates a real service internal toggle readback abort after the click was accepted. */
        @Volatile var toggleReadbackAbort: ActionResult? = null
        /** Test hook invoked after the toggle click is accepted and before the readback result returns. */
        @Volatile var afterSetToggleDispatch: (() -> Unit)? = null
        /** When true, the accepted toggle click changes state only when the test updates the snapshot. */
        @Volatile var deferToggleStateChange: Boolean = false
        /** Evaluates a real POST_VERIFY guard state at the readback boundary using the real guard. */
        @Volatile var toggleReadbackGuardState: ((ActionDispatchGuard?) -> DispatchCheckState)? = null

        override fun isConnected(): Boolean = true
        override fun isDeviceLocked(): Boolean = locked
        override fun protectedVisiblePackage(): String? = null
        override fun sensitiveVisiblePackage(): String? = null
        override fun currentForegroundPackage(): String = current.packageName

        override suspend fun captureSnapshot(
            includeScreenshot: Boolean,
            skipScreenshot: Boolean,
            screenshotMaxSide: Int,
            blockSelfPackage: String?,
            deadlineElapsedMs: Long?,
        ): CaptureResult {
            captureCount.incrementAndGet()
            if (includeScreenshot && !skipScreenshot) screenshotCaptureCount.incrementAndGet()
            if (locked) {
                return CaptureResult.Blocked(
                    current.packageName,
                    dev.droidcue.app.safety.ScreenAccessPolicy.CODE_DEVICE_LOCKED,
                    "设备已锁屏，DroidCue 已暂停读取画面、界面与操作。",
                )
            }
            onCapture?.invoke()
            captureOverride?.let { return it() }
            return CaptureResult.Ok(current)
        }

        override suspend fun resolveLiveTargetScope(selector: Selector?): LiveTargetScope {
            liveScopeOverride?.invoke(selector)?.let { return it }
            val snap = current
            val elements = snap.elements
            val lookup = if (selector == null) WorkflowTargetLookup.NotFound
            else WorkflowTargetPolicy.resolveTreeTarget(elements, selector)
            val status = when (lookup) {
                is WorkflowTargetLookup.Found -> TargetLookupStatus.FOUND
                WorkflowTargetLookup.NotFound -> TargetLookupStatus.NOT_FOUND
                WorkflowTargetLookup.Ambiguous -> TargetLookupStatus.AMBIGUOUS
            }
            val target = (lookup as? WorkflowTargetLookup.Found)?.target
            return LiveTargetScope(
                status, target, elements, snap.packageName, snap.windowVersion, snap.contentVersion,
                snap.windowIdentity,
            )
        }

        override suspend fun observePageContextEvidence(
            expectedPackage: String,
            target: ElementTargetSpec?,
        ): PageContextEvidence? {
            val snap = current
            if (expectedPackage.isNotBlank() && snap.packageName != expectedPackage) return null
            return pageContextEvidence(snap.packageName, snap.elements, target, true)
        }

        override fun observeLiveWindowIdentity(expectedPackage: String): LiveWindowObservation? {
            val snap = current
            if (expectedPackage.isNotBlank() && snap.packageName != expectedPackage) return null
            return LiveWindowObservation(
                snap.packageName,
                snap.windowIdentity.ifBlank { "id=1|title=Main|class=MainActivity" },
            )
        }

        private fun guardFailure(guard: dev.droidcue.app.execution.ActionDispatchGuard?): ActionResult? {
            if (guard?.isCancelled?.invoke() == true) {
                return ActionResult.Failure("动作已取消，未派发。", cancelled = true)
            }
            if (guard?.isBudgetExpired?.invoke() == true) {
                return ActionResult.Failure("任务超时，未派发。", cancelled = true)
            }
            return null
        }

        private fun recordDispatch(kind: String, guard: dev.droidcue.app.execution.ActionDispatchGuard?): ActionResult? {
            actions += kind
            actionFailure?.invoke(kind)?.let { return it }
            guardFailure(guard)?.let { return it }
            guard?.onDispatched?.invoke()
            dispatchedActions += kind
            return null
        }

        private fun updateElement(id: Int?, transform: (ScreenElement) -> ScreenElement) {
            val snap = current
            val updated = snap.elements.map { if (it.id == id) transform(it) else it }
            current = snap.copy(
                elements = updated,
                fingerprint = "fp-after-$id-${snap.elements.size}-${updated.sumOf { it.text.length }}",
                contentVersion = snap.contentVersion + 1,
            )
        }

        override suspend fun performTapElement(
            selector: Selector,
            expectedFingerprint: String?,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            recordDispatch("tapElement:${selector.display}", guard)?.let { return it }
            afterTap?.invoke()
            packageSwitchOnTap?.let { pkg ->
                val snap = current
                val wid = "id=2|title=$pkg|class=Activity"
                current = snap.copy(
                    packageName = pkg, windowPackages = listOf(pkg),
                    windowIdentity = wid,
                    elements = snap.elements.map { it.copy(packageName = pkg, windowIdentity = wid) },
                    fingerprint = "fp-$pkg",
                    contentVersion = snap.contentVersion + 1,
                )
            }
            return ActionResult.Success("已点击 ${selector.display}", dispatched = true)
        }

        override suspend fun performTapElement(
            element: ScreenElement,
            preferGesture: Boolean,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            recordDispatch("tap:${element.text}", guard)?.let { return it }
            afterTap?.invoke()
            packageSwitchOnTap?.let { pkg ->
                val snap = current
                val wid = "id=2|title=$pkg|class=Activity"
                current = snap.copy(
                    packageName = pkg, windowPackages = listOf(pkg),
                    windowIdentity = wid,
                    elements = snap.elements.map { it.copy(packageName = pkg, windowIdentity = wid) },
                    fingerprint = "fp-$pkg",
                    contentVersion = snap.contentVersion + 1,
                )
            }
            return ActionResult.Success("已点击 ${element.readableName}", dispatched = true)
        }

        override suspend fun performSetToggle(
            element: ScreenElement,
            expectedChecked: Boolean,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            if (toggleNoOp) {
                return ActionResult.Success("已是目标状态", dispatched = false, noOp = true)
            }
            val live = current.elements.firstOrNull { it.id == element.id } ?: element
            if (live.checked == expectedChecked) {
                return ActionResult.Success("已是目标状态", dispatched = false, noOp = true)
            }
            recordDispatch("set_toggle:${live.text}:$expectedChecked", guard)?.let { return it }
            afterSetToggleDispatch?.invoke()
            toggleReadbackAbort?.let { return it }
            toggleReadbackGuardState?.let { buildState ->
                val decision = ActionDispatchPolicy.evaluate(buildState(guard))
                if (decision is DispatchDecision.Deny) {
                    return DispatchOutcomePolicy.withDispatchFact(
                        DispatchDenyResultPolicy.toActionResult(decision),
                        dispatched = true,
                    )
                }
            }
            if (deferToggleStateChange) {
                return ActionResult.Success("已设置开关（等待生效）", dispatched = true)
            }
            updateElement(element.id) { it.copy(checked = expectedChecked) }
            val snap = current
            current = snap.copy(
                pageText = "${live.text} ${if (expectedChecked) "已开启" else "已关闭"}",
                fingerprint = "fp-toggle-$expectedChecked",
                contentVersion = snap.contentVersion + 1,
            )
            return ActionResult.Success("已设置开关", dispatched = true)
        }

        override suspend fun performTapAt(
            x: Float,
            y: Float,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            approvedTargets: List<ElementTargetSpec>?,
            requireUnidentifiedPoint: Boolean,
            secureState: SecureScreenState,
        ): ActionResult {
            recordDispatch("tapAt:$x,$y", guard)?.let { return it }
            afterTapAt?.invoke()
            return ActionResult.Success("已点击坐标", dispatched = true)
        }

        override suspend fun performLongPress(
            selector: Selector,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            secureState: SecureScreenState,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            recordDispatch("longPressSelector", guard)?.let { return it }
            return ActionResult.Success("已长按", dispatched = true)
        }

        override suspend fun performLongPress(
            element: ScreenElement,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            secureState: SecureScreenState,
            preferGesture: Boolean,
            approvedTargets: List<ElementTargetSpec>,
            gestureApproved: Boolean,
        ): ActionResult {
            recordDispatch("longPress:${element.text}", guard)?.let { return it }
            return ActionResult.Success("已长按", dispatched = true)
        }

        override suspend fun performLongPressAt(
            x: Float,
            y: Float,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            approvedTargets: List<ElementTargetSpec>?,
            requireUnidentifiedPoint: Boolean,
            secureState: SecureScreenState,
        ): ActionResult {
            recordDispatch("longPressAt:$x,$y", guard)?.let { return it }
            return ActionResult.Success("已长按坐标", dispatched = true)
        }

        override suspend fun performSwipe(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            durationMs: Long,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            secureState: SecureScreenState,
            expectedSwipeTargets: List<dev.droidcue.app.safety.SwipeTargetIdentity>?,
            requireUnidentifiedPath: Boolean,
        ): ActionResult {
            scrollConstraintCalls += "swipe:expected=${expectedSwipeTargets?.size}:require=$requireUnidentifiedPath"
            if (expectedSwipeTargets != null || requireUnidentifiedPath) {
                val live = liveSwipeTargetsAfterOverlay?.invoke()
                if (live != null) {
                    val constraint = dev.droidcue.app.execution.SwipePathConstraint(
                        x1, y1, x2, y2, expectedSwipeTargets, requireUnidentifiedPath,
                    )
                    if (dev.droidcue.app.execution.DispatchConstraintPolicy.swipeSatisfied(constraint, live) == false) {
                        return ActionResult.Failure(
                            "snapshot_stale：滑动路径触达控件与批准评估不一致，未执行动作", stale = true,
                        )
                    }
                }
            }
            recordDispatch("swipe", guard)?.let { return it }
            return ActionResult.Success("已滑动", dispatched = true)
        }

        override suspend fun performScroll(
            direction: String,
            selector: Selector?,
            element: ScreenElement?,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            secureState: SecureScreenState,
            expectedSwipeTargets: List<dev.droidcue.app.safety.SwipeTargetIdentity>?,
            requireUnidentifiedPath: Boolean,
        ): ActionResult {
            scrollConstraintCalls += "scroll:$direction:expected=${expectedSwipeTargets?.size}:require=$requireUnidentifiedPath"
            if (expectedSwipeTargets != null || requireUnidentifiedPath) {
                val live = liveSwipeTargetsAfterOverlay?.invoke()
                if (live != null) {
                    val constraint = dev.droidcue.app.execution.SwipePathConstraint(
                        500f, 700f, 500f, 300f, expectedSwipeTargets, requireUnidentifiedPath,
                    )
                    if (dev.droidcue.app.execution.DispatchConstraintPolicy.swipeSatisfied(constraint, live) == false) {
                        return ActionResult.Failure(
                            "snapshot_stale：滚动路径触达控件与批准评估不一致，未执行动作", stale = true,
                        )
                    }
                }
            }
            recordDispatch("scroll:$direction:${element?.text.orEmpty()}", guard)?.let { return it }
            return ActionResult.Success("已滚动", dispatched = true)
        }

        override suspend fun performTypeText(
            selector: Selector,
            text: String,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
        ): ActionResult {
            recordDispatch("typeSelector:$text", guard)?.let { return it }
            return ActionResult.Success("已输入文本", dispatched = true)
        }

        override suspend fun performTypeText(
            element: ScreenElement,
            text: String,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
        ): ActionResult {
            recordDispatch("type:${element.id}:$text", guard)?.let { return it }
            typePostDispatchBlock?.let { return it }
            val actual = inputTextOverride ?: text
            updateElement(element.id) { it.copy(text = actual) }
            val snap = current
            current = snap.copy(
                pageText = if (snap.pageText.isBlank()) actual else "${snap.pageText}\n$actual",
                fingerprint = "${snap.fingerprint}-type",
                contentVersion = snap.contentVersion + 1,
            )
            return ActionResult.Success("已输入文本", dispatched = true)
        }

        override suspend fun performClearText(
            selector: Selector,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
        ): ActionResult {
            recordDispatch("clearSelector", guard)?.let { return it }
            return ActionResult.Success("已清空文本", dispatched = true)
        }

        override suspend fun performClearText(
            element: ScreenElement,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
        ): ActionResult {
            val live = current.elements.firstOrNull { it.id == element.id } ?: element
            if (live.text.isEmpty()) {
                return ActionResult.Success("已清空文本", dispatched = false, noOp = true)
            }
            recordDispatch("clear:${element.id}", guard)?.let { return it }
            updateElement(element.id) { it.copy(text = "") }
            return ActionResult.Success("已清空文本", dispatched = true)
        }

        override suspend fun performGlobalAction(
            key: String,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
        ): ActionResult {
            recordDispatch("key:$key", guard)?.let { return it }
            return ActionResult.Success("已执行按键 $key", dispatched = true)
        }

        override suspend fun returnToForeground(
            packageName: String,
            timeoutMs: Long,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
            deadlineElapsedMs: Long?,
        ): Boolean {
            if (current.packageName != packageName) {
                val snap = current
                val wid = "id=3|title=$packageName|class=Activity"
                current = snap.copy(
                    packageName = packageName,
                    windowPackages = listOf(packageName),
                    windowIdentity = wid,
                    elements = snap.elements.map { it.copy(packageName = packageName, windowIdentity = wid) },
                )
            }
            afterReturnToForeground?.invoke()
            return true
        }

        override suspend fun launchApp(
            packageName: String,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
        ): ActionResult {
            recordDispatch("launch:$packageName", guard)?.let { return it }
            val snap = current
            val wid = "id=3|title=$packageName|class=Activity"
            current = snap.copy(
                id = "snap-$packageName",
                packageName = packageName,
                windowPackages = listOf(packageName),
                windowIdentity = wid,
                elements = snap.elements.map { it.copy(packageName = packageName, windowIdentity = wid) },
                fingerprint = "fp-$packageName",
                contentVersion = snap.contentVersion + 1,
            )
            afterLaunch?.invoke()
            return ActionResult.Success("已启动 $packageName", dispatched = true)
        }

        override suspend fun openUrl(
            url: String,
            guard: dev.droidcue.app.execution.ActionDispatchGuard?,
        ): ActionResult {
            recordDispatch("openUrl:$url", guard)?.let { return it }
            return ActionResult.Success("已打开链接", dispatched = true)
        }
    }

    class ScriptedProvider(
        private val script: List<suspend () -> ModelDecision>,
    ) : ModelProvider {
        override val displayName: String = "scripted"
        private var index = 0
        val turns = CopyOnWriteArrayList<ModelTurn>()
        val offeredTools = CopyOnWriteArrayList<List<String>>()

        override suspend fun decide(
            systemPrompt: String,
            turn: ModelTurn,
            tools: List<ToolSpec>,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): ModelDecision {
            turns += turn
            offeredTools += tools.map { it.name }
            val next = script.getOrNull(index) ?: script.lastOrNull() ?: { ModelDecision(null, emptyList()) }
            index++
            return next()
        }

        override suspend fun complete(
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            maxOutputTokens: Int?,
            onDelta: ((String) -> Unit)?,
        ): String = error("unused")
    }

    private class FixedTextRecognizer(
        private val result: RecognizedText,
    ) : TextRecognizer {
        override val available: Boolean = true
        var calls = 0
        override suspend fun recognize(
            imageJpeg: ByteArray,
            width: Int,
            height: Int,
            deadlineElapsedMs: Long?,
        ): List<RecognizedText> {
            calls++
            return listOf(result)
        }
    }

    private class NoRelock : RelockController {
        override fun isAdminActive(): Boolean = false
        override fun lockNow(): Boolean = false
    }

    private data class Harness(
        val db: AppDatabase,
        val settings: SettingsStore,
        val confirmation: ConfirmationManager,
        val gate: ExecutionGate,
        val service: FakeAccessibilityService,
        val providerFactory: ProviderFactory,
        val agent: AgentEngine,
        val runner: WorkflowRunner,
        val taskEngine: TaskEngine? = null,
    )

    private fun harness(
        provider: ModelProvider,
        clock: (() -> Long)? = null,
        withTaskEngine: Boolean = false,
        customRepairRunner: WorkflowAiRepairRunner? = null,
        pause: suspend (Long) -> Unit = { delay(it) },
        snapshotOcr: SnapshotOcrEnricher? = null,
    ): Harness {
        val context = app()
        val db = AppDatabase(context)
        val settings = SettingsStore(context)
        val elapsedClock: () -> Long = if (clock != null) {
            clock
        } else {
            val started = System.nanoTime()
            val now: () -> Long = { 1_000L + (System.nanoTime() - started) / 1_000_000L }
            now
        }
        val confirmation = ConfirmationManager(clock = elapsedClock)
        val gate = ExecutionGate()
        val secure = SecureStore(context)
        val lockManager = LockCredentialManager(context, secure, settings, db)
        val unlock = UnlockExecutor(context, lockManager)
        val service = Robolectric.buildService(FakeAccessibilityService::class.java).create().get()
        createdServices += service
        DroidCueAccessibilityService.setInstanceForTest(service)
        val factory = object : ProviderFactory(secure) {
            override fun create(settings: AppSettings): ModelProvider = provider
        }
        val agent = AgentEngine(
            settings, secure, SafetyGate(), factory, snapshotOcr,
            elapsedClock = elapsedClock,
            pause = pause,
        )
        val runner = WorkflowRunner(
            context = context,
            db = db,
            settingsStore = settings,
            safetyGate = SafetyGate(),
            confirmationManager = confirmation,
            executionGate = gate,
            unlockExecutor = unlock,
            snapshotOcr = snapshotOcr,
            relockController = NoRelock(),
            repairRunner = customRepairRunner ?: agent,
            elapsedClock = elapsedClock,
            pause = pause,
        )
        val taskEngine = if (withTaskEngine) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            createdScopes += scope
            TaskEngine(
                context = context,
                db = db,
                settingsStore = settings,
                confirmationManager = confirmation,
                agentEngine = agent,
                executionGate = gate,
                scope = scope,
                workflowRunner = runner,
            ).also { engine ->
                runner.onRunFinalized = { engine.requestMcpQueueDrain() }
                runner.onDismissed = { engine.requestMcpQueueDrain() }
                gate.onReleased = { engine.requestMcpQueueDrain() }
            }
        } else {
            null
        }
        return Harness(db, settings, confirmation, gate, service, factory, agent, runner, taskEngine)
    }

    private fun workflow(
        name: String = "测试流程",
        steps: List<WorkflowStep>,
        policy: WorkflowPolicy = WorkflowPolicy(aiFallback = true),
    ): WorkflowDefinition = WorkflowDefinition(
        id = "wf_test_${name.hashCode()}",
        name = name,
        steps = steps,
        policy = policy,
    )

    private fun runWorkflowWithConfirmations(
        h: Harness,
        workflow: WorkflowDefinition,
        manualRun: dev.droidcue.app.data.ManualRepeatSpec = dev.droidcue.app.data.ManualRepeatSpec(),
        recordRun: Boolean = true,
        maxDurationMs: Long? = null,
        onConfirmation: (ConfirmationRequest) -> ConfirmationChoice = { ConfirmationChoice.APPROVED },
    ): Pair<ActiveRunState, List<ConfirmationRequest>> = runBlocking {
        val requests = CopyOnWriteArrayList<ConfirmationRequest>()
        val approver = launch(Dispatchers.Default) {
            h.confirmation.pending.filterNotNull().collect { req ->
                requests += req
                delay(5)
                when (onConfirmation(req)) {
                    ConfirmationChoice.APPROVED -> h.confirmation.approve(instanceId = req.instanceId)
                    ConfirmationChoice.DENIED -> h.confirmation.deny(instanceId = req.instanceId)
                    ConfirmationChoice.TAKE_OVER -> h.confirmation.takeOver(instanceId = req.instanceId)
                    ConfirmationChoice.CANCELLED -> h.confirmation.cancelInstance(req.instanceId)
                    ConfirmationChoice.TIMEOUT -> Unit
                }
            }
        }
        val finished = CompletableDeferred<ActiveRunState>()
        val start = h.runner.run(
            workflow = workflow,
            manualRun = manualRun,
            recordRun = recordRun,
            onFinished = { finished.complete(it) },
            maxDurationMs = maxDurationMs,
        )
        assertTrue("unexpected run start: $start", start is RunStart.Started)
        val state = withTimeout(30_000) { finished.await() }
        approver.cancel()
        state to requests.toList()
    }

    private fun tapCall(snapshotId: String = "s1", elementId: Int = 1, id: String = "tap_$elementId"): ModelToolCall =
        ModelToolCall(
            id = id,
            name = "tap",
            arguments = buildJsonObject {
                put("snapshotId", snapshotId)
                put("elementId", elementId)
            },
        )

    private fun finishCall(summary: String = "已修复", evidence: String? = null): ModelToolCall =
        ModelToolCall(
            id = "finish_1",
            name = "finish",
            arguments = buildJsonObject {
                put("summary", summary)
                if (evidence != null) put("evidence", evidence)
            },
        )

    private fun typeCall(snapshotId: String = "s1", elementId: Int = 1, id: String = "type_$elementId"): ModelToolCall =
        ModelToolCall(
            id = id,
            name = "type",
            arguments = buildJsonObject {
                put("snapshotId", snapshotId)
                put("elementId", elementId)
            },
        )

    private fun launchCall(packageName: String, id: String = "launch_1"): ModelToolCall =
        ModelToolCall(
            id = id,
            name = "launch_app",
            arguments = buildJsonObject { put("package", packageName) },
        )

    private fun setToggleCall(
        snapshotId: String = "s1",
        elementId: Int = 1,
        value: Boolean = true,
        id: String = "toggle_$elementId",
    ): ModelToolCall = ModelToolCall(
        id = id,
        name = "set_toggle",
        arguments = buildJsonObject {
            put("snapshotId", snapshotId)
            put("elementId", elementId)
            put("value", value)
        },
    )

    private fun waitCall(ms: Int = 100, id: String = "wait_1"): ModelToolCall =
        ModelToolCall(
            id = id,
            name = "wait",
            arguments = buildJsonObject { put("ms", ms) },
        )

    private fun waitForCall(
        snapshotId: String = "s1",
        text: String,
        timeoutMs: Int = 1000,
        id: String = "wait_for_1",
    ): ModelToolCall = ModelToolCall(
        id = id,
        name = "wait_for",
        arguments = buildJsonObject {
            put("snapshotId", snapshotId)
            put("text", text)
            put("timeoutMs", timeoutMs)
        },
    )

    /** Builds the real production post-dispatch guard result (policy → deny conversion → fact merge). */
    private fun postVerifyGuardAction(
        state: DispatchCheckState,
        dispatched: Boolean = true,
    ): ActionResult {
        val deny = ActionDispatchPolicy.evaluate(state) as? DispatchDecision.Deny
            ?: error("expected a dispatch deny for $state")
        return DispatchOutcomePolicy.withDispatchFact(
            DispatchDenyResultPolicy.toActionResult(deny),
            dispatched = dispatched,
        )
    }

    private fun pressKeyCall(key: String = "back", id: String = "key_1"): ModelToolCall =
        ModelToolCall(
            id = id,
            name = "press_key",
            arguments = buildJsonObject { put("key", key) },
        )

    private fun startApprover(
        h: Harness,
        onConfirmation: (ConfirmationRequest) -> ConfirmationChoice = { ConfirmationChoice.APPROVED },
    ): Pair<CoroutineScope, CopyOnWriteArrayList<ConfirmationRequest>> {
        val requests = CopyOnWriteArrayList<ConfirmationRequest>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        createdScopes += scope
        scope.launch {
            h.confirmation.pending.filterNotNull().collect { req ->
                requests += req
                delay(5)
                when (onConfirmation(req)) {
                    ConfirmationChoice.APPROVED -> h.confirmation.approve(instanceId = req.instanceId)
                    ConfirmationChoice.DENIED -> h.confirmation.deny(instanceId = req.instanceId)
                    ConfirmationChoice.TAKE_OVER -> h.confirmation.takeOver(instanceId = req.instanceId)
                    ConfirmationChoice.CANCELLED -> h.confirmation.cancelInstance(req.instanceId)
                    ConfirmationChoice.TIMEOUT -> Unit
                }
            }
        }
        return scope to requests
    }

    private suspend fun awaitTaskTerminal(h: Harness, timeoutMs: Long = 20_000): ActiveTaskState {
        val engine = h.taskEngine ?: error("TaskEngine not enabled")
        return withTimeout(timeoutMs) {
            engine.current.filterNotNull().first { state ->
                state.workflowId != null && state.status.isTerminal
            }
        }
    }

    private suspend fun awaitSavedTask(h: Harness, taskId: String, timeoutMs: Long = 5_000): TaskRecord {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            val saved = h.db.getTask(taskId)
            if (saved != null && saved.status.isTerminal) return saved
            delay(20)
        }
        error("task $taskId was not persisted as terminal in ${timeoutMs}ms")
    }

    private suspend fun awaitSavedTaskByWorkflow(h: Harness, workflowId: String, timeoutMs: Long = 5_000): TaskRecord {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            val saved = h.db.listTasks().firstOrNull { it.workflowId == workflowId && it.status.isTerminal }
            if (saved != null) return saved
            delay(20)
        }
        error("task for workflow $workflowId was not persisted as terminal in ${timeoutMs}ms")
    }

    @Test
    fun robolectricHarnessCreatesRealRunnerServiceAndDatabase() {
        val h = harness(ScriptedProvider(emptyList()))
        assertTrue(h.service.isConnected())
        h.db.saveWorkflow(
            WorkflowDefinition(id = "wf_1", name = "测试流程", steps = listOf(
                WorkflowStep(id = "s1", type = "press_key", key = "back"),
            )),
        )
        assertNotNull(h.db.getWorkflow("wf_1"))
    }

    // ------------------------------------------------------------------
    // T2: real B -> A recovery passes the production verifier; negative evidence coverage
    // ------------------------------------------------------------------

    @Test
    fun t2RealRunnerRecoversDeclaredPackageAfterWrongForegroundAndProductionVerifierPasses() = runBlocking {
        val t0 = System.nanoTime()
        val fastClock: () -> Long = { 1_000L + (System.nanoTime() - t0) / 1_000_000L }
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(launchCall("com.example.a"))) },
            { ModelDecision(null, listOf(typeCall("snap-com.example.a", 1))) },
        ))
        val h = harness(provider, clock = fastClock)
        h.service.current = snapshot(
            id = "sB", packageName = "com.example.b", windowPackages = listOf("com.example.b"),
            pageText = "B 页面",
            elements = listOf(
                element(
                    1, text = "输入框", viewId = "et_input", className = "android.widget.EditText",
                    editable = true, clickable = true, packageName = "com.example.b",
                ),
            ),
        )
        val step = WorkflowStep(
            id = "s1", type = "type", label = "输入文案", packageName = "com.example.a",
            target = Selector(text = "输入框", resourceId = "et_input"), text = "hello",
            expect = Feature(type = "visible_text", text = "hello"),
            timeoutMs = 500, waitAfterMs = 0, retry = 0,
        )
        val next = WorkflowStep(
            id = "s2", type = "press_key", label = "返回", packageName = "com.example.a",
            key = "back", waitAfterMs = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(h, workflow("T2 恢复", listOf(step, next)))
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode} steps=${state.steps.map { it.iterationPath + ":" + it.result + ":" + (it.error ?: "") }} reqs=${requests.map { it.title + "/" + it.riskLabel }}",
            TaskStatus.SUCCEEDED, state.status,
        )
        assertEquals(2, provider.turns.size)
        assertTrue(h.service.actions.contains("launch:com.example.a"))
        assertTrue(h.service.actions.any { it == "type:1:hello" })
        assertEquals(1, h.service.actions.count { it == "key:back" })
        assertTrue(state.steps.any { it.iterationPath == "1.repair[verify]" })
        val saved = h.db.getRun(state.id)!!
        val verify = saved.steps.first { it.iterationPath == "1.repair[verify]" }
        val decoded = AiRepairRecordCodec.decode(verify)!!
        assertEquals(AiRepairRecordCodec.KIND_VERIFY, decoded.kind)
    }

    // ------------------------------------------------------------------
    // T3: real until timeout / MCP direct+queue model counts / post-repair confirmation deadline
    // ------------------------------------------------------------------

    @Test
    fun t3RealUntilLateCaptureEndsWithRepeatTimeoutAndSkipsNextStep() = runBlocking {
        var now = 1_000L
        val h = harness(ScriptedProvider(emptyList()), clock = { now })
        h.service.current = snapshot(id = "s1", pageText = "等待")
        h.service.onCapture = {
            now += 600
            h.service.current = snapshot(id = "s-late", pageText = "完成", fingerprint = "fp-late")
        }
        val runnerStep = WorkflowStep(
            id = "s1", type = "press_key", label = "返回", packageName = "com.android.settings",
            key = "back", waitAfterMs = 0,
        )
        val wf = workflow("T3 until", listOf(runnerStep))
        val manual = ManualRepeatSpec(
            mode = "until",
            until = Feature(type = "visible_text", text = "完成"),
            maxIterations = 1,
            timeoutMs = 500,
            intervalMs = 100,
        )
        val (state, _) = runWorkflowWithConfirmations(h, wf, manualRun = manual)
        assertEquals("err=${state.error} code=${state.errorCode}", TaskStatus.FAILED, state.status)
        assertEquals("repeat_timeout", state.errorCode)
        assertTrue(h.service.actions.isEmpty())
        assertFalse(state.steps.any { it.iterationPath?.contains("repeat") == true })

        // Real repeat block until: late capture must be repeat_timeout and the next step never runs.
        var now2 = 1_000L
        val h2 = harness(ScriptedProvider(emptyList()), clock = { now2 })
        h2.service.current = snapshot(id = "s1", pageText = "等待")
        h2.service.onCapture = {
            now2 += 600
            h2.service.current = snapshot(id = "s-late", pageText = "完成", fingerprint = "fp-late")
        }
        val repeatStep = WorkflowStep(
            id = "r1", type = "repeat", label = "等待出现",
            repeat = dev.droidcue.app.data.RepeatSpec(
                mode = "until", until = Feature(type = "visible_text", text = "完成"),
                maxIterations = 1, timeoutMs = 500, intervalMs = 100,
            ),
            steps = listOf(runnerStep.copy(id = "child")),
        )
        val after = WorkflowStep(
            id = "s2", type = "press_key", label = "后续", packageName = "com.android.settings",
            key = "back", waitAfterMs = 0,
        )
        val (blockState, _) = runWorkflowWithConfirmations(h2, workflow("T3 repeat", listOf(repeatStep, after)))
        assertEquals(TaskStatus.FAILED, blockState.status)
        assertEquals("repeat_timeout", blockState.errorCode)
        assertTrue(h2.service.actions.isEmpty())
        assertFalse(blockState.steps.any { it.iterationPath == "2" })
    }

    @Test
    fun t3RealMcpDirectAndQueuedRunsEachUseOneModelTurn() = runBlocking {
        fun setup(): Triple<Harness, WorkflowDefinition, ScriptedProvider> {
            val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
            val h = harness(provider, withTaskEngine = true)
            h.service.current = snapshot(
                id = "s1", pageText = "聊天",
                elements = listOf(element(1, text = "发送", viewId = "btn_send_new", clickable = true)),
            )
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2", pageText = "已发送", fingerprint = "fp-after-send",
                    elements = listOf(element(1, text = "发送", viewId = "btn_send_new", clickable = true)),
                )
            }
            val wf = workflow(
                "MCP修复流程",
                listOf(
                    WorkflowStep(
                        id = "s1", type = "tap", label = "点击发送", packageName = "com.android.settings",
                        target = Selector(text = "发送", resourceId = "btn_send_old"),
                        expect = Feature(type = "visible_text", text = "已发送"),
                        waitAfterMs = 0, retry = 0,
                    ),
                    WorkflowStep(
                        id = "s2", type = "press_key", label = "返回", packageName = "com.android.settings",
                        key = "back", waitAfterMs = 0,
                    ),
                ),
            )
            h.db.saveWorkflow(wf)
            return Triple(h, wf, provider)
        }

        // Direct MCP run uses the real TaskEngine -> WorkflowRunner -> AI repair path.
        val (direct, directWf, directProvider) = setup()
        val (approver1, _) = startApprover(direct)
        val submitted = direct.taskEngine!!.submitMcp("执行 ${directWf.name}", maxDurationMs = 20_000)
        assertTrue("submit=$submitted", submitted is McpSubmitResult.Started)
        val terminal = awaitTaskTerminal(direct)
        assertEquals("err=${terminal.error} code=${terminal.errorCode}", TaskStatus.SUCCEEDED, terminal.status)
        assertEquals(1, directProvider.turns.size)
        val directSaved = awaitSavedTask(direct, terminal.id)
        assertEquals(1, directSaved.steps.count { it.actor == "ai_repair" && it.iterationPath == "1.repair[1]" })
        assertEquals(1, directSaved.steps.count { it.iterationPath == "1.repair[verify]" })
        assertTrue(directSaved.source == TaskSource.MCP.wire)
        approver1.cancel()

        // Queued MCP: hold the gate, enqueue, release -> real drain starts the queued workflow.
        val (queued, queuedWf, queuedProvider) = setup()
        assertTrue(queued.gate.tryAcquire("other"))
        val (approver2, _) = startApprover(queued)
        val q = queued.taskEngine!!.submitMcp("执行 ${queuedWf.name}", maxDurationMs = 20_000)
        assertTrue("queued=$q", q is McpSubmitResult.Queued)
        assertTrue(queuedProvider.turns.isEmpty())
        queued.gate.release("other")
        val queuedTerminal = awaitTaskTerminal(queued)
        assertEquals("err=${queuedTerminal.error} code=${queuedTerminal.errorCode}", TaskStatus.SUCCEEDED, queuedTerminal.status)
        assertEquals(1, queuedProvider.turns.size)
        val queuedSaved = awaitSavedTask(queued, queuedTerminal.id)
        assertEquals(1, queuedSaved.steps.count { it.iterationPath == "1.repair[1]" })
        assertEquals(1, queuedSaved.steps.count { it.iterationPath == "1.repair[verify]" })
        approver2.cancel()
    }

    @Test
    fun t3ExpiredMcpRunMakesZeroModelCalls() = runBlocking {
        var now = 1_000L
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        val h = harness(provider, clock = { now }, withTaskEngine = true)
        h.service.current = snapshot(
            id = "s1", pageText = "聊天",
            elements = listOf(element(1, text = "发送", viewId = "btn_send_new", clickable = true)),
        )
        h.service.onCapture = { now += 10 }
        val wf = workflow(
            "MCP过期流程",
            listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "点击发送", packageName = "com.android.settings",
                    target = Selector(text = "发送", resourceId = "btn_send_old"), waitAfterMs = 0, retry = 0,
                ),
            ),
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 1),
        )
        h.db.saveWorkflow(wf)
        val (approver, _) = startApprover(h)
        val submitted = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 20_000)
        assertTrue("submit=$submitted", submitted is McpSubmitResult.Started)
        val terminal = awaitTaskTerminal(h)
        assertEquals(TaskStatus.FAILED, terminal.status)
        assertTrue(provider.turns.isEmpty())
        assertTrue("expired MCP run must not take any screenshot", h.service.screenshotCaptureCount.get() == 0)
        assertTrue(h.service.dispatchedActions.isEmpty())
        approver.cancel()
    }

    @Test
    fun t3PostRepairConfirmationUsesRemainingDeadlineNotSixtySeconds() = runBlocking {
        val base = 1_000L
        val t0 = System.nanoTime()
        val offset = java.util.concurrent.atomic.AtomicLong(0L)
        val clock: () -> Long = { base + offset.get() + (System.nanoTime() - t0) / 1_000_000L }
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        val h = harness(provider, clock = clock)
        h.service.current = snapshot(
            id = "s1", pageText = "旧页",
            elements = listOf(
                element(1, text = "新按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
                element(2, text = "删除", viewId = "btn_delete", bounds = "10,200,90,290", clickable = true),
            ),
        )
        h.service.afterTap = {
            offset.set(4_000L)
            h.service.current = snapshot(
                id = "s2", pageText = "已发送", fingerprint = "fp-after-send",
                elements = listOf(
                    element(1, text = "新按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
                    element(2, text = "删除", viewId = "btn_delete", bounds = "10,200,90,290", clickable = true),
                ),
            )
        }
        val wf = workflow(
            "T3 修复后确认",
            listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
                    target = Selector(text = "按钮", resourceId = "old"), expect = Feature(type = "visible_text", text = "已发送"),
                    waitAfterMs = 0, retry = 0,
                ),
                WorkflowStep(
                    id = "s2", type = "tap", label = "删除记录", packageName = "com.android.settings",
                    target = Selector(text = "删除"), waitAfterMs = 0,
                ),
            ),
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 5_000),
        )
        val started = System.nanoTime()
        val (state, requests) = runWorkflowWithConfirmations(h, wf) { req ->
            if (req.title.contains("删除") || req.action.contains("删除")) ConfirmationChoice.TIMEOUT
            else ConfirmationChoice.APPROVED
        }
        val realElapsedMs = (System.nanoTime() - started) / 1_000_000L
        val deleteRequest = requests.firstOrNull { it.title.contains("删除") || it.action.contains("删除") }
        assertNotNull("delete confirmation should be requested: ${requests.map { it.title + "/" + it.action }}", deleteRequest)
        assertTrue("confirmation timeout was not clipped: ${deleteRequest!!.timeoutMs}", deleteRequest.timeoutMs in 1..2_000)
        assertTrue("run waited too long: ${realElapsedMs}ms", realElapsedMs < 5_000)
        assertTrue(state.status != TaskStatus.SUCCEEDED)
        assertTrue(h.service.dispatchedActions.none { it.contains("删除") })
    }

    // ------------------------------------------------------------------
    // T4: real AgentEngine repair -> executeTool dispatch/tracker/risk accumulation/wait_for/H-07
    // ------------------------------------------------------------------

    @Test
    fun t4TwoRoundRepairAccumulatesStaleDeleteRiskIntoSecondRoundConfirmation() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1, "round1"))) },
            { ModelDecision(null, listOf(tapCall("s2", 1, "round2"))) },
        ))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "s1", pageText = "列表",
            elements = listOf(
                element(1, text = "删除记录", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
            ),
        )
        val tapCount = java.util.concurrent.atomic.AtomicInteger(0)
        h.service.actionFailure = { kind ->
            if (kind.startsWith("tap") && tapCount.getAndIncrement() == 0) {
                h.service.current = snapshot(
                    id = "s2", pageText = "空白", fingerprint = "fp-s2",
                    elements = listOf(
                        element(1, text = "确定", viewId = "btn_ok", bounds = "10,10,90,90", clickable = true),
                    ),
                )
                ActionResult.Failure("snapshot_stale：页面已变化，未执行动作", stale = true)
            } else {
                null
            }
        }
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "s3", pageText = "已处理", fingerprint = "fp-s3",
                elements = listOf(
                    element(1, text = "确定", viewId = "btn_ok", bounds = "10,10,90,90", clickable = true),
                ),
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击处理", packageName = "com.android.settings",
            target = Selector(text = "处理", resourceId = "old"),
            expect = Feature(type = "visible_text", text = "已处理"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(h, workflow("B04 累积风险", listOf(step)))
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode} steps=${state.steps.map { it.iterationPath + ":" + it.result + ":" + (it.error ?: "") }} reqs=${requests.map { it.title + "|" + it.action + "|" + it.riskLabel }}",
            TaskStatus.SUCCEEDED, state.status,
        )
        assertEquals(2, provider.turns.size)
        val secondConfirm = requests.last()
        assertEquals("点击「确定」", secondConfirm.action)
        assertTrue("second round must stay delete: ${secondConfirm.title}/${secondConfirm.riskLabel}", secondConfirm.title.contains("删除") || secondConfirm.riskLabel.contains("删除"))
        val saved = h.db.getRun(state.id)!!
        val first = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        val second = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[2]" })!!
        assertEquals(false, first.repairActionDispatched)
        assertEquals(true, second.repairActionDispatched)
        assertTrue(RiskLevel.DELETE in second.originalRisk!!.assessment.allRisks)
        assertTrue(RiskLevel.DELETE in first.originalRisk!!.assessment.allRisks)
    }

    @Test
    fun t4TapOnSwitchRecordsSetToggleAndDraftReplaysIdempotently() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1))) },
            { ModelDecision(null, listOf(finishCall("已开启", "WLAN 已开启"))) },
        ))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "s1", pageText = "设置",
            elements = listOf(
                element(
                    1, text = "WLAN", viewId = "sw_wlan", bounds = "10,10,90,90",
                    className = "android.widget.Switch", clickable = true, checkable = true, checked = false,
                ),
            ),
        )
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点开关", packageName = "com.android.settings",
            target = Selector(text = "WLAN", resourceId = "old_sw"), waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("H09 开关", listOf(step)))
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode} steps=${state.steps.map { it.iterationPath + ":" + it.result + ":" + (it.error ?: "") }}",
            TaskStatus.SUCCEEDED, state.status,
        )
        assertEquals(2, provider.turns.size)
        val saved = h.db.getRun(state.id)!!
        val actionRecord = saved.steps.first { it.iterationPath == "1.repair[1]" }
        val decoded = AiRepairRecordCodec.decode(actionRecord)!!
        assertEquals(true, decoded.repairActionDispatched)
        assertEquals("set_toggle", decoded.workflowStep?.type)
        assertEquals(true, decoded.workflowStep?.value)
        val draft = AiRepairDraftBuilder.build(workflow("H09 开关", listOf(step)), saved)
        assertTrue(draft.error, draft.ok)
        val draftStep = draft.workflow!!.steps[0]
        assertEquals("set_toggle", draftStep.type)
        assertEquals(true, draftStep.value)
        assertEquals("sw_wlan", draftStep.target?.resourceId)

        val replayProvider = ScriptedProvider(emptyList())
        val replay = harness(replayProvider)
        replay.service.current = snapshot(
            id = "r1", pageText = "设置",
            elements = listOf(
                element(
                    1, text = "WLAN", viewId = "sw_wlan", bounds = "10,10,90,90",
                    className = "android.widget.Switch", clickable = true, checkable = true, checked = true,
                ),
            ),
        )
        val (replayState, _) = runWorkflowWithConfirmations(replay, draft.workflow!!)
        assertEquals(TaskStatus.SUCCEEDED, replayState.status)
        assertTrue("replay must perform zero clicks (tap/tapElement/set_toggle): ${replay.service.actions}", replay.service.actions.isEmpty())
        assertTrue(replay.service.dispatchedActions.isEmpty())
        assertTrue(replayProvider.turns.isEmpty())
    }

    @Test
    fun t4WaitForRepairOnlyOffersReadOnlyToolsAndRejectsChanges() = runBlocking {
        val t0 = System.nanoTime()
        val realClock: () -> Long = { 1_000L + (System.nanoTime() - t0) / 1_000_000L }
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(pressKeyCall("back"))) },
        ))
        val h = harness(provider, clock = realClock)
        h.service.current = snapshot(id = "s1", pageText = "等待")
        val step = WorkflowStep(
            id = "s1", type = "wait_for", label = "等待完成", packageName = "com.android.settings",
            expect = Feature(type = "visible_text", text = "完成"),
            timeoutMs = 500, retry = 0, waitAfterMs = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("H04 拒绝", listOf(step)))
        assertEquals(TaskStatus.FAILED, state.status)
        assertEquals(1, provider.turns.size)
        assertEquals(setOf("wait_for", "wait", "finish"), provider.offeredTools.first().toSet())
        assertTrue("unexpected error: ${state.error}", state.error.orEmpty().contains("不支持工具") || state.error.orEmpty().contains("只允许只读"))
        assertTrue(h.service.actions.isEmpty())
        val originalFailed = h.db.getRun(state.id)!!.steps.first { it.iterationPath == "1" }
        assertEquals("failed", originalFailed.result)
        assertFalse(
            "read-only wait_for expect timeout must not be recorded as dispatched: ${originalFailed.postcheck}",
            originalFailed.postcheck.orEmpty().contains("已派发"),
        )
    }

    @Test
    fun t4WaitForRepairWaitSuccessRecordsDispatchedFalse() = runBlocking {
        // T4 read-only policy boundary: the repair tool here is `wait` (no changing action, no
        // approval); real changing-action confirmation/dispatch facts are covered by the tap
        // repair, Terminal approval, same-page re-approval and pendingVerify tests below.
        val t0 = System.nanoTime()
        val realClock: () -> Long = { 1_000L + (System.nanoTime() - t0) / 1_000_000L }
        var waitCalled = false
        lateinit var h: Harness
        val provider = ScriptedProvider(listOf(
            {
                waitCalled = true
                ModelDecision(null, listOf(waitCall(100)))
            },
        ))
        h = harness(provider, clock = realClock)
        h.service.current = snapshot(id = "s1", pageText = "等待")
        h.service.onCapture = {
            if (waitCalled) {
                h.service.current = snapshot(id = "s2", pageText = "完成", fingerprint = "fp-done")
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "wait_for", label = "等待完成", packageName = "com.android.settings",
            expect = Feature(type = "visible_text", text = "完成"),
            timeoutMs = 500, retry = 0, waitAfterMs = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("H04 等待", listOf(step)))
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode} steps=${state.steps.map { it.iterationPath + ":" + it.result + ":" + (it.error ?: "") }}",
            TaskStatus.SUCCEEDED, state.status,
        )
        assertEquals(1, provider.turns.size)
        assertEquals(setOf("wait_for", "wait", "finish"), provider.offeredTools.first().toSet())
        assertTrue(h.service.actions.isEmpty())
        val saved = h.db.getRun(state.id)!!
        val action = saved.steps.first { it.iterationPath == "1.repair[1]" }
        val decoded = AiRepairRecordCodec.decode(action)!!
        assertEquals(false, decoded.repairActionDispatched)
        assertEquals("wait", decoded.tool)
    }

    @Test
    fun t4StructuredNoOpToggleIsNotReportedAsDispatchedRepair() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1))) },
            { ModelDecision(null, listOf(finishCall("已处理"))) },
        ))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "s1", pageText = "设置",
            elements = listOf(
                element(
                    1, text = "WLAN", viewId = "sw_wlan", bounds = "10,10,90,90",
                    className = "android.widget.Switch", clickable = true, checkable = true, checked = false,
                ),
            ),
        )
        h.service.toggleNoOp = true
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点开关", packageName = "com.android.settings",
            target = Selector(text = "WLAN", resourceId = "old_sw"), waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("H09 no-op", listOf(step)))
        assertEquals(TaskStatus.FAILED, state.status)
        assertTrue(h.service.dispatchedActions.isEmpty())
        val saved = h.db.getRun(state.id)!!
        val decoded = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals(false, decoded.repairActionDispatched)
    }

    @Test
    fun t4DispatchAfterTimeoutKeepsHumanCheckAndPausesMcpQueue() = runBlocking {
        val base = 1_000L
        val t0 = System.nanoTime()
        val offset = java.util.concurrent.atomic.AtomicLong(0L)
        val clock: () -> Long = { base + offset.get() + (System.nanoTime() - t0) / 1_000_000L }
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1))) },
            { ModelDecision(null, listOf(finishCall("完成", "发送失败"))) },
        ))
        val h = harness(provider, clock = clock, withTaskEngine = true)
        h.service.current = snapshot(
            id = "s1", pageText = "首页",
            elements = listOf(
                element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
            ),
        )
        h.service.afterTap = {
            offset.set(3_000L)
            h.service.current = snapshot(
                id = "s2", pageText = "发送失败", fingerprint = "fp-fail",
                elements = listOf(
                    element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
                ),
            )
        }
        val wf = workflow(
            "H07 未决副作用",
            listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "点击发送", packageName = "com.android.settings",
                    target = Selector(text = "发送", resourceId = "old"), waitAfterMs = 0, retry = 0,
                ),
            ),
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 2_000),
        )
        h.db.saveWorkflow(wf)
        val (approver, _) = startApprover(h)
        val first = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 20_000)
        assertTrue("first=$first", first is McpSubmitResult.Started)
        // Queue a second MCP task while the first one runs.
        val second = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 20_000)
        assertTrue("second=$second", second is McpSubmitResult.Queued)
        val terminal = awaitTaskTerminal(h)
        assertEquals(TaskStatus.FAILED, terminal.status)
        assertEquals("ai_repair_timeout", terminal.errorCode)
        assertTrue("human check message missing: ${terminal.error}", terminal.error.orEmpty().contains("人工核实"))
        assertTrue(terminal.pendingVerify)
        val saved = awaitSavedTask(h, terminal.id)
        assertTrue(saved.pendingVerify)
        val stop = saved.steps.first { it.iterationPath == "1.repair[stop]" }
        val stopDecoded = AiRepairRecordCodec.decode(stop)!!
        assertEquals(true, stopDecoded.pendingSideEffect)
        assertNotNull(stopDecoded.originalRisk)
        // MCP hold: queued task must stay queued while pendingVerify is active.
        val turnsAtTerminal = provider.turns.size
        delay(300)
        assertEquals(turnsAtTerminal, provider.turns.size)
        assertEquals(terminal.id, h.taskEngine!!.current.value?.id)
        assertEquals(true, h.taskEngine!!.current.value?.pendingVerify)
        approver.cancel()
    }

    // ------------------------------------------------------------------
    // T5: real SQLite run_steps/task_steps, draft replay risk floor, terminal dismiss race
    // ------------------------------------------------------------------

    @Test
    fun t5DraftRiskFloorReplaysAsDeleteConfirmationAfterRealSqliteRoundTrip() = runBlocking {
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "s1", pageText = "列表",
            elements = listOf(
                element(1, text = "确定", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
            ),
        )
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "s2", pageText = "已完成", fingerprint = "fp-done",
                elements = listOf(
                    element(1, text = "确定", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
                ),
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "处理记录", packageName = "com.android.settings",
            target = Selector(text = "处理", resourceId = "row_delete"),
            expect = Feature(type = "visible_text", text = "已完成"),
            waitAfterMs = 0, retry = 0,
        )
        val wf = workflow("T5 删除流程", listOf(step))
        val (state, _) = runWorkflowWithConfirmations(h, wf)
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode} steps=${state.steps.map { it.iterationPath + ":" + it.result + ":" + (it.error ?: "") }}",
            TaskStatus.SUCCEEDED, state.status,
        )
        val savedRun = h.db.getRun(state.id)!!
        val action = AiRepairRecordCodec.decode(savedRun.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertTrue(RiskLevel.DELETE in action.originalRisk!!.assessment.allRisks)
        assertEquals(true, action.explicitlyApproved)
        val draftResult = AiRepairDraftBuilder.build(wf, savedRun)
        assertTrue(draftResult.error, draftResult.ok)
        val draft = draftResult.workflow!!
        val draftStep = draft.steps[0]
        val floor = WorkflowRepairOriginalRisk.floorOf(draftStep)
        assertNotNull(floor)
        assertTrue(RiskLevel.DELETE in floor!!.assessment.allRisks)
        // Real SQLite workflow save/read preserves the floor.
        h.db.saveWorkflow(draft)
        val stored = h.db.getWorkflow(draft.id)!!
        val storedFloor = WorkflowRepairOriginalRisk.floorOf(stored.steps[0])!!
        assertTrue(RiskLevel.DELETE in storedFloor.assessment.allRisks)

        // Replay the stored draft: delete confirmation must still be required and denying stops dispatch.
        val replay = harness(ScriptedProvider(emptyList()))
        replay.service.current = snapshot(
            id = "r1", pageText = "列表",
            elements = listOf(
                element(1, text = "确定", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
            ),
        )
        val (replayState, replayReqs) = runWorkflowWithConfirmations(replay, stored, recordRun = false) { ConfirmationChoice.DENIED }
        assertEquals(1, replayReqs.size)
        assertTrue("delete confirmation missing: ${replayReqs.map { it.title }}", replayReqs[0].title.contains("删除"))
        assertTrue(replayState.status != TaskStatus.SUCCEEDED)
        assertTrue(replay.service.dispatchedActions.isEmpty())

        // Floor-only step (ordinary label, no risk text) still requires delete confirmation.
        val floorOnlyStep = stored.steps[0].copy(
            label = "确定",
            riskFloorText = "",
            riskFloorLevel = "DELETE",
            riskFloorRisks = listOf("DELETE"),
            riskFloorMustConfirm = true,
            riskFloorUncertain = false,
            riskFloorHardProtected = false,
        )
        val floorReplay = harness(ScriptedProvider(emptyList()))
        floorReplay.service.current = snapshot(
            id = "f1", pageText = "列表",
            elements = listOf(
                element(1, text = "确定", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
            ),
        )
        val (floorState, floorReqs) = runWorkflowWithConfirmations(
            floorReplay,
            stored.copy(id = "wf_floor_only", steps = listOf(floorOnlyStep)),
            recordRun = false,
        ) { ConfirmationChoice.DENIED }
        assertEquals(1, floorReqs.size)
        assertTrue("floor-only delete confirmation missing: ${floorReqs.map { it.title }}", floorReqs[0].title.contains("删除"))
        assertTrue(floorState.status != TaskStatus.SUCCEEDED)
        assertTrue(floorReplay.service.dispatchedActions.isEmpty())
    }

    @Test
    fun t5RealSqliteRunStepsAndTaskStepsRoundTripBuildDrafts() = runBlocking {
        fun newSetup(): Pair<Harness, WorkflowDefinition> {
            val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
            val h = harness(provider, withTaskEngine = true)
            h.service.current = snapshot(
                id = "s1", pageText = "列表",
                elements = listOf(
                    element(1, text = "确定", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
                ),
            )
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2", pageText = "已完成", fingerprint = "fp-done",
                    elements = listOf(
                        element(1, text = "确定", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
                    ),
                )
            }
            val wf = workflow(
                "T5 两表流程",
                listOf(
                    WorkflowStep(
                        id = "s1", type = "tap", label = "处理记录", packageName = "com.android.settings",
                        target = Selector(text = "处理", resourceId = "row_delete"),
                        expect = Feature(type = "visible_text", text = "已完成"),
                        waitAfterMs = 0, retry = 0,
                    ),
                ),
            )
            h.db.saveWorkflow(wf)
            return h to wf
        }

        val (hRun, runWf) = newSetup()
        val (runState, _) = runWorkflowWithConfirmations(hRun, runWf)
        assertEquals(TaskStatus.SUCCEEDED, runState.status)
        val runRow = hRun.db.getRun(runState.id)!!
        assertTrue(runRow.steps.any { it.iterationPath == "1.repair[1]" })
        assertTrue(runRow.steps.any { it.iterationPath == "1.repair[verify]" })

        val (hTask, taskWf) = newSetup()
        val (approver, _) = startApprover(hTask)
        val submitted = hTask.taskEngine!!.submitMcp("执行 ${taskWf.name}", maxDurationMs = 20_000)
        assertTrue("submit=$submitted", submitted is McpSubmitResult.Started)
        val terminal = awaitTaskTerminal(hTask)
        assertEquals("err=${terminal.error} code=${terminal.errorCode}", TaskStatus.SUCCEEDED, terminal.status)
        val taskRow = awaitSavedTask(hTask, terminal.id)
        assertTrue(taskRow.steps.any { it.iterationPath == "1.repair[1]" })
        assertTrue(taskRow.steps.any { it.iterationPath == "1.repair[verify]" })
        approver.cancel()

        val runDraft = AiRepairDraftBuilder.build(runWf, runRow)
        val taskDraft = AiRepairDraftBuilder.build(taskWf, taskRow)
        assertTrue(runDraft.error, runDraft.ok)
        assertTrue(taskDraft.error, taskDraft.ok)
        val runStep = runDraft.workflow!!.steps[0]
        val taskStep = taskDraft.workflow!!.steps[0]
        assertEquals(runStep.copy(id = ""), taskStep.copy(id = ""))
        assertTrue(WorkflowRepairOriginalRisk.floorOf(runStep)!!.assessment.allRisks.contains(RiskLevel.DELETE))
        assertTrue(WorkflowRepairOriginalRisk.floorOf(taskStep)!!.assessment.allRisks.contains(RiskLevel.DELETE))

        // T5: save both drafts through real SQLite, read them back and actually replay each with a
        // real WorkflowRunner; delete confirmation is required and denying performs zero clicks.
        hRun.db.saveWorkflow(runDraft.workflow!!)
        hTask.db.saveWorkflow(taskDraft.workflow!!)
        val storedRunDraft = hRun.db.getWorkflow(runDraft.workflow!!.id)!!
        val storedTaskDraft = hTask.db.getWorkflow(taskDraft.workflow!!.id)!!
        assertTrue(WorkflowRepairOriginalRisk.floorOf(storedRunDraft.steps[0])!!.assessment.allRisks.contains(RiskLevel.DELETE))
        assertTrue(WorkflowRepairOriginalRisk.floorOf(storedTaskDraft.steps[0])!!.assessment.allRisks.contains(RiskLevel.DELETE))
        for (stored in listOf(storedRunDraft, storedTaskDraft)) {
            val replay = harness(ScriptedProvider(emptyList()))
            replay.service.current = snapshot(
                id = "tr1", pageText = "列表",
                elements = listOf(
                    element(1, text = "确定", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
                ),
            )
            val (replayState, replayReqs) = runWorkflowWithConfirmations(
                replay, stored, recordRun = false,
            ) { ConfirmationChoice.DENIED }
            assertEquals(1, replayReqs.size)
            assertTrue(replayReqs[0].title.contains("删除"))
            assertTrue(replayState.status != TaskStatus.SUCCEEDED)
            assertTrue("two-table draft replay must not click: ${replay.service.actions}", replay.service.actions.isEmpty())
            assertTrue(replay.service.dispatchedActions.isEmpty())
        }
    }

    @Test
    fun t5TerminalDismissRaceStillPersistsFullStepsAndTerminalStatus() = runBlocking {
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        val h = harness(provider, withTaskEngine = true)
        h.service.current = snapshot(
            id = "s1", pageText = "聊天",
            elements = listOf(
                element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
            ),
        )
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "s2", pageText = "已发送", fingerprint = "fp-after-send",
                elements = listOf(
                    element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
                ),
            )
        }
        val wf = workflow(
            "T5 关闭竞态",
            listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "点击发送", packageName = "com.android.settings",
                    target = Selector(text = "发送", resourceId = "btn_send_old"),
                    expect = Feature(type = "visible_text", text = "已发送"),
                    waitAfterMs = 0, retry = 0,
                ),
            ),
        )
        h.db.saveWorkflow(wf)
        val engine = h.taskEngine!!
        val dismissed = java.util.concurrent.atomic.AtomicBoolean(false)
        val dismissScope = CoroutineScope(Dispatchers.Unconfined)
        createdScopes += dismissScope
        dismissScope.launch {
            engine.current.collect { state ->
                if (state != null && state.workflowId == wf.id && state.status.isTerminal) {
                    engine.dismissCurrent()
                    dismissed.set(true)
                }
            }
        }
        val (approver, _) = startApprover(h)
        val submitted = engine.submitMcp("执行 ${wf.name}", maxDurationMs = 20_000)
        assertTrue("submit=$submitted", submitted is McpSubmitResult.Started)
        val saved = awaitSavedTaskByWorkflow(h, wf.id)
        assertTrue("terminal state was not dismissed through the race hook", dismissed.get())
        assertEquals(TaskStatus.SUCCEEDED, saved.status)
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[1]" })
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[verify]" })
        // After finalize the dismissed terminal must not reappear as RUNNING.
        delay(100)
        assertTrue(engine.current.value == null || engine.current.value?.status == TaskStatus.SUCCEEDED)
        approver.cancel()
    }

    // ------------------------------------------------------------------
    // T1: real three-step Runner path (success / failure / continue / cancel / repeat)
    // ------------------------------------------------------------------

    @Test
    fun t1RealRunnerStopsFailureResumesSuccessAndRecordsRealSqliteSteps() {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s2", 1, "repair_tap"))) },
        ))
        val h = harness(provider)
        val initial = snapshot(
            id = "s1", pageText = "聊天",
            elements = listOf(element(1, text = "开始", clickable = true)),
        )
        h.service.current = initial
        val tapPhase = java.util.concurrent.atomic.AtomicInteger(0)
        h.service.afterTap = {
            h.service.current = when (tapPhase.incrementAndGet()) {
                1 -> snapshot(
                    id = "s2", pageText = "聊天",
                    elements = listOf(element(1, text = "发送", viewId = "btn_send_new", clickable = true)),
                    fingerprint = "fp-after-start",
                )
                else -> snapshot(
                    id = "s3", pageText = "已发送",
                    elements = listOf(element(1, text = "发送", viewId = "btn_send_new", clickable = true)),
                    fingerprint = "fp-after-send",
                )
            }
        }
        val steps = listOf(
            WorkflowStep(
                id = "s1", type = "tap", label = "点击开始", packageName = "com.android.settings",
                target = Selector(text = "开始"), waitAfterMs = 0, retry = 0,
            ),
            WorkflowStep(
                id = "s2", type = "tap", label = "点击发送", packageName = "com.android.settings",
                target = Selector(text = "发送", resourceId = "btn_send_old"),
                expect = Feature(type = "visible_text", text = "已发送"),
                waitAfterMs = 0, retry = 0,
            ),
            WorkflowStep(
                id = "s3", type = "press_key", label = "返回", packageName = "com.android.settings",
                key = "back", waitAfterMs = 0,
            ),
        )
        val stateAndRequests = runWorkflowWithConfirmations(h, workflow("T1 成功", steps))
        val state = stateAndRequests.first
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode} steps=${state.steps.map { it.iterationPath + ":" + it.result + ":" + (it.error ?: "") }} reqs=${stateAndRequests.second.map { it.title + "/" + it.riskLabel }}", TaskStatus.SUCCEEDED, state.status)
        assertEquals(1, provider.turns.size)
        assertEquals(1, h.service.dispatchedActions.count { it.startsWith("tapElement:") })
        assertEquals(1, h.service.dispatchedActions.count { it.startsWith("tap:") })
        assertEquals(1, h.service.actions.count { it == "key:back" })
        // Real SQLite run_steps: workflow failure + ai_repair action + verify + final step.
        val saved = h.db.getRun(state.id)!!
        val paths = saved.steps.map { it.iterationPath }
        assertTrue(paths.contains("2"))
        assertTrue(paths.contains("2.repair[1]"))
        assertTrue(paths.contains("2.repair[verify]"))
        assertTrue(paths.contains("3"))
        val action = saved.steps.first { it.iterationPath == "2.repair[1]" }
        val decoded = dev.droidcue.app.workflow.AiRepairRecordCodec.decode(action)!!
        assertEquals(true, decoded.repairActionDispatched)
        assertTrue(action.actionJson.contains("\"originalRisk"))

        // Failure/stop path: model plain text -> repair fails -> step 2 never dispatched.
        val providerFail = ScriptedProvider(listOf(
            { ModelDecision("无法完成", emptyList()) },
        ))
        val hFail = harness(providerFail)
        hFail.service.current = snapshot(id = "s1", pageText = "聊天")
        val failSteps = listOf(
            WorkflowStep(
                id = "s1", type = "tap", label = "点击发送", packageName = "com.android.settings",
                target = Selector(text = "发送", resourceId = "btn_send_old"), waitAfterMs = 0, retry = 0,
            ),
            WorkflowStep(
                id = "s2", type = "press_key", label = "返回", packageName = "com.android.settings",
                key = "back", waitAfterMs = 0,
            ),
        )
        val failed = runWorkflowWithConfirmations(hFail, workflow("T1 失败", failSteps)).first
        assertEquals(TaskStatus.FAILED, failed.status)
        assertEquals(0, hFail.service.actions.count { it == "key:back" })
        val failSaved = hFail.db.getRun(failed.id)!!
        assertTrue(failSaved.steps.any { it.iterationPath == "1.repair[stop]" })
        assertFalse(failSaved.steps.any { it.iterationPath == "2" })

        // on_fail=continue skips repair and still runs step 2 exactly once.
        val providerContinue = ScriptedProvider(emptyList())
        val hContinue = harness(providerContinue)
        hContinue.service.current = snapshot(id = "s1", pageText = "聊天")
        val continueSteps = listOf(
            failSteps[0].copy(onFail = "continue"),
            failSteps[1],
        )
        val continued = runWorkflowWithConfirmations(hContinue, workflow("T1 continue", continueSteps)).first
        assertEquals(TaskStatus.SUCCEEDED, continued.status)
        assertTrue(providerContinue.turns.isEmpty())
        assertEquals(1, hContinue.service.actions.count { it == "key:back" })

        // Cancellation during repair stops further actions and records CANCELLED + stop record.
        val providerCancel = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1, "repair_cancel"))) },
        ))
        val hCancel = harness(providerCancel)
        hCancel.service.current = snapshot(
            id = "s1", pageText = "聊天",
            elements = listOf(element(1, text = "新发送", clickable = true)),
        )
        hCancel.service.actionFailure = { kind ->
            if (kind.startsWith("tap")) {
                ActionResult.Failure("动作已取消，未派发。", cancelled = true)
            } else null
        }
        val cancelled = runWorkflowWithConfirmations(hCancel, workflow("T1 取消", failSteps)).first
        assertEquals(TaskStatus.CANCELLED, cancelled.status)
        assertEquals(0, hCancel.service.actions.count { it == "key:back" })
        val cancelSaved = hCancel.db.getRun(cancelled.id)!!
        assertTrue(cancelSaved.steps.any { it.iterationPath == "1.repair[stop]" })
    }

    // ------------------------------------------------------------------
    // Round 4 closure: B-01 / B-02 / B-03 / H-01 / H-02 / H-03 / H-05 / H-07 / H-11
    // ------------------------------------------------------------------

    @Test
    fun b01DraftPolicyResetRequiresSendConfirmationAndTitleEditRestoresPersistedRiskFloor() = runBlocking {
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "s1", pageText = "聊天",
            elements = listOf(
                element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
            ),
        )
        val firstFailure = java.util.concurrent.atomic.AtomicInteger(0)
        h.service.actionFailure = { kind ->
            if (kind.startsWith("tap") && firstFailure.getAndIncrement() == 0) {
                ActionResult.Failure("snapshot_stale：页面已变化，未执行动作", stale = true)
            } else {
                null
            }
        }
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "s2", pageText = "已发送", fingerprint = "fp-sent",
                elements = listOf(
                    element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
                ),
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "发送消息", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "btn_send_new"),
            expect = Feature(type = "visible_text", text = "已发送"),
            waitAfterMs = 0, retry = 0,
        )
        val wf = workflow("B01 来源授权", listOf(step), WorkflowPolicy(aiFallback = true, sendGranted = true))
        val (state, _) = runWorkflowWithConfirmations(h, wf)
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.SUCCEEDED, state.status)
        val saved = h.db.getRun(state.id)!!
        val action = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertTrue(action.originalRisk!!.assessment.allRisks.contains(RiskLevel.SEND))
        assertEquals(false, action.originalRisk!!.assessment.mustConfirm)
        val draft = AiRepairDraftBuilder.build(wf, saved)
        assertTrue(draft.error, draft.ok)
        val draftWf = draft.workflow!!
        assertFalse(draftWf.policy.sendGranted)
        h.db.saveWorkflow(draftWf)
        val stored = h.db.getWorkflow(draftWf.id)!!

        // Source policy granted send; the draft resets policy -> send must ask again on replay.
        val replay = harness(ScriptedProvider(emptyList()))
        replay.service.current = snapshot(
            id = "r1", pageText = "聊天",
            elements = listOf(
                element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
            ),
        )
        val (replayState, replayReqs) = runWorkflowWithConfirmations(
            replay, stored, recordRun = false,
        ) { ConfirmationChoice.DENIED }
        assertEquals(1, replayReqs.size)
        assertTrue("draft replay must require send confirmation: ${replayReqs.map { it.title + "/" + it.riskLabel }}", replayReqs[0].title.contains("发送") || replayReqs[0].riskLabel.contains("发送"))
        assertTrue(replayState.status != TaskStatus.SUCCEEDED)
        assertTrue(replay.service.actions.isEmpty())
        assertTrue(replay.service.dispatchedActions.isEmpty())

        // Editing the draft title and re-enabling AI: the failure happens before target resolution,
        // yet the persisted risk floor must be restored from the step (not recomputed from the title).
        val editProvider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 2))) }))
        val editHarness = harness(editProvider)
        editHarness.service.current = snapshot(
            id = "s1", pageText = "空白",
            elements = listOf(
                element(2, text = "确定", viewId = "btn_ok1", bounds = "100,100,180,180", clickable = true),
            ),
        )
        val editedStep = stored.steps[0].copy(
            id = "s1",
            label = "确定",
            target = Selector(text = "不存在的旧目标"),
        )
        val editedWf = WorkflowDefinition(
            id = "wf_b01_edit", name = "B01 标题编辑", steps = listOf(editedStep),
            policy = WorkflowPolicy(aiFallback = true),
        )
        val (editState, editReqs) = runWorkflowWithConfirmations(
            editHarness, editedWf, recordRun = false,
        ) { ConfirmationChoice.DENIED }
        assertTrue(
            "persisted SEND risk floor must require confirmation after title edit: ${editReqs.map { it.title + "/" + it.riskLabel }}",
            editReqs.any { it.title.contains("发送") || it.riskLabel.contains("发送") },
        )
        assertTrue(editState.status != TaskStatus.SUCCEEDED)
        assertTrue(editHarness.service.actions.isEmpty())
    }

    @Test
    fun b02UnboundTypeRetryCannotWriteOtherAppOrAnotherWindow() = runBlocking {
        fun runCase(pkgAfter: String, windowAfter: String, snapIdAfter: String): Pair<ActiveRunState, Harness> {
            return runBlocking {
                val provider = ScriptedProvider(emptyList())
                val h = harness(provider)
                h.service.current = snapshot(
                    id = "sA", packageName = "com.example.a", windowPackages = listOf("com.example.a"),
                    windowIdentity = "id=1|title=A|class=Main", pageText = "A",
                    elements = listOf(
                        element(
                            1, text = "", viewId = "et_input", className = "android.widget.EditText",
                            editable = true, clickable = true, packageName = "com.example.a",
                        ),
                    ),
                )
                val attempts = java.util.concurrent.atomic.AtomicInteger(0)
                h.service.actionFailure = { kind ->
                    if (kind.startsWith("type:") && attempts.getAndIncrement() == 0) {
                        h.service.current = snapshot(
                            id = snapIdAfter, packageName = pkgAfter, windowPackages = listOf(pkgAfter),
                            windowIdentity = windowAfter, pageText = "B",
                            elements = listOf(
                                element(
                                    1, text = "", viewId = "et_input", className = "android.widget.EditText",
                                    editable = true, clickable = true, packageName = pkgAfter,
                                ),
                            ),
                        )
                        ActionResult.Failure("snapshot_stale：界面在派发前已变化，未执行动作", stale = true)
                    } else {
                        null
                    }
                }
                val step = WorkflowStep(
                    id = "s1", type = "type", label = "输入", packageName = null,
                    target = Selector(resourceId = "et_input"), text = "hello",
                    waitAfterMs = 0, retry = 1, backoffMs = 1,
                )
                val state = runWorkflowWithConfirmations(
                    h, workflow("B02 未绑定包", listOf(step), WorkflowPolicy(aiFallback = false)),
                ).first
                state to h
            }
        }

        val (stateB, hB) = runCase(
            "com.example.b", "id=2|title=B|class=Other", "sB",
        )
        assertEquals(TaskStatus.FAILED, stateB.status)
        assertEquals("wrong_package", stateB.errorCode)
        assertEquals("first attempt only, never dispatch to B", 1, hB.service.actions.count { it.startsWith("type:") })
        assertTrue(hB.service.dispatchedActions.none { it.startsWith("type:") })

        val (stateWindow, hWindow) = runCase(
            "com.example.a", "id=2|title=Second|class=Other", "sW2",
        )
        assertEquals(TaskStatus.FAILED, stateWindow.status)
        assertEquals("wrong_package", stateWindow.errorCode)
        assertEquals("retry must not write same-id field in another window", 1, hWindow.service.actions.count { it.startsWith("type:") })
        assertTrue(hWindow.service.dispatchedActions.none { it.startsWith("type:") })
    }

    @Test
    fun b02TypeScopeChangeEarlyFailureSavesObservedWindowAndReceiverFacts() = runBlocking {
        val seen = CopyOnWriteArrayList<WorkflowRepairRequest>()
        val custom = object : WorkflowAiRepairRunner {
            override suspend fun repair(request: WorkflowRepairRequest, callbacks: dev.droidcue.app.agent.WorkflowRepairCallbacks): WorkflowRepairOutcome {
                seen += request
                return WorkflowRepairOutcome.Failed("stop", "stop", 0)
            }
        }
        val h = harness(ScriptedProvider(emptyList()), customRepairRunner = custom)
        h.service.current = snapshot(
            id = "s1", pageText = "A",
            elements = listOf(
                element(
                    1, text = "", viewId = "et_input", className = "android.widget.EditText",
                    editable = true, clickable = true,
                ),
            ),
        )
        h.service.liveScopeOverride = {
            val snap = h.service.current
            LiveTargetScope(
                TargetLookupStatus.FOUND, snap.elements.first(), snap.elements, snap.packageName,
                snap.windowVersion, snap.contentVersion + 1, snap.windowIdentity,
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "type", label = "输入", packageName = "com.android.settings",
            target = Selector(resourceId = "et_input"), text = "hello",
            waitAfterMs = 0, retry = 0,
        )
        val state = runWorkflowWithConfirmations(h, workflow("B02 early", listOf(step))).first
        assertTrue(state.status != TaskStatus.SUCCEEDED)
        val req = seen.single()
        assertEquals("com.android.settings", req.scenePackage)
        assertEquals("id=1|title=Main|class=MainActivity", req.sceneWindowIdentity)
        assertEquals("et_input", req.sceneInputTarget?.viewId)
        assertEquals("id=1|title=Main|class=MainActivity", req.sceneInputTarget?.windowIdentity)
    }

    @Test
    fun b02RepairTypeIntoAnotherSamePackageWindowRequiresExplicitConfirmation() = runBlocking {
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(typeCall("w2", 1))) }))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "w1", pageText = "表单",
            windowIdentity = "id=1|title=First|class=FormActivity",
            elements = listOf(
                element(
                    1, text = "输入框", viewId = "et_input", bounds = "10,10,90,90",
                    className = "android.widget.EditText", editable = true, clickable = true,
                ),
            ),
        )
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        h.service.actionFailure = { kind ->
            if (kind.startsWith("type:") && attempts.getAndIncrement() == 0) {
                h.service.current = snapshot(
                    id = "w2", pageText = "表单",
                    windowIdentity = "id=2|title=Second|class=FormActivity",
                    elements = listOf(
                        element(
                            1, text = "输入框", viewId = "et_input", bounds = "10,10,90,90",
                            className = "android.widget.EditText", editable = true, clickable = true,
                        ),
                    ),
                )
                ActionResult.Failure("snapshot_stale：界面在派发前已变化，未执行动作", stale = true)
            } else {
                null
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "type", label = "输入文案", packageName = "com.android.settings",
            target = Selector(text = "输入框", resourceId = "et_input"), text = "hello",
            waitAfterMs = 0, retry = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(
            h, workflow("B02 同包换窗", listOf(step)),
        ) { ConfirmationChoice.DENIED }
        assertTrue("expected explicit receiver confirmation", requests.isNotEmpty())
        assertTrue(state.status != TaskStatus.SUCCEEDED)
        assertTrue(h.service.dispatchedActions.none { it.startsWith("type:") })
    }

    @Test
    fun b03DeterministicContinuationTargetlessScrollCarriesFullRangePathConstraint() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 119))) },
            { ModelDecision("无法修复", emptyList()) },
        ))
        val h = harness(provider)
        // T1-T5 cleanup: the hidden switch is genuinely the 121st node (120 filler/normal nodes
        // before it) and the service overrides return the full 121-node live range. The dispatch
        // boundary constraint itself is still evaluated by the service fake with the production
        // DispatchConstraintPolicy; the Android dispatchGesture boundary is covered by the policy
        // test b03OverlaySettleMoves121stNodeIntoPointAndSwipePathAndBlocksGesture.
        val nodes = (0 until 119).map { idx ->
            element(idx, text = "填充$idx", viewId = "filler_$idx", bounds = "0,0,20,20", clickable = false)
        } + listOf(
            element(119, text = "开始", viewId = "btn_start_new", bounds = "10,10,90,90", clickable = true),
            element(120, text = "开关", viewId = "sw_121", bounds = "0,0,10,10", clickable = true, checkable = true),
        )
        val elements = nodes
        h.service.current = snapshot(id = "s1", pageText = "首页", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(id = "s2", pageText = "完成", fingerprint = "fp-done", elements = elements)
        }
        h.service.liveSwipeTargetsAfterOverlay = {
            val moved = elements.map {
                if (it.id == 120) it.copy(bounds = android.graphics.Rect(480, 480, 520, 520)) else it
            }
            dev.droidcue.app.safety.ActionRiskPolicy.resolveSwipeTargets(
                WorkflowTargetPolicy.riskTargetsOf(moved),
                500.0, 700.0, 500.0, 300.0, 1000, 1000,
            )
        }
        val steps = listOf(
            WorkflowStep(
                id = "s1", type = "tap", label = "点击开始", packageName = "com.android.settings",
                target = Selector(text = "开始", resourceId = "old_start"),
                expect = Feature(type = "visible_text", text = "完成"),
                waitAfterMs = 0, retry = 0,
            ),
            WorkflowStep(
                id = "s2", type = "scroll", label = "滚动列表", packageName = "com.android.settings",
                direction = "down", waitAfterMs = 0, retry = 0, timeoutMs = 500,
            ),
        )
        val state = runWorkflowWithConfirmations(h, workflow("B03 滚动约束", steps)).first
        assertEquals(121, elements.size)
        assertEquals("sw_121", elements.last().viewId)
        assertTrue(state.status != TaskStatus.SUCCEEDED)
        assertTrue("repair step must have dispatched", h.service.dispatchedActions.any { it.startsWith("tap") || it.startsWith("tapElement") })
        assertTrue("deterministic scroll must receive evaluated path constraint: ${h.service.scrollConstraintCalls}", h.service.scrollConstraintCalls.any { it.isNotEmpty() && !it.endsWith("expected=null:require=false") })
        assertTrue("121st switch moving into path must block scroll dispatch: ${h.service.dispatchedActions}", h.service.dispatchedActions.none { it.startsWith("scroll") })
        assertTrue(h.service.actions.none { it.startsWith("scroll") })
    }

    @Test
    fun h01TwoIdenticalRowsCoordinateRequiresExplicitApprovalAndDeniedNeverDispatches() = runBlocking {
        fun runCase(approve: Boolean): Pair<ActiveRunState, Harness> = runBlocking {
            val provider = ScriptedProvider(listOf({
                ModelDecision(null, listOf(
                    ModelToolCall(
                        id = "coord_1", name = "tap",
                        arguments = buildJsonObject {
                            put("snapshotId", "s1"); put("x", 200); put("y", 550)
                        },
                    ),
                ))
            }))
            val h = harness(provider)
            val rows = listOf(
                element(1, text = "确定", viewId = "btn_ok", bounds = "100,100,300,200", clickable = true),
                element(2, text = "确定", viewId = "btn_ok", bounds = "100,500,300,600", clickable = true),
            )
            h.service.current = snapshot(id = "s1", pageText = "列表", elements = rows)
            h.service.afterTapAt = {
                h.service.current = snapshot(id = "s2", pageText = "已完成", fingerprint = "fp-done", elements = rows)
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "点击确定", packageName = "com.android.settings",
                target = Selector(text = "确定", resourceId = "btn_ok", bounds = "100,900,300,950"),
                expect = Feature(type = "visible_text", text = "已完成"),
                waitAfterMs = 0, retry = 0,
            )
            val result = runWorkflowWithConfirmations(
                h, workflow("H01 行唯一性", listOf(step)),
            ) { if (approve) ConfirmationChoice.APPROVED else ConfirmationChoice.DENIED }
            result.first to h
        }

        val (deniedState, deniedHarness) = runCase(approve = false)
        assertTrue(deniedState.status != TaskStatus.SUCCEEDED)
        assertTrue(deniedHarness.service.actions.none { it.startsWith("tapAt") })
        assertTrue(deniedHarness.service.dispatchedActions.isEmpty())

        val (approvedState, approvedHarness) = runCase(approve = true)
        assertEquals(TaskStatus.SUCCEEDED, approvedState.status)
        assertTrue(approvedHarness.service.dispatchedActions.any { it.startsWith("tapAt:200") })
    }

    @Test
    fun h02NegativeEvidenceAndRecoveryPersistentTitleAreRejected() = runBlocking {
        // ③ "发送不成功" contains target + "成功" but is a negative result and must not pass.
        val negProvider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1))) },
            { ModelDecision(null, listOf(finishCall("已处理", "发送不成功"))) },
        ))
        val negHarness = harness(negProvider)
        negHarness.service.current = snapshot(
            id = "s1", pageText = "聊天",
            elements = listOf(element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true)),
        )
        negHarness.service.afterTap = {
            negHarness.service.current = snapshot(
                id = "s2", pageText = "发送不成功", fingerprint = "fp-fail",
                elements = listOf(element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true)),
            )
        }
        val sendStep = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "old_send"),
            waitAfterMs = 0, retry = 0,
        )
        val (negState, _) = runWorkflowWithConfirmations(negHarness, workflow("H02 否定证据", listOf(sendStep)))
        assertEquals(TaskStatus.FAILED, negState.status)
        assertEquals(2, negProvider.turns.size)
        val negSaved = negHarness.db.getRun(negState.id)!!
        assertFalse(negSaved.steps.any { it.iterationPath == "1.repair[verify]" && it.result == "success" })

        // ⑥ B→A recovery: A's persistent expect title existed before the target click and the click
        // changes nothing; the package difference alone must not prove success.
        val recoveryProvider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(launchCall("com.example.a"))) },
            { ModelDecision(null, listOf(tapCall("sA", 2))) },
            { ModelDecision(null, listOf(finishCall("已修复", "常驻标题"))) },
        ))
        val recovery = harness(recoveryProvider)
        recovery.service.current = snapshot(
            id = "sB", packageName = "com.example.b", windowPackages = listOf("com.example.b"),
            windowIdentity = "id=1|title=B|class=Main", pageText = "B 页面", elements = emptyList(),
        )
        val aElements = listOf(
            element(1, text = "常驻标题", viewId = "title", bounds = "10,10,500,60", clickable = false, packageName = "com.example.a"),
            element(2, text = "目标项", viewId = "old_item", bounds = "10,100,300,160", clickable = true, packageName = "com.example.a"),
        )
        recovery.service.afterLaunch = {
            recovery.service.current = snapshot(
                id = "sA", packageName = "com.example.a", windowPackages = listOf("com.example.a"),
                windowIdentity = "id=2|title=A|class=Activity", pageText = "常驻标题 目标项",
                fingerprint = "fp-A-initial", elements = aElements,
            )
        }
        recovery.service.afterTap = {
            recovery.service.current = snapshot(
                id = "sA2", packageName = "com.example.a", windowPackages = listOf("com.example.a"),
                windowIdentity = "id=2|title=A|class=Activity", pageText = "常驻标题 目标项",
                fingerprint = "fp-A-after", elements = aElements,
            )
        }
        val recoveryStep = WorkflowStep(
            id = "s1", type = "tap", label = "点击目标", packageName = "com.example.a",
            target = Selector(text = "目标项", resourceId = "old_item"),
            expect = Feature(type = "visible_text", text = "常驻标题"),
            timeoutMs = 300, waitAfterMs = 0, retry = 0,
        )
        val follow = WorkflowStep(
            id = "s2", type = "press_key", label = "后续", packageName = "com.example.a",
            key = "back", waitAfterMs = 0,
        )
        val (recoveryState, _) = runWorkflowWithConfirmations(
            recovery, workflow("H03 恢复常驻标题", listOf(recoveryStep, follow)),
        )
        assertEquals("state=${recoveryState.status} err=${recoveryState.error}", TaskStatus.FAILED, recoveryState.status)
        assertTrue(recovery.service.dispatchedActions.any { it.contains("launch:com.example.a") || it.contains("tap:目标项") })
        assertTrue("persistent expect must not count as repaired", recoveryState.steps.none { it.iterationPath == "1.repair[verify]" && it.result == "success" })
        assertTrue("next deterministic step must not run after failed repair", recovery.service.actions.none { it == "key:back" })
    }

    @Test
    fun h05ToggleRefreshSystemPermissionDialogAndSecureWindowTerminateAsBlocked() = runBlocking {
        for ((blockedSnap, expectedCode) in listOf(
            snapshot(
                id = "dialog", packageName = "com.android.permissioncontroller",
                windowPackages = listOf("com.android.permissioncontroller"),
                windowIdentity = "id=9|title=Permission|class=GrantActivity",
                elements = emptyList(),
            ) to "needs_user",
            snapshot(
                id = "secure", secureBlocked = true, secureProbed = true,
            ) to "secure_blocked",
        )) {
            val step = WorkflowStep(
                id = "s1", type = "set_toggle", label = "打开开关", packageName = "com.android.settings",
                target = Selector(text = "WLAN", resourceId = "old_sw"), value = true,
                waitAfterMs = 0, retry = 0,
            )
            lateinit var blockedService: FakeAccessibilityService
            // Only the toggle refresh capture (requested after the model's tool call) sees the restricted window.
            val scripted = ScriptedProvider(listOf({
                blockedService.captureOverride = { CaptureResult.Ok(blockedSnap) }
                ModelDecision(null, listOf(setToggleCall("s1", 1, true)))
            }))
            val blockedHarness = harness(scripted)
            blockedService = blockedHarness.service
            blockedHarness.service.current = snapshot(
                id = "s1", pageText = "设置",
                elements = listOf(
                    element(
                        1, text = "WLAN", viewId = "sw_wlan", bounds = "10,10,90,90",
                        className = "android.widget.Switch", clickable = true, checkable = true, checked = false,
                    ),
                ),
            )
            val state = runWorkflowWithConfirmations(
                blockedHarness, workflow("H05 开关刷新", listOf(step)),
            ).first
            assertEquals(
                "blocked window must terminate as $expectedCode (not stale): status=${state.status} code=${state.errorCode} err=${state.error}",
                TaskStatus.FAILED, state.status,
            )
            assertEquals(expectedCode, state.errorCode)
            assertEquals(1, scripted.turns.size)
            assertTrue(blockedHarness.service.dispatchedActions.isEmpty())
        }
    }

    @Test
    fun h07PostDispatchSecureBlockKeepsPendingVerifyAndPausesMcpQueue() = runBlocking {
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        val h = harness(provider, withTaskEngine = true)
        h.service.current = snapshot(
            id = "s1", pageText = "首页",
            elements = listOf(
                element(1, text = "按钮", viewId = "btn_go_new", bounds = "10,10,90,90", clickable = true),
            ),
        )
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "s2", pageText = "受限页", fingerprint = "fp-secure",
                secureBlocked = true, secureProbed = true, elements = emptyList(),
            )
        }
        val wf = workflow(
            "H07 阻断", listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
                    target = Selector(text = "按钮", resourceId = "old_btn"), waitAfterMs = 0, retry = 0,
                ),
            ),
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 5_000),
        )
        h.db.saveWorkflow(wf)
        val (approver, _) = startApprover(h)
        val first = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 5_000)
        assertTrue("first=$first", first is McpSubmitResult.Started)
        val second = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 5_000)
        assertTrue("second=$second", second is McpSubmitResult.Queued)
        val terminal = awaitTaskTerminal(h)
        assertEquals("err=${terminal.error} code=${terminal.errorCode}", TaskStatus.FAILED, terminal.status)
        assertEquals("secure_blocked", terminal.errorCode)
        assertTrue("human check hint missing: ${terminal.error}", terminal.error.orEmpty().contains("人工核实"))
        assertTrue(terminal.pendingVerify)
        val saved = awaitSavedTask(h, terminal.id)
        assertTrue(saved.pendingVerify)
        val stop = saved.steps.first { it.iterationPath == "1.repair[stop]" }
        assertEquals(true, AiRepairRecordCodec.decode(stop)!!.pendingSideEffect)
        val turnsAtTerminal = provider.turns.size
        delay(300)
        assertEquals("queued MCP task must stay paused", turnsAtTerminal, provider.turns.size)
        assertEquals(terminal.id, h.taskEngine!!.current.value?.id)
        assertEquals(true, h.taskEngine!!.current.value?.pendingVerify)
        approver.cancel()
    }

    @Test
    fun h11MixedWaitChainFromProductionRecordsBuildsFullWindowDraftAndReplaysAtSixthSecond() = runBlocking {
        var now = 1_000L
        lateinit var h: Harness
        var repairing = false
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(waitCall(5000, "wait_5000"))) },
            {
                repairing = true
                ModelDecision(null, listOf(waitForCall("s1", "完成", 1000, "wait_for_1000")))
            },
        ))
        h = harness(provider, clock = { now }, pause = { ms -> now += ms })
        h.service.current = snapshot(id = "s1", pageText = "等待")
        val conditionAt = 1_000L + 6_500L
        h.service.onCapture = {
            if (repairing && now >= conditionAt && h.service.current.pageText != "完成") {
                h.service.current = snapshot(id = "s2", pageText = "完成", fingerprint = "fp-done")
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "wait_for", label = "等待完成", packageName = "com.android.settings",
            expect = Feature(type = "visible_text", text = "完成"),
            timeoutMs = 500, waitAfterMs = 0, retry = 0,
        )
        val original = workflow("H11 混合等待", listOf(step), WorkflowPolicy(aiFallback = true))
        val (state, _) = runWorkflowWithConfirmations(h, original)
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.SUCCEEDED, state.status)
        val saved = h.db.getRun(state.id)!!
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[1]" })
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[2]" })
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[verify]" && it.result == "success" })
        val action2 = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[2]" })!!
        assertEquals("wait_for", action2.tool)
        assertEquals(1000L, action2.workflowStep?.timeoutMs)

        // Draft built from the REAL production run record must include original 500ms wait +
        // the actual repair window (5000ms wait + host polling + wait_for consumed window) +
        // margin; repair[verify].elapsedMs=6160 is now the conservative lower bound, so the
        // replay window is 500 + 6160 + 1000 = 7660ms (not the old 2500ms or unpolled 7500ms).
        val draft = AiRepairDraftBuilder.build(original, saved)
        assertTrue(draft.error, draft.ok)
        val draftStep = draft.workflow!!.steps.single()
        assertEquals("wait_for", draftStep.type)
        assertEquals(Feature(type = "visible_text", text = "完成"), draftStep.expect)
        assertEquals(7_660L, draftStep.timeoutMs)

        // Replay with a virtual clock where the condition only appears at 6s after replay start:
        // the 7660ms draft succeeds; the old 2500ms window would have failed early at ~2.5s.
        var replayNow = 1_000L
        val replayStart = 1_000L
        lateinit var replay: Harness
        replay = harness(
            ScriptedProvider(emptyList()),
            clock = { replayNow },
            pause = { ms -> replayNow += ms },
        )
        replay.service.current = snapshot(id = "r1", pageText = "等待")
        replay.service.onCapture = {
            if (replayNow >= replayStart + 6_000L && replay.service.current.pageText != "完成") {
                replay.service.current = snapshot(id = "r2", pageText = "完成", fingerprint = "fp-replay-done")
            }
        }
        val (replayState, _) = runWorkflowWithConfirmations(replay, draft.workflow!!, recordRun = false)
        assertEquals(
            "state=${replayState.status} err=${replayState.error} code=${replayState.errorCode} now=$replayNow",
            TaskStatus.SUCCEEDED, replayState.status,
        )
        assertTrue("replay must not fail before the 5-7s condition window: now=$replayNow", replayNow >= replayStart + 6_000L)
    }

    @Test
    fun t1RepairInsideRepeatBlockResumesNextStep() = runBlocking {
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        val h = harness(provider)
        val elements = listOf(
            element(1, text = "子项", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "列表", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(id = "s2", pageText = "完成", fingerprint = "fp-done", elements = elements)
        }
        val child = WorkflowStep(
            id = "c1", type = "tap", label = "点击子项", packageName = "com.android.settings",
            target = Selector(text = "子项", resourceId = "old_child"),
            expect = Feature(type = "visible_text", text = "完成"),
            waitAfterMs = 0, retry = 0,
        )
        val repeat = WorkflowStep(
            id = "r1", type = "repeat", label = "重复块",
            repeat = dev.droidcue.app.data.RepeatSpec(mode = "count", count = 1),
            steps = listOf(child),
        )
        val next = WorkflowStep(
            id = "s2", type = "press_key", label = "返回", packageName = "com.android.settings",
            key = "back", waitAfterMs = 0,
        )
        val state = runWorkflowWithConfirmations(h, workflow("T1 块内修复", listOf(repeat, next))).first
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.SUCCEEDED, state.status)
        assertEquals(1, provider.turns.size)
        assertEquals(1, h.service.dispatchedActions.count { it.startsWith("tap") || it.startsWith("tapElement") })
        assertEquals(1, h.service.actions.count { it == "key:back" })
        val saved = h.db.getRun(state.id)!!
        assertTrue(saved.steps.any { it.iterationPath == "1.repeat[1].1.repair[1]" })
        assertTrue(saved.steps.any { it.iterationPath == "1.repeat[1].1.repair[verify]" })
        assertTrue(saved.steps.any { it.iterationPath == "2" && it.result == "success" })
    }

    @Test
    fun t1RealCancelAfterDispatchPreservesPendingVerifyAndCancelSource() = runBlocking {
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        lateinit var h: Harness
        h = harness(provider)
        val elements = listOf(
            element(1, text = "新按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "旧页", elements = elements)
        h.service.afterTap = {
            h.runner.cancel("overlay_stop")
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击旧按钮", packageName = "com.android.settings",
            target = Selector(text = "旧按钮", resourceId = "old_btn"), waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("T1 派发后取消", listOf(step)))
        assertEquals(TaskStatus.CANCELLED, state.status)
        assertTrue("post-dispatch cancel must keep pendingVerify", state.pendingVerify)
        val saved = h.db.getRun(state.id)!!
        val action = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals(true, action.repairActionDispatched)
        assertEquals(true, action.explicitlyApproved)
        val stop = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[stop]" })!!
        assertEquals("overlay_stop", stop.cancelSource)
        assertEquals(true, stop.pendingSideEffect)
    }

    @Test
    fun t3RealMcpFiveSecondCallerLimitExpiresBeforeModelOrScreenshot() = runBlocking {
        var now = 1_000L
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        val h = harness(provider, clock = { now }, withTaskEngine = true)
        h.service.current = snapshot(
            id = "s1", pageText = "列表",
            elements = listOf(
                element(1, text = "按钮", viewId = "btn_go_new", bounds = "10,10,90,90", clickable = true),
            ),
        )
        h.service.onCapture = { now += 5_000L }
        val wf = workflow(
            "T3 MCP 5秒上限", listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
                    target = Selector(text = "按钮", resourceId = "old_btn"), waitAfterMs = 0, retry = 0,
                ),
            ),
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 20_000),
        )
        h.db.saveWorkflow(wf)
        val (approver, _) = startApprover(h)
        val submitted = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 5_000)
        assertTrue("submit=$submitted", submitted is McpSubmitResult.Started)
        val terminal = awaitTaskTerminal(h)
        assertEquals(TaskStatus.FAILED, terminal.status)
        assertEquals("timeout", terminal.errorCode)
        assertTrue("timeout must be derived from 5s caller budget: ${terminal.error}", terminal.error.orEmpty().contains("5 秒"))
        assertTrue("zero model calls after caller budget expired", provider.turns.isEmpty())
        assertEquals("zero screenshots after caller budget expired", 0, h.service.screenshotCaptureCount.get())
        approver.cancel()
    }

    @Test
    fun t4SamePageTwoSuccessfulRepairsEachRequireFreshConfirmation() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1, "repair1"))) },
            { ModelDecision(null, listOf(tapCall("s1", 1, "repair2"))) },
        ))
        val h = harness(provider)
        val elements = listOf(
            element(1, text = "删除", viewId = "btn_del", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "列表", elements = elements)
        val taps = java.util.concurrent.atomic.AtomicInteger(0)
        h.service.afterTap = {
            val n = taps.incrementAndGet()
            h.service.current = snapshot(
                id = "s1",
                pageText = if (n == 1) "完成1" else "完成1 完成2",
                fingerprint = "fp-done-$n",
                contentVersion = 1L + n,
                elements = elements,
            )
        }
        val step1 = WorkflowStep(
            id = "s1", type = "tap", label = "删除记录1", packageName = "com.android.settings",
            target = Selector(text = "旧删除1", resourceId = "old1"),
            expect = Feature(type = "visible_text", text = "完成1"),
            waitAfterMs = 0, retry = 0,
        )
        val step2 = WorkflowStep(
            id = "s2", type = "tap", label = "删除记录2", packageName = "com.android.settings",
            target = Selector(text = "旧删除2", resourceId = "old2"),
            expect = Feature(type = "visible_text", text = "完成2"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(h, workflow("T4 两次重批", listOf(step1, step2)))
        assertEquals("state=${state.status} err=${state.error} reqs=${requests.map { it.title }}", TaskStatus.SUCCEEDED, state.status)
        assertEquals(2, provider.turns.size)
        assertEquals(2, requests.size)
        assertEquals(2, requests.map { it.instanceId }.distinct().size)
        assertTrue(requests.all { it.title.contains("删除") || it.riskLabel.contains("删除") })
        assertEquals(2, h.service.dispatchedActions.count { it.startsWith("tap:") || it.startsWith("tapElement:") })
        val saved = h.db.getRun(state.id)!!
        val actions = saved.steps.filter { it.iterationPath?.endsWith("repair[1]") == true }
        assertEquals(2, actions.size)
        assertTrue(actions.all { AiRepairRecordCodec.decode(it)!!.explicitlyApproved == true })
    }

    @Test
    fun t4EndToEndSecondSendBlockedAfterFirstRepairDispatch() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1, "send1"))) },
            { ModelDecision(null, listOf(tapCall("s1", 1, "send2"))) },
        ))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "s1", pageText = "聊天",
            elements = listOf(
                element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
            ),
        )
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "s2", pageText = "等待", fingerprint = "fp-wait",
                elements = listOf(
                    element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
                ),
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "old_send"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("T4 二次发送", listOf(step)))
        assertEquals(TaskStatus.FAILED, state.status)
        assertEquals("needs_user", state.errorCode)
        assertEquals(2, provider.turns.size)
        assertEquals("second send must never dispatch", 1, h.service.dispatchedActions.count { it.startsWith("tap:") || it.startsWith("tapElement:") })
        assertTrue(state.pendingVerify)
    }

    @Test
    fun t5MissingDatabaseStepRowRejectedByDraftBuilder() = runBlocking {
        val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "s1", pageText = "列表",
            elements = listOf(
                element(1, text = "确定", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
            ),
        )
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "s2", pageText = "已完成", fingerprint = "fp-done",
                elements = listOf(
                    element(1, text = "确定", viewId = "btn_delete", bounds = "10,10,90,90", clickable = true),
                ),
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "处理记录", packageName = "com.android.settings",
            target = Selector(text = "处理", resourceId = "row_delete"),
            expect = Feature(type = "visible_text", text = "已完成"),
            waitAfterMs = 0, retry = 0,
        )
        val wf = workflow("T5 缺行", listOf(step))
        val (state, _) = runWorkflowWithConfirmations(h, wf)
        assertEquals(TaskStatus.SUCCEEDED, state.status)
        val saved = h.db.getRun(state.id)!!
        val actionSeq = saved.steps.first { it.iterationPath == "1.repair[1]" }.seq
        h.db.writableDatabase.execSQL(
            "DELETE FROM run_steps WHERE run_id = ? AND seq = ?",
            arrayOf(state.id, actionSeq),
        )
        val broken = h.db.getRun(state.id)!!
        assertTrue(broken.steps.none { it.iterationPath == "1.repair[1]" })
        val result = AiRepairDraftBuilder.build(wf, broken)
        assertFalse("missing DB step row must be rejected", result.ok)
        assertTrue("error should mention sequence: ${result.error}", result.error.orEmpty().contains("序号"))
    }

    @Test
    fun h07FlowBudgetExpiryDuringRepairAfterDispatchKeepsPendingVerifyAndPausesMcp() = runBlocking {
        // T3 boundary: this case explicitly exercises the 2s FLOW budget expiring while the model
        // turn is pending after a real dispatch. The independent 30s single-turn model timeout is
        // covered by repairModelTurnTimeoutMs / controller tests in FrW16Round3PolicyTest.
        val base = 1_000L
        val t0 = System.nanoTime()
        val offset = java.util.concurrent.atomic.AtomicLong(0L)
        val clock: () -> Long = { base + offset.get() + (System.nanoTime() - t0) / 1_000_000L }
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1))) },
            {
                delay(2_000)
                ModelDecision(null, listOf(finishCall("完成", "已完成")))
            },
        ))
        val h = harness(provider, clock = clock, withTaskEngine = true)
        val elements = listOf(
            element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "首页", elements = elements)
        h.service.afterTap = {
            offset.set(1_800L)
            h.service.current = snapshot(id = "s2", pageText = "已点击", fingerprint = "fp-tapped", elements = elements)
        }
        val wf = workflow(
            "H07 单轮超时",
            listOf(
                WorkflowStep(
                    id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
                    target = Selector(text = "按钮", resourceId = "old_btn"), waitAfterMs = 0, retry = 0,
                ),
            ),
            policy = WorkflowPolicy(aiFallback = true, maxDurationMs = 2_000),
        )
        h.db.saveWorkflow(wf)
        val (approver, _) = startApprover(h)
        val first = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 20_000)
        assertTrue("first=$first", first is McpSubmitResult.Started)
        val second = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 20_000)
        assertTrue("second=$second", second is McpSubmitResult.Queued)
        val terminal = awaitTaskTerminal(h)
        assertEquals(TaskStatus.FAILED, terminal.status)
        assertEquals("ai_repair_timeout", terminal.errorCode)
        assertTrue("human check message missing: ${terminal.error}", terminal.error.orEmpty().contains("人工核实"))
        assertTrue(terminal.pendingVerify)
        val saved = awaitSavedTask(h, terminal.id)
        assertTrue(saved.pendingVerify)
        val stop = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[stop]" })!!
        assertEquals(true, stop.pendingSideEffect)
        val turnsAtTerminal = provider.turns.size
        delay(300)
        assertEquals(turnsAtTerminal, provider.turns.size)
        assertEquals(terminal.id, h.taskEngine!!.current.value?.id)
        assertEquals(true, h.taskEngine!!.current.value?.pendingVerify)
        approver.cancel()
    }

    @Test
    fun recordConfirmedStaleRepairStepKeepsExplicitlyApprovedAndNeverCountsAsSuccess() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1))) },
            { ModelDecision("无法继续", emptyList()) },
        ))
        val h = harness(provider)
        val elements = listOf(
            element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
            element(2, text = "列表", viewId = "row_1", bounds = "10,100,300,160", clickable = false),
        )
        h.service.current = snapshot(id = "s1", pageText = "列表", elements = elements)
        val confirmations = java.util.concurrent.atomic.AtomicInteger(0)
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
            target = Selector(text = "按钮", resourceId = "old_btn"),
            expect = Feature(type = "visible_text", text = "已完成"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(
            h, workflow("确认后 stale", listOf(step)),
        ) { _ ->
            if (confirmations.getAndIncrement() == 0) {
                // Page changes while the user is confirming: approval must be consumed but the
                // stale dispatch is rejected, and the failed step must retain explicitlyApproved.
                val changed = elements.map { if (it.id == 2) it.copy(text = "已完成") else it }
                h.service.current = snapshot(
                    id = "s-stale", pageText = "已完成", fingerprint = "fp-changed", elements = changed,
                )
            }
            ConfirmationChoice.APPROVED
        }
        // H-02/H-03: the stale non-dispatched action no longer counts as success; the page already
        // showed "已完成" during confirmation, so the run must fail and dispatch zero taps.
        assertEquals("state=${state.status} err=${state.error}", TaskStatus.FAILED, state.status)
        assertTrue("expected explicit approval request for the stale dispatch", requests.isNotEmpty())
        assertTrue("stale action must not be dispatched: ${h.service.dispatchedActions}", h.service.dispatchedActions.isEmpty())
        val saved = h.db.getRun(state.id)!!
        val failedStep = saved.steps.first { it.iterationPath == "1.repair[1]" }
        assertEquals("failed", failedStep.result)
        val failedRecord = AiRepairRecordCodec.decode(failedStep)!!
        assertEquals(true, failedRecord.explicitlyApproved)
        assertEquals(false, failedRecord.repairActionDispatched)
        assertFalse(saved.steps.any { it.iterationPath == "1.repair[verify]" && it.result == "success" })
    }

    @Test
    fun h02StaleCompletionBeforeSecondRealClickWithNoPageChangeFailsVerification() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1, "repair1"))) },
            { ModelDecision(null, listOf(tapCall("s-stale", 1, "repair2"))) },
            { ModelDecision(null, listOf(finishCall("已修复", "已完成"))) },
        ))
        val h = harness(provider)
        val elements = listOf(
            element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
            element(2, text = "列表", viewId = "row_1", bounds = "10,100,300,160", clickable = false),
        )
        h.service.current = snapshot(id = "s1", pageText = "列表", elements = elements)
        val confirmations = java.util.concurrent.atomic.AtomicInteger(0)
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
            target = Selector(text = "按钮", resourceId = "old_btn"),
            expect = Feature(type = "visible_text", text = "已完成"),
            timeoutMs = 100, waitAfterMs = 0, retry = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(
            h, workflow("stale 后旧基线", listOf(step)),
        ) { _ ->
            if (confirmations.getAndIncrement() == 0) {
                // "已完成" appears while the user is confirming the first (stale -> not dispatched)
                // action. The second real click leaves the page unchanged; its pre-action baseline
                // must include the already-visible feature so verification fails.
                val changed = elements.map { if (it.id == 2) it.copy(text = "已完成") else it }
                h.service.current = snapshot(
                    id = "s-stale", pageText = "已完成", fingerprint = "fp-changed", elements = changed,
                )
            }
            ConfirmationChoice.APPROVED
        }
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.FAILED, state.status)
        assertTrue("second real click must still request fresh confirmation", requests.size >= 2)
        assertEquals(
            "only the second attempt may dispatch",
            1,
            h.service.dispatchedActions.count { it.startsWith("tap:") || it.startsWith("tapElement:") },
        )
        val saved = h.db.getRun(state.id)!!
        val first = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals(false, first.repairActionDispatched)
        assertEquals(true, first.explicitlyApproved)
        val second = saved.steps.first { it.iterationPath == "1.repair[2]" }
        val secondRecord = AiRepairRecordCodec.decode(second)!!
        assertEquals("success", second.result)
        assertEquals(true, secondRecord.repairActionDispatched)
        assertFalse(
            "feature that appeared before the second real click must not count as repaired",
            saved.steps.any { it.iterationPath?.endsWith(".repair[verify]") == true && it.result == "success" },
        )
    }

    @Test
    fun b02UnboundTypePreconditionSceneSwitchBeforeFirstExecutionSnapshotNeverWritesB() = runBlocking {
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(typeCall("sB", 1)))
        }))
        val h = harness(provider)
        val aElements = listOf(
            element(
                1, text = "", viewId = "et_input", className = "android.widget.EditText",
                editable = true, clickable = true, packageName = "com.example.a",
            ),
        )
        val bElements = listOf(
            element(
                1, text = "", viewId = "et_input", className = "android.widget.EditText",
                editable = true, clickable = true, packageName = "com.example.b",
            ),
        )
        h.service.current = snapshot(
            id = "sA", packageName = "com.example.a", windowPackages = listOf("com.example.a"),
            windowIdentity = "id=1|title=A|class=Form", pageText = "A表单标题", elements = aElements,
        )
        val captures = java.util.concurrent.atomic.AtomicInteger(0)
        h.service.onCapture = {
            if (captures.incrementAndGet() >= 2) {
                h.service.current = snapshot(
                    id = "sB", packageName = "com.example.b", windowPackages = listOf("com.example.b"),
                    windowIdentity = "id=2|title=B|class=Form", pageText = "B页面", elements = bElements,
                )
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "type", label = "输入", packageName = null,
            target = Selector(resourceId = "et_input"), text = "hello",
            precondition = Feature(type = "visible_text", text = "A表单标题"),
            timeoutMs = 300, waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("B02 前置现场", listOf(step)))
        assertTrue("A->B after precondition must not succeed: ${state.status}", state.status != TaskStatus.SUCCEEDED)
        assertTrue("must not dispatch type into B: ${h.service.dispatchedActions}", h.service.dispatchedActions.none { it.startsWith("type") })
        assertTrue("must not invoke B receiver at all: ${h.service.actions}", h.service.actions.none { it.startsWith("type") })
        assertTrue(
            "failure must stay on the verified scene: ${state.error}",
            state.errorCode == "needs_user" || state.errorCode == "wrong_package",
        )
    }

    private suspend fun runTypeResolveWindowSwitchCase(
        provider: ScriptedProvider,
        onConfirmation: (ConfirmationRequest) -> ConfirmationChoice = { ConfirmationChoice.APPROVED },
    ): Triple<ActiveRunState, Harness, List<ConfirmationRequest>> {
        val h = harness(provider)
        fun w1() = snapshot(
            id = "w1", pageText = "表单", windowIdentity = "id=1|title=W1|class=FormActivity",
            elements = listOf(
                element(
                    1, text = "输入框", viewId = "et_input", bounds = "10,10,90,90",
                    className = "android.widget.EditText", editable = true, clickable = true,
                    formContext = "form1",
                ),
            ),
        )
        fun w2() = snapshot(
            id = "w2", pageText = "表单", windowIdentity = "id=2|title=W2|class=FormActivity",
            elements = listOf(
                element(
                    1, text = "输入框", viewId = "et_input", bounds = "10,10,90,90",
                    className = "android.widget.EditText", editable = true, clickable = true,
                    formContext = "form1",
                ),
            ),
        )
        h.service.current = w1()
        val switched = java.util.concurrent.atomic.AtomicBoolean(false)
        h.service.liveScopeOverride = {
            if (switched.compareAndSet(false, true)) {
                // Same package, different window W2, same resource id/bounds: the switch happens
                // during resolveLiveTargetScope of the deterministic type step.
                h.service.current = w2()
                val snap = h.service.current
                LiveTargetScope(
                    TargetLookupStatus.FOUND, snap.elements.first(), snap.elements, snap.packageName,
                    snap.windowVersion + 1, snap.contentVersion + 1, snap.windowIdentity,
                )
            } else {
                val snap = h.service.current
                val lookup = it?.let { sel -> WorkflowTargetPolicy.resolveTreeTarget(snap.elements, sel) }
                val target = (lookup as? WorkflowTargetLookup.Found)?.target
                val status = when (lookup) {
                    is WorkflowTargetLookup.Found -> TargetLookupStatus.FOUND
                    WorkflowTargetLookup.NotFound, null -> TargetLookupStatus.NOT_FOUND
                    WorkflowTargetLookup.Ambiguous -> TargetLookupStatus.AMBIGUOUS
                }
                LiveTargetScope(
                    status, target, snap.elements, snap.packageName,
                    snap.windowVersion, snap.contentVersion, snap.windowIdentity,
                )
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "type", label = "输入文案", packageName = "com.android.settings",
            target = Selector(text = "输入框", resourceId = "et_input"), text = "hello",
            waitAfterMs = 0, retry = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(
            h, workflow("B02 解析换窗", listOf(step)), onConfirmation = onConfirmation,
        )
        return Triple(state, h, requests)
    }

    @Test
    fun b02TypeResolveWindowSwitchKeepsW1AuthorizationSeparateFromObservedW2Request() = runBlocking {
        val seen = CopyOnWriteArrayList<WorkflowRepairRequest>()
        val custom = object : WorkflowAiRepairRunner {
            override suspend fun repair(
                request: WorkflowRepairRequest,
                callbacks: dev.droidcue.app.agent.WorkflowRepairCallbacks,
            ): WorkflowRepairOutcome {
                seen += request
                return WorkflowRepairOutcome.Failed("stop", "stop", 0)
            }
        }
        val h = harness(ScriptedProvider(emptyList()), customRepairRunner = custom)
        fun w1() = snapshot(
            id = "w1", pageText = "表单", windowIdentity = "id=1|title=W1|class=FormActivity",
            elements = listOf(
                element(
                    1, text = "输入框", viewId = "et_input", bounds = "10,10,90,90",
                    className = "android.widget.EditText", editable = true, clickable = true,
                    formContext = "form1",
                ),
            ),
        )
        fun w2() = snapshot(
            id = "w2", pageText = "表单", windowIdentity = "id=2|title=W2|class=FormActivity",
            elements = listOf(
                element(
                    1, text = "输入框", viewId = "et_input", bounds = "10,10,90,90",
                    className = "android.widget.EditText", editable = true, clickable = true,
                    formContext = "form1",
                ),
            ),
        )
        h.service.current = w1()
        h.service.liveScopeOverride = {
            h.service.current = w2()
            val snap = h.service.current
            LiveTargetScope(
                TargetLookupStatus.FOUND, snap.elements.first(), snap.elements, snap.packageName,
                snap.windowVersion + 1, snap.contentVersion + 1, snap.windowIdentity,
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "type", label = "输入文案", packageName = "com.android.settings",
            target = Selector(text = "输入框", resourceId = "et_input"), text = "hello",
            waitAfterMs = 0, retry = 0,
        )
        val state = runWorkflowWithConfirmations(h, workflow("B02 解析换窗", listOf(step))).first
        assertTrue(state.status != TaskStatus.SUCCEEDED)
        val req = seen.single()
        assertEquals("com.android.settings", req.scenePackage)
        assertEquals("id=1|title=W1|class=FormActivity", req.sceneWindowIdentity)
        assertEquals("et_input", req.sceneInputTarget?.viewId)
        assertEquals("id=1|title=W1|class=FormActivity", req.sceneInputTarget?.windowIdentity)
        assertEquals("id=2|title=W2|class=FormActivity", req.observedFailureWindowIdentity)
        assertTrue("scope switch must never dispatch type", h.service.dispatchedActions.none { it.startsWith("type") })
    }

    @Test
    fun b02TypeResolveWindowSwitchIntoW2RequiresExplicitConfirmationAndDeniedNeverWrites() = runBlocking {
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(typeCall("w2", 1)))
        }))
        val (state, h, requests) = runTypeResolveWindowSwitchCase(provider) { ConfirmationChoice.DENIED }
        assertTrue("W2 same-id receiver must require explicit confirmation request", requests.isNotEmpty())
        assertTrue("W2 same-id receiver must require explicit confirmation", h.service.actions.any { it.startsWith("type:") || it.startsWith("typeSelector:") } == false)
        assertTrue("denied confirmation must never write W2", h.service.dispatchedActions.none { it.startsWith("type") })
        assertTrue(state.status != TaskStatus.SUCCEEDED)
    }

    @Test
    fun h01MixedTextFieldRowsCoordinateRequiresApprovalAndDeniedNeverDispatches() = runBlocking {
        val selector = Selector(contentDescription = "确定", resourceId = "btn_ok", bounds = "100,900,300,950")
        val rowsForCount = listOf(
            element(1, text = "", description = "确定", viewId = "btn_ok", bounds = "100,100,300,200", clickable = true),
            element(2, text = "确定", description = "", viewId = "btn_ok", bounds = "100,500,300,600", clickable = true),
        )
        assertEquals(
            "mixed description/text rows with the same resource id must both count as candidates",
            2,
            WorkflowTargetPolicy.semanticCandidateCount(selector, rowsForCount),
        )
        fun runCase(approve: Boolean): Pair<ActiveRunState, Harness> = runBlocking {
            val provider = ScriptedProvider(listOf({
                ModelDecision(null, listOf(
                    ModelToolCall(
                        id = "coord_mixed", name = "tap",
                        arguments = buildJsonObject {
                            put("snapshotId", "s1"); put("x", 200); put("y", 550)
                        },
                    ),
                ))
            }))
            val h = harness(provider)
            val rows = listOf(
                element(1, text = "", description = "确定", viewId = "btn_ok", bounds = "100,100,300,200", clickable = true),
                element(2, text = "确定", description = "", viewId = "btn_ok", bounds = "100,500,300,600", clickable = true),
            )
            h.service.current = snapshot(id = "s1", pageText = "确定", elements = rows)
            h.service.afterTapAt = {
                h.service.current = snapshot(id = "s2", pageText = "已完成", fingerprint = "fp-done", elements = rows)
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "点击确定", packageName = "com.android.settings",
                target = selector,
                expect = Feature(type = "visible_text", text = "已完成"),
                waitAfterMs = 0, retry = 0,
            )
            val result = runWorkflowWithConfirmations(
                h, workflow("H01 混合字段行", listOf(step)),
            ) { if (approve) ConfirmationChoice.APPROVED else ConfirmationChoice.DENIED }
            result.first to h
        }
        val (deniedState, deniedHarness) = runCase(approve = false)
        assertTrue(deniedState.status != TaskStatus.SUCCEEDED)
        assertTrue("mixed-field second row must not auto-click: ${deniedHarness.service.actions}", deniedHarness.service.actions.none { it.startsWith("tapAt") })
        assertTrue(deniedHarness.service.dispatchedActions.isEmpty())
        val (approvedState, approvedHarness) = runCase(approve = true)
        assertEquals("state=${approvedState.status} err=${approvedState.error}", TaskStatus.SUCCEEDED, approvedState.status)
        assertTrue(approvedHarness.service.dispatchedActions.any { it.startsWith("tapAt:200") })
    }

    @Test
    fun h02EnglishNegativeEvidenceAndChineseNegatedVisibleTextAreRejected() = runBlocking {
        val steps = listOf<Pair<String, suspend (Harness) -> Pair<ActiveRunState, Harness>>>()
        // English negative evidence: contains "Send" + "success" but is an explicit failure.
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1))) },
            { ModelDecision(null, listOf(finishCall("done", "Send unsuccessful"))) },
        ))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "s1", pageText = "Home",
            elements = listOf(element(1, text = "Send", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true)),
        )
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "s2", pageText = "Send unsuccessful", fingerprint = "fp-unsuccessful",
                elements = listOf(element(1, text = "Send", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true)),
            )
        }
        val sendStep = WorkflowStep(
            id = "s1", type = "tap", label = "Send", packageName = "com.android.settings",
            target = Selector(text = "Send", resourceId = "old_send"),
            waitAfterMs = 0, retry = 0,
        )
        val (negState, _) = runWorkflowWithConfirmations(h, workflow("H02 英文否定证据", listOf(sendStep)))
        assertEquals("state=${negState.status} err=${negState.error}", TaskStatus.FAILED, negState.status)
        val negSaved = h.db.getRun(negState.id)!!
        assertFalse(negSaved.steps.any { it.iterationPath == "1.repair[verify]" && it.result == "success" })

        // Chinese visible_text="成功" must NOT match "发送不成功".
        var now = 1_000L
        val negH = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms })
        negH.service.current = snapshot(id = "s1", pageText = "发送不成功")
        val waitStep = WorkflowStep(
            id = "s1", type = "wait_for", label = "等待成功", packageName = "com.android.settings",
            expect = Feature(type = "visible_text", text = "成功"),
            timeoutMs = 300, waitAfterMs = 0, retry = 0,
        )
        val (waitState, _) = runWorkflowWithConfirmations(
            negH, workflow("H02 否定特征", listOf(waitStep), WorkflowPolicy(aiFallback = false)),
        )
        assertEquals("negated visible_text must not satisfy the wait", TaskStatus.FAILED, waitState.status)
    }

    @Test
    fun h02EnglishPositiveEvidenceIsAcceptedByProductionVerifier() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1))) },
            { ModelDecision(null, listOf(finishCall("done", "Send successful"))) },
        ))
        val h = harness(provider)
        h.service.current = snapshot(
            id = "s1", pageText = "Home",
            elements = listOf(element(1, text = "Send", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true)),
        )
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "s2", pageText = "Send successful", fingerprint = "fp-successful",
                elements = listOf(element(1, text = "Send", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true)),
            )
        }
        val sendStep = WorkflowStep(
            id = "s1", type = "tap", label = "Send", packageName = "com.android.settings",
            target = Selector(text = "Send", resourceId = "old_send"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("H02 英文正例", listOf(sendStep)))
        assertEquals("state=${state.status} err=${state.error}", TaskStatus.SUCCEEDED, state.status)
        val saved = h.db.getRun(state.id)!!
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[verify]" && it.result == "success" })
    }

    @Test
    fun h07DeterministicDispatchedReadbackTimeoutKeepsPendingVerifyAndPausesMcp() = runBlocking {
        var now = 1_000L
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(tapCall("s1", 1)))
        }))
        val h = harness(provider, clock = { now }, pause = { ms -> now += ms }, withTaskEngine = true)
        val elements = listOf(
            element(1, text = "发送", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "旧页", elements = elements)
        val taps = java.util.concurrent.atomic.AtomicInteger(0)
        h.service.afterTap = {
            if (taps.incrementAndGet() == 1) {
                h.service.current = snapshot(id = "s2", pageText = "完成1", fingerprint = "fp-done1", elements = elements)
            }
            // Second tap is the deterministic continuation send; it leaves "已发送" absent.
        }
        val step1 = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "old_send"),
            expect = Feature(type = "visible_text", text = "完成1"),
            waitAfterMs = 0, retry = 0,
        )
        val step2 = WorkflowStep(
            id = "s2", type = "tap", label = "确认发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "btn_new"),
            expect = Feature(type = "visible_text", text = "已发送"),
            timeoutMs = 5_000, waitAfterMs = 0, retry = 0,
        )
        val wf = workflow(
            "H07 确定性续跑派发超时",
            listOf(step1, step2),
            WorkflowPolicy(aiFallback = true, maxDurationMs = 1_200),
        )
        h.db.saveWorkflow(wf)
        val (approver, _) = startApprover(h)
        val first = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 20_000)
        assertTrue("first=$first", first is McpSubmitResult.Started)
        val second = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 20_000)
        assertTrue("second=$second", second is McpSubmitResult.Queued)
        val terminal = awaitTaskTerminal(h)
        assertEquals("err=${terminal.error} code=${terminal.errorCode}", TaskStatus.FAILED, terminal.status)
        assertEquals("ai_repair_timeout", terminal.errorCode)
        assertTrue("human verify hint missing: ${terminal.error}", terminal.error.orEmpty().contains("人工核实"))
        assertTrue(terminal.pendingVerify)
        val saved = awaitSavedTask(h, terminal.id)
        assertTrue(saved.pendingVerify)
        assertEquals(1, provider.turns.size)
        assertTrue(
            "deterministic continuation must have been dispatched once",
            h.service.dispatchedActions.count { it.startsWith("tap:") || it.startsWith("tapElement:") } == 2,
        )
        val turnsAtTerminal = provider.turns.size
        delay(300)
        assertEquals("queued MCP task must stay paused", turnsAtTerminal, provider.turns.size)
        assertEquals(terminal.id, h.taskEngine!!.current.value?.id)
        assertEquals(true, h.taskEngine!!.current.value?.pendingVerify)
        approver.cancel()
    }

    @Test
    fun h07VerifiedStepClearsPendingSideEffectAndLaterUndispatchedFailureDoesNotInherit() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1))) },
            { ModelDecision("无法完成", emptyList()) },
        ))
        val h = harness(provider)
        val elements = listOf(
            element(1, text = "发送", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "旧页", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(id = "s2", pageText = "完成1", fingerprint = "fp-done1", elements = elements)
        }
        val step1 = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "old_send"),
            expect = Feature(type = "visible_text", text = "完成1"),
            waitAfterMs = 0, retry = 0,
        )
        val step2 = WorkflowStep(
            id = "s2", type = "tap", label = "点击缺失目标", packageName = "com.android.settings",
            target = Selector(text = "不存在", resourceId = "missing_row"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(
            h, workflow("H07 跨步未决清理", listOf(step1, step2)),
        )
        assertEquals("state=${state.status} err=${state.error}", TaskStatus.FAILED, state.status)
        assertFalse("verified step1 pending side effect must not leak into step2", state.pendingVerify)
        assertFalse("unverified hint must not appear: ${state.error}", state.error.orEmpty().contains("人工核实"))
        val saved = h.db.getRun(state.id)!!
        val stop = saved.steps.first { it.iterationPath == "2.repair[stop]" }
        assertTrue(AiRepairRecordCodec.decode(stop)!!.pendingSideEffect != true)
    }

    @Test
    fun recordConfirmedTerminalTimeoutKeepsExplicitlyApproved() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(1_000L)
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(tapCall("s1", 1)))
        }))
        val h = harness(provider, clock = { now.get() }, pause = { ms -> now.addAndGet(ms) })
        val elements = listOf(
            element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "列表", elements = elements)
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
            target = Selector(text = "按钮", resourceId = "old_btn"),
            waitAfterMs = 0, retry = 0,
        )
        val wf = workflow("记录确认后 Terminal 超时", listOf(step), WorkflowPolicy(aiFallback = true, maxDurationMs = 4_000))
        // Approval succeeds normally; the flow budget expires during post-approval foreground restore
        // and before dispatch.
        h.service.afterReturnToForeground = { now.set(6_000L) }
        val (state, requests) = runWorkflowWithConfirmations(h, wf) { ConfirmationChoice.APPROVED }
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.FAILED, state.status)
        assertTrue("expected approval request", requests.isNotEmpty())
        assertTrue("pre-dispatch timeout must not dispatch", h.service.dispatchedActions.isEmpty())
        val saved = h.db.getRun(state.id)!!
        val action = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals(true, action.explicitlyApproved)
        assertEquals(false, action.repairActionDispatched)
        val stop = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[stop]" })!!
        assertEquals(true, stop.explicitlyApproved)
    }

    @Test
    fun recordPostActionSystemDialogKeepsNeedsUserCodeAndPendingVerify() = runBlocking {
        var now = 1_000L
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(tapCall("s1", 1)))
        }))
        val h = harness(provider, clock = { now }, pause = { ms -> now += ms })
        val elements = listOf(
            element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "列表", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "dialog", packageName = "com.android.permissioncontroller",
                windowPackages = listOf("com.android.permissioncontroller"),
                windowIdentity = "id=9|title=Permission|class=GrantActivity",
                elements = emptyList(),
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
            target = Selector(text = "按钮", resourceId = "old_btn"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("记录动作后权限弹窗", listOf(step)))
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.FAILED, state.status)
        assertEquals("system permission dialog must stay needs_user, not secure_blocked", "needs_user", state.errorCode)
        assertTrue("dispatched action before dialog keeps pendingVerify", state.pendingVerify)
        assertTrue("pending hint missing: ${state.error}", state.error.orEmpty().contains("人工核实"))
        val saved = h.db.getRun(state.id)!!
        val action = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals(true, action.repairActionDispatched)
        assertEquals(true, action.explicitlyApproved)
        val stop = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[stop]" })!!
        assertEquals("needs_user", stop.endCode)
        assertEquals(true, stop.pendingSideEffect)
        assertEquals(true, stop.explicitlyApproved)
    }

    @Test
    fun recordConfirmedPreDispatchSystemDialogKeepsNeedsUserAndApproval() = runBlocking {
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(tapCall("s1", 1)))
        }))
        val h = harness(provider)
        val elements = listOf(
            element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "列表", elements = elements)
        h.service.afterReturnToForeground = {
            h.service.current = snapshot(
                id = "dialog", packageName = "com.android.permissioncontroller",
                windowPackages = listOf("com.android.permissioncontroller"),
                windowIdentity = "id=9|title=Permission|class=GrantActivity",
                elements = emptyList(),
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
            target = Selector(text = "按钮", resourceId = "old_btn"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(h, workflow("确认后派发前权限弹窗", listOf(step)))
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.FAILED, state.status)
        assertEquals("needs_user", state.errorCode)
        assertTrue("expected confirmation before pre-dispatch block", requests.isNotEmpty())
        assertTrue("blocked before dispatch must not tap", h.service.dispatchedActions.isEmpty())
        val saved = h.db.getRun(state.id)!!
        val action = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals(true, action.explicitlyApproved)
        assertEquals(false, action.repairActionDispatched)
        val stop = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[stop]" })!!
        assertEquals("needs_user", stop.endCode)
        assertEquals(true, stop.explicitlyApproved)
    }

    @Test
    fun recordDeterministicNoOpSuccessAtBudgetExpiryIsNotMarkedDispatched() = runBlocking {
        var now = 1_000L
        val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms })
        h.service.current = snapshot(
            id = "s1", pageText = "设置",
            elements = listOf(
                element(
                    1, text = "WLAN", viewId = "sw_wlan", className = "android.widget.Switch",
                    clickable = true, checkable = true, checked = true,
                ),
            ),
        )
        val scopeCalls = java.util.concurrent.atomic.AtomicInteger(0)
        h.service.liveScopeOverride = { selector ->
            if (scopeCalls.incrementAndGet() >= 2) now += 5_000L
            val snap = h.service.current
            val lookup = selector?.let { WorkflowTargetPolicy.resolveTreeTarget(snap.elements, it) }
            val target = (lookup as? WorkflowTargetLookup.Found)?.target
            val status = when (lookup) {
                is WorkflowTargetLookup.Found -> TargetLookupStatus.FOUND
                WorkflowTargetLookup.NotFound, null -> TargetLookupStatus.NOT_FOUND
                WorkflowTargetLookup.Ambiguous -> TargetLookupStatus.AMBIGUOUS
            }
            LiveTargetScope(
                status, target, snap.elements, snap.packageName,
                snap.windowVersion, snap.contentVersion, snap.windowIdentity,
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "set_toggle", label = "开启 WLAN", packageName = "com.android.settings",
            target = Selector(text = "WLAN", resourceId = "sw_wlan"), value = true,
            waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(
            h,
            workflow("记录 no-op 过期", listOf(step), WorkflowPolicy(aiFallback = false)),
            maxDurationMs = 2_000,
        )
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.FAILED, state.status)
        assertEquals("timeout", state.errorCode)
        assertFalse("no-op timeout must not carry pendingVerify", state.pendingVerify)
        assertTrue(h.service.dispatchedActions.isEmpty())
        val saved = h.db.getRun(state.id)!!
        val failed = saved.steps.first { it.iterationPath == "1" }
        assertFalse(
            "timeout on no-op success must not record dispatched=true: ${failed.postcheck}",
            failed.postcheck.orEmpty().contains("已派发"),
        )
    }

    @Test
    fun recordRepairWaitForSuccessSnapshotExpiryDoesNotFakeRepairDispatch() = runBlocking {
        var now = 1_000L
        var waitingFor = false
        val provider = ScriptedProvider(listOf({
            waitingFor = true
            ModelDecision(null, listOf(waitForCall("s1", "完成", 1000, "wait_done")))
        }))
        val h = harness(provider, clock = { now }, pause = { ms -> now += ms })
        h.service.current = snapshot(id = "s1", pageText = "等待")
        h.service.onCapture = {
            if (waitingFor) {
                now += 800L
                if (h.service.current.pageText != "完成") {
                    h.service.current = snapshot(id = "s1", pageText = "完成", fingerprint = "fp-done")
                }
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击缺失按钮", packageName = "com.android.settings",
            target = Selector(text = "按钮", resourceId = "missing_btn"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(
            h,
            workflow("记录修复 wait_for 成功抓快照过期", listOf(step), WorkflowPolicy(aiFallback = true, maxDurationMs = 1_500)),
        )
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.FAILED, state.status)
        assertEquals("ai_repair_timeout", state.errorCode)
        assertFalse("read-only wait_for success must not fake a pending repair dispatch", state.pendingVerify)
        assertFalse("human verify hint must not be invented: ${state.error}", state.error.orEmpty().contains("人工核实"))
        val saved = h.db.getRun(state.id)!!
        val action = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals("wait_for", action.tool)
        assertEquals(false, action.repairActionDispatched)
        val stop = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[stop]" })!!
        assertTrue(stop.pendingSideEffect != true)
    }

    @Test
    fun t4SamePageSameRepairSessionReapprovalAfterRevokedStaleApproval() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(tapCall("s1", 1, "repair1"))) },
            { ModelDecision(null, listOf(tapCall("s1", 1, "repair2"))) },
        ))
        val h = harness(provider)
        val elements = listOf(
            element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
            element(2, text = "列表", viewId = "row_1", bounds = "10,100,300,160", clickable = false),
        )
        val original = snapshot(id = "s1", pageText = "列表", fingerprint = "fp-list", elements = elements)
        val stale = snapshot(
            id = "s-stale", pageText = "列表", fingerprint = "fp-stale",
            elements = elements + element(3, text = "加载中", viewId = "loading", bounds = "10,300,300,340", clickable = false),
        )
        val done = snapshot(id = "s1", pageText = "已完成", fingerprint = "fp-done", elements = elements)
        h.service.current = original
        val confirmations = java.util.concurrent.atomic.AtomicInteger(0)
        val captureState = java.util.concurrent.atomic.AtomicInteger(0)
        val restoreOnCapture = java.util.concurrent.atomic.AtomicBoolean(false)
        h.service.onCapture = {
            if (restoreOnCapture.get()) {
                val count = captureState.incrementAndGet()
                if (count >= 2) {
                    restoreOnCapture.set(false)
                    h.service.current = original
                }
            }
        }
        h.service.afterTap = { h.service.current = done }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
            target = Selector(text = "按钮", resourceId = "old_btn"),
            expect = Feature(type = "visible_text", text = "已完成"),
            waitAfterMs = 0, retry = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(
            h, workflow("T4 同页同会话重审", listOf(step)),
        ) { _ ->
            if (confirmations.getAndIncrement() == 0) {
                // First approval is revoked by a transient page change during pre-dispatch verify;
                // the next capture returns the EXACT same page/snapshot fingerprint, so the second
                // action still needs a fresh approval in the same repair session and same step.
                h.service.current = stale
                restoreOnCapture.set(true)
                captureState.set(0)
            }
            ConfirmationChoice.APPROVED
        }
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.SUCCEEDED, state.status)
        assertEquals("both attempts on the same page/session must request their own approval", 2, requests.size)
        assertEquals(2, requests.map { it.instanceId }.distinct().size)
        assertEquals("only the second (re-approved) action may dispatch", 1, h.service.dispatchedActions.count { it.startsWith("tap:") || it.startsWith("tapElement:") })
        val saved = h.db.getRun(state.id)!!
        val first = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals(false, first.repairActionDispatched)
        assertEquals(true, first.explicitlyApproved)
        val second = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[2]" })!!
        assertEquals(true, second.repairActionDispatched)
        assertEquals(true, second.explicitlyApproved)
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[verify]" && it.result == "success" })
    }

    @Test
    fun b02SameWindowPreconditionTypeFieldSwapRequiresExplicitConfirmationAndDeniedNeverWrites() = runBlocking {
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(typeCall("sB", 1)))
        }))
        val h = harness(provider)
        fun form(formContext: String, bounds: String, snapId: String): UiSnapshot = snapshot(
            id = snapId,
            packageName = "com.android.settings",
            windowIdentity = "id=1|title=Form|class=FormActivity",
            pageText = "表单 $formContext",
            fingerprint = "fp-$snapId",
            elements = listOf(
                element(
                    1, text = "", viewId = "et_input", bounds = bounds,
                    className = "android.widget.EditText", editable = true, clickable = true,
                    formContext = formContext,
                ),
            ),
        )
        h.service.current = form("formA", "10,10,90,90", "sA")
        val captures = java.util.concurrent.atomic.AtomicInteger(0)
        h.service.onCapture = {
            if (captures.incrementAndGet() >= 2) {
                h.service.current = form("formB", "10,110,90,190", "sB")
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "type", label = "输入", packageName = "com.android.settings",
            target = Selector(resourceId = "et_input"), text = "hello",
            precondition = Feature(type = "element_exists", selector = Selector(resourceId = "et_input")),
            timeoutMs = 300, waitAfterMs = 0, retry = 0,
        )
        val (state, requests) = runWorkflowWithConfirmations(
            h, workflow("B02 同窗换表单", listOf(step)),
        ) { ConfirmationChoice.DENIED }
        assertTrue(
            "same-window same-id field swap must require explicit confirmation (state=${state.status} err=${state.error})",
            requests.isNotEmpty(),
        )
        assertTrue("denied confirmation must never type into form B: ${h.service.actions}", h.service.actions.none { it.startsWith("type") })
        assertTrue("denied confirmation must never dispatch into form B", h.service.dispatchedActions.none { it.startsWith("type") })
        assertTrue(state.status != TaskStatus.SUCCEEDED)
    }

    @Test
    fun h02ShortPhraseAndResultNegationRejectedAcrossWaitExpectAndFinishPaths() = runBlocking {
        fun virtualHarness(provider: ScriptedProvider): Pair<Harness, () -> Long> {
            var now = 1_000L
            val h = harness(provider, clock = { now }, pause = { ms -> now += ms })
            return h to ({ now })
        }
        suspend fun runWait(page: String, expectText: String): TaskStatus {
            val (h, _) = virtualHarness(ScriptedProvider(emptyList()))
            h.service.current = snapshot(id = "s1", pageText = page)
            val step = WorkflowStep(
                id = "s1", type = "wait_for", label = "等待", packageName = "com.android.settings",
                expect = Feature(type = "visible_text", text = expectText),
                timeoutMs = 300, waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("H02 wait $page", listOf(step), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        assertEquals(TaskStatus.FAILED, runWait("发送成功：否", "成功"))
        assertEquals(TaskStatus.FAILED, runWait("Send not yet successful", "successful"))
        assertEquals(TaskStatus.FAILED, runWait("Send successful: false", "success"))
        assertEquals(TaskStatus.FAILED, runWait("Send completed: no", "complete"))
        assertEquals(TaskStatus.SUCCEEDED, runWait("Send successful: true", "success"))
        assertEquals(TaskStatus.SUCCEEDED, runWait("Send completed", "complete"))
        assertEquals(TaskStatus.SUCCEEDED, runWait("发送成功", "成功"))
        assertEquals(TaskStatus.SUCCEEDED, runWait("Send successful", "successful"))
        assertEquals(TaskStatus.FAILED, runWait("Send successful:\nfalse", "Send successful:"))
        assertEquals(TaskStatus.FAILED, runWait("Send completed:\nno", "Send completed:"))
        assertEquals(TaskStatus.SUCCEEDED, runWait("Send successful:\ntrue", "Send successful:"))
        assertEquals(TaskStatus.FAILED, runWait("发送成功：\n否", "发送成功："))
        assertEquals(TaskStatus.SUCCEEDED, runWait("发送成功：\n是", "发送成功："))
        assertEquals(TaskStatus.FAILED, runWait("发送成功\nfalse", "发送成功"))
        assertEquals(TaskStatus.FAILED, runWait("发送成功\nno", "发送成功"))
        assertEquals(TaskStatus.FAILED, runWait("发送成功：\nfalse", "成功"))
        assertEquals(TaskStatus.FAILED, runWait("发送成功：\nno", "成功"))
        assertEquals(TaskStatus.FAILED, runWait("发送成功：\nfalse", "发送成功："))
        assertEquals(TaskStatus.FAILED, runWait("发送成功：\nno", "发送成功："))
        assertEquals(TaskStatus.SUCCEEDED, runWait("发送成功：\ntrue", "成功"))
        assertEquals(TaskStatus.SUCCEEDED, runWait("发送成功：\ntrue", "发送成功："))

        suspend fun runExpect(pageAfter: String, expectText: String): TaskStatus {
            val (h, _) = virtualHarness(ScriptedProvider(emptyList()))
            val elements = listOf(element(1, text = "发送", viewId = "btn_send", bounds = "10,10,90,90", clickable = true))
            h.service.current = snapshot(id = "s1", pageText = "首页", elements = elements)
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2", pageText = pageAfter, fingerprint = "fp-${pageAfter.hashCode()}", elements = elements,
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
                target = Selector(text = "发送"),
                expect = Feature(type = "visible_text", text = expectText),
                timeoutMs = 150, waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("H02 expect $pageAfter", listOf(step), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        assertEquals(TaskStatus.FAILED, runExpect("发送成功：否", "成功"))
        assertEquals(TaskStatus.FAILED, runExpect("Send not yet successful", "successful"))
        assertEquals(TaskStatus.FAILED, runExpect("Send successful: false", "success"))
        assertEquals(TaskStatus.FAILED, runExpect("Send completed: no", "complete"))
        assertEquals(TaskStatus.SUCCEEDED, runExpect("Send successful: true", "success"))
        assertEquals(TaskStatus.SUCCEEDED, runExpect("Send completed", "complete"))
        assertEquals(TaskStatus.SUCCEEDED, runExpect("发送成功", "成功"))
        assertEquals(TaskStatus.SUCCEEDED, runExpect("Send successful", "successful"))
        assertEquals(TaskStatus.FAILED, runExpect("Send successful:\nfalse", "Send successful:"))
        assertEquals(TaskStatus.FAILED, runExpect("Send completed:\nno", "Send completed:"))
        assertEquals(TaskStatus.SUCCEEDED, runExpect("Send successful:\ntrue", "Send successful:"))
        assertEquals(TaskStatus.FAILED, runExpect("发送成功：\n否", "发送成功："))
        assertEquals(TaskStatus.SUCCEEDED, runExpect("发送成功：\n是", "发送成功："))
        assertEquals(TaskStatus.FAILED, runExpect("发送成功\nfalse", "发送成功"))
        assertEquals(TaskStatus.FAILED, runExpect("发送成功\nno", "发送成功"))
        assertEquals(TaskStatus.FAILED, runExpect("发送成功：\nfalse", "成功"))
        assertEquals(TaskStatus.FAILED, runExpect("发送成功：\nno", "成功"))
        assertEquals(TaskStatus.FAILED, runExpect("发送成功：\nfalse", "发送成功："))
        assertEquals(TaskStatus.FAILED, runExpect("发送成功：\nno", "发送成功："))
        assertEquals(TaskStatus.SUCCEEDED, runExpect("发送成功：\ntrue", "成功"))
        assertEquals(TaskStatus.SUCCEEDED, runExpect("发送成功：\ntrue", "发送成功："))

        suspend fun runFinish(
            pageAfter: String,
            evidence: String,
            targetText: String,
            bodyText: String? = null,
        ): TaskStatus {
            val provider = ScriptedProvider(listOf(
                { ModelDecision(null, listOf(tapCall("s1", 1))) },
                { ModelDecision(null, listOf(finishCall("done", evidence))) },
            ))
            val h = harness(provider)
            val elements = listOf(
                element(1, text = targetText, viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
            )
            val afterElements = if (bodyText == null) elements else elements + element(
                2, text = bodyText, viewId = "txt_result", bounds = "10,110,90,190", clickable = false,
            )
            h.service.current = snapshot(id = "s1", pageText = "首页", elements = elements)
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2", pageText = pageAfter, fingerprint = "fp-${pageAfter.hashCode()}", elements = afterElements,
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = targetText, packageName = "com.android.settings",
                target = Selector(text = targetText, resourceId = "old_send"), waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("H02 finish $pageAfter", listOf(step)),
            ).first.status
        }
        assertEquals(TaskStatus.FAILED, runFinish("Send not yet successful", "Send not yet successful", "Send"))
        assertEquals(TaskStatus.FAILED, runFinish("Send successful: false", "Send successful: false", "Send"))
        assertEquals(TaskStatus.FAILED, runFinish("Send completed: no", "Send completed: no", "Send"))
        assertEquals(TaskStatus.FAILED, runFinish("发送成功：否", "发送成功：否", "发送"))
        assertEquals(
            TaskStatus.FAILED,
            runFinish("发送成功：\nfalse", "发送成功：", "发送", bodyText = "发送成功：\nfalse"),
        )
        assertEquals(
            TaskStatus.FAILED,
            runFinish("发送成功：\nno", "发送成功：", "发送", bodyText = "发送成功：\nno"),
        )
        assertEquals(
            TaskStatus.SUCCEEDED,
            runFinish("发送成功：\ntrue", "发送成功：", "发送", bodyText = "发送成功：\ntrue"),
        )
        assertEquals(TaskStatus.SUCCEEDED, runFinish("Send successful: true", "Send successful: true", "Send"))
        assertEquals(TaskStatus.SUCCEEDED, runFinish("Send completed", "Send completed", "Send"))
        assertEquals(TaskStatus.SUCCEEDED, runFinish("Send successful", "Send successful", "Send"))
        assertEquals(TaskStatus.SUCCEEDED, runFinish("发送成功", "发送成功", "发送"))
        // H-02/H-03 (round 8): a line match must keep the complete multi-line label context, so a
        // following negative result cannot be truncated into a positive finish evidence.
        assertEquals(
            TaskStatus.FAILED,
            runFinish("Send successful:\nfalse", "Send successful:", "Send", bodyText = "Send successful:\nfalse"),
        )
        assertEquals(
            TaskStatus.FAILED,
            runFinish("Send completed:\nno", "Send completed:", "Send", bodyText = "Send completed:\nno"),
        )
        assertEquals(
            TaskStatus.SUCCEEDED,
            runFinish(
                "Send successful:\ntrue", "Send successful:\ntrue", "Send",
                bodyText = "Send successful:\ntrue",
            ),
        )
    }

    @Test
    fun h02AdjacentControlResultsRejectExplicitNegationAndAcceptCompletePositiveResult() = runBlocking {
        // H-02/H-03 (round 9): production-form result area made of two adjacent non-interactive
        // TextViews (title + value). evidence matching the title must keep the adjacent value as
        // its result context; complete-result evidence assembled from both controls must match.
        suspend fun runFinishAdjacent(
            title: String,
            value: String,
            evidence: String,
            targetText: String = "Send",
            extra: List<ScreenElement> = emptyList(),
        ): TaskStatus {
            val provider = ScriptedProvider(listOf(
                { ModelDecision(null, listOf(tapCall("s1", 1))) },
                { ModelDecision(null, listOf(finishCall("done", evidence))) },
            ))
            val h = harness(provider)
            val targetElements = listOf(
                element(1, text = targetText, viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
            )
            val resultElements = listOf(
                element(
                    2, text = title, viewId = "txt_result_title", bounds = "10,110,90,150",
                    className = "android.widget.TextView", clickable = false,
                ),
                element(
                    3, text = value, viewId = "txt_result_value", bounds = "10,150,90,190",
                    className = "android.widget.TextView", clickable = false,
                ),
            ) + extra
            val pageText = (listOf(title, value) + extra.map { it.text }).joinToString("\n")
            h.service.current = snapshot(id = "s1", pageText = "首页", elements = targetElements)
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2", pageText = pageText, fingerprint = "fp-adj-${pageText.hashCode()}",
                    elements = resultElements,
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = targetText, packageName = "com.android.settings",
                target = Selector(text = targetText, resourceId = "old_send"), waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("H02 相邻控件 $pageText", listOf(step)),
            ).first.status
        }
        assertEquals(
            TaskStatus.FAILED,
            runFinishAdjacent("Send successful:", "false", "Send successful:"),
        )
        assertEquals(
            TaskStatus.FAILED,
            runFinishAdjacent("Send completed:", "no", "Send completed:"),
        )
        assertEquals(
            TaskStatus.FAILED,
            runFinishAdjacent("发送成功：", "否", "发送成功：", targetText = "发送"),
        )
        assertEquals(
            TaskStatus.FAILED,
            runFinishAdjacent("发送成功：", "false", "发送成功：", targetText = "发送"),
        )
        assertEquals(
            TaskStatus.FAILED,
            runFinishAdjacent("发送成功：", "no", "发送成功：", targetText = "发送"),
        )
        assertEquals(
            TaskStatus.FAILED,
            runFinishAdjacent("Send successful:", "false", "Send successful: false"),
        )
        assertEquals(
            TaskStatus.SUCCEEDED,
            runFinishAdjacent("Send successful:", "true", "Send successful: true"),
        )
        assertEquals(
            TaskStatus.SUCCEEDED,
            runFinishAdjacent("Send successful:", "true", "Send successful:"),
        )
        assertEquals(
            TaskStatus.SUCCEEDED,
            runFinishAdjacent("发送成功：", "是", "发送成功：", targetText = "发送"),
        )
        assertEquals(
            TaskStatus.SUCCEEDED,
            runFinishAdjacent("发送成功：", "true", "发送成功：", targetText = "发送"),
        )
        // Unrelated page region containing "false" must not reject the positive adjacent result.
        val unrelatedFalse = listOf(
            element(
                4, text = "Auto backup: false", viewId = "txt_unrelated", bounds = "10,210,90,250",
                className = "android.widget.TextView", clickable = false,
            ),
        )
        for (evidence in listOf("Send successful: true", "Send successful:")) {
            assertEquals(
                "unrelated false region must not reject $evidence",
                TaskStatus.SUCCEEDED,
                runFinishAdjacent("Send successful:", "true", evidence, extra = unrelatedFalse),
            )
        }
        for (evidence in listOf("发送成功： true", "发送成功：")) {
            assertEquals(
                "unrelated false region must not reject $evidence",
                TaskStatus.SUCCEEDED,
                runFinishAdjacent("发送成功：", "true", evidence, targetText = "发送", extra = unrelatedFalse),
            )
        }

        // No-element snapshot: pageText-only fallback must reject multi-line negation and accept
        // the multi-line positive result.
        suspend fun runFinishPageOnly(pageAfter: String, evidence: String): TaskStatus {
            val provider = ScriptedProvider(listOf(
                { ModelDecision(null, listOf(tapCall("s1", 1))) },
                { ModelDecision(null, listOf(finishCall("done", evidence))) },
            ))
            val h = harness(provider)
            val targetElements = listOf(
                element(1, text = "Send", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
            )
            h.service.current = snapshot(id = "s1", pageText = "首页", elements = targetElements)
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2", pageText = pageAfter, fingerprint = "fp-page-${pageAfter.hashCode()}",
                    elements = emptyList(),
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "Send", packageName = "com.android.settings",
                target = Selector(text = "Send", resourceId = "old_send"), waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("H02 无元素 $pageAfter", listOf(step)),
            ).first.status
        }
        assertEquals(
            TaskStatus.FAILED,
            runFinishPageOnly("Send successful:\nfalse", "Send successful:"),
        )
        assertEquals(
            TaskStatus.FAILED,
            runFinishPageOnly("Send completed:\nno", "Send completed:"),
        )
        assertEquals(
            TaskStatus.SUCCEEDED,
            runFinishPageOnly("Send successful:\ntrue", "Send successful:\ntrue"),
        )
        assertEquals(
            TaskStatus.SUCCEEDED,
            runFinishPageOnly("Send successful:\ntrue", "Send successful: true"),
        )
    }

    @Test
    fun h1908FinishTitleWithoutSeparatorChecksAdjacentNegation() = runBlocking {
        suspend fun runFinishElements(
            title: String,
            value: String?,
            evidence: String,
            targetText: String = "Send",
            extra: List<ScreenElement> = emptyList(),
        ): TaskStatus {
            val provider = ScriptedProvider(listOf(
                { ModelDecision(null, listOf(tapCall("s1", 1))) },
                { ModelDecision(null, listOf(finishCall("done", evidence))) },
            ))
            val h = harness(provider)
            var nextId = 1
            val targetElements = listOf(
                element(nextId++, text = targetText, viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true),
            )
            val resultElements = buildList {
                add(
                    element(
                        nextId++, text = title, viewId = "txt_result_title", bounds = "10,110,90,150",
                        className = "android.widget.TextView", clickable = false,
                    )
                )
                if (value != null) {
                    add(
                        element(
                            nextId++, text = value, viewId = "txt_result_value", bounds = "10,150,90,190",
                            className = "android.widget.TextView", clickable = false,
                        )
                    )
                }
                addAll(extra)
            }
            val pageText = (listOfNotNull(title, value) + extra.map { it.text }).joinToString("\n")
            h.service.current = snapshot(id = "s1", pageText = "首页", elements = targetElements)
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2", pageText = pageText, fingerprint = "fp-h1908-${pageText.hashCode()}",
                    elements = resultElements,
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = targetText, packageName = "com.android.settings",
                target = Selector(text = targetText, resourceId = "old_send"), waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("H1908 无分隔符相邻 $title/$value", listOf(step)),
            ).first.status
        }
        assertEquals(TaskStatus.FAILED, runFinishElements("发送成功", "false", "发送成功", targetText = "发送"))
        assertEquals(TaskStatus.FAILED, runFinishElements("发送成功", "否", "发送成功", targetText = "发送"))
        assertEquals(TaskStatus.FAILED, runFinishElements("发送成功", "no", "发送成功", targetText = "发送"))
        assertEquals(TaskStatus.FAILED, runFinishElements("发送成功", "失败", "发送成功", targetText = "发送"))
        assertEquals(TaskStatus.FAILED, runFinishElements("Send successful", "false", "Send successful"))
        assertEquals(TaskStatus.SUCCEEDED, runFinishElements("发送成功", "true", "发送成功", targetText = "发送"))
        assertEquals(TaskStatus.SUCCEEDED, runFinishElements("发送成功", "是", "发送成功", targetText = "发送"))
        assertEquals(TaskStatus.SUCCEEDED, runFinishElements("Send successful", "true", "Send successful"))
        val farFalse = element(
            9, text = "false", viewId = "txt_far_region", bounds = "10,310,90,350",
            className = "android.widget.TextView", clickable = false,
        )
        assertEquals(
            "unrelated far boolean must not reject a positive title",
            TaskStatus.SUCCEEDED,
            runFinishElements("发送成功", "true", "发送成功", targetText = "发送", extra = listOf(farFalse)),
        )
        assertEquals(
            "unrelated far boolean must not be treated as directly adjacent",
            TaskStatus.SUCCEEDED,
            runFinishElements("发送成功", null, "发送成功", targetText = "发送", extra = listOf(farFalse)),
        )
        val unrelatedComposite = element(
            10, text = "Auto backup: false", viewId = "txt_unrelated_composite", bounds = "10,150,90,190",
            className = "android.widget.TextView", clickable = false,
        )
        assertEquals(
            "composite unrelated label must not be treated as pure result value",
            TaskStatus.SUCCEEDED,
            runFinishElements(
                "发送成功", null, "发送成功", targetText = "发送", extra = listOf(unrelatedComposite),
            ),
        )
    }

    @Test
    fun h07TypePostDispatchReadbackBlockKeepsPendingVerifyAndPausesMcpQueue() = runBlocking {
        val h = harness(ScriptedProvider(emptyList()), withTaskEngine = true)
        h.service.current = snapshot(
            id = "s1", pageText = "表单",
            elements = listOf(
                element(
                    1, text = "", viewId = "et_input", bounds = "10,10,90,90",
                    className = "android.widget.EditText", editable = true, clickable = true,
                ),
            ),
        )
        val postVerifyBlock = postVerifyGuardAction(
            DispatchCheckState(
                activePackage = "com.android.settings",
                windowPackages = listOf("com.android.settings"),
                sensitiveState = FieldScanState.SENSITIVE,
                phase = DispatchPhase.POST_VERIFY,
            ),
            dispatched = true,
        ) as ActionResult.Blocked
        assertEquals("sensitive_field_page", postVerifyBlock.code)
        assertTrue(postVerifyBlock.dispatched)
        assertFalse("real guard message must not keep pre-dispatch wording: ${postVerifyBlock.message}",
            postVerifyBlock.message.contains("未派发动作"))
        h.service.typePostDispatchBlock = postVerifyBlock
        val wf = workflow(
            "H07 type 回读阻断",
            listOf(
                WorkflowStep(
                    id = "s1", type = "type", label = "输入", packageName = "com.android.settings",
                    target = Selector(resourceId = "et_input"), text = "hello", waitAfterMs = 0, retry = 0,
                ),
            ),
            WorkflowPolicy(aiFallback = false),
        )
        h.db.saveWorkflow(wf)
        val (approver, _) = startApprover(h)
        val first = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 5_000)
        assertTrue("first=$first", first is McpSubmitResult.Started)
        val second = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 5_000)
        assertTrue("second=$second", second is McpSubmitResult.Queued)
        val terminal = awaitTaskTerminal(h)
        assertEquals("state=${terminal.status} err=${terminal.error} code=${terminal.errorCode}", TaskStatus.FAILED, terminal.status)
        assertEquals("sensitive_field_page", terminal.errorCode)
        assertTrue("human verify hint missing: ${terminal.error}", terminal.error.orEmpty().contains("人工核实"))
        assertTrue("real type dispatch must keep pendingVerify", terminal.pendingVerify)
        assertTrue("type call must have been dispatched before the readback block", h.service.dispatchedActions.any { it.startsWith("type") })
        assertFalse(
            "post-dispatch guard message must not contain 未派发动作: ${terminal.error}",
            terminal.error.orEmpty().contains("未派发动作"),
        )
        assertTrue("post-dispatch guard message must mention 已派发: ${terminal.error}",
            terminal.error.orEmpty().contains("已派发"))
        val saved = awaitSavedTask(h, terminal.id)
        assertTrue(saved.pendingVerify)
        val failedStep = saved.steps.first { it.iterationPath == "1" && it.result == "failed" }
        assertFalse(
            "persisted failure message must not contain 未派发动作: ${failedStep.error}",
            failedStep.error.orEmpty().contains("未派发动作"),
        )
        assertTrue("persisted failure record must keep dispatch fact: ${failedStep.postcheck}",
            failedStep.postcheck.contains("已派发"))
        val actionsAtTerminal = h.service.actions.size
        delay(300)
        assertEquals("queued MCP task must stay paused while pendingVerify is active", actionsAtTerminal, h.service.actions.size)
        assertEquals(terminal.id, h.taskEngine!!.current.value?.id)
        assertEquals(true, h.taskEngine!!.current.value?.pendingVerify)
        approver.cancel()
    }

    @Test
    fun h07ContinueLastDispatchedStepEndingListKeepsPendingVerifyInSucceededTerminal() = runBlocking {
        var now = 1_000L
        val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms }, withTaskEngine = true)
        val elements = listOf(element(1, text = "发送", viewId = "btn_send", bounds = "10,10,90,90", clickable = true))
        h.service.current = snapshot(id = "s1", pageText = "聊天", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(id = "s2", pageText = "聊天", fingerprint = "fp-after-send", elements = elements)
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "btn_send"),
            expect = Feature(type = "visible_text", text = "已发送"),
            timeoutMs = 100, waitAfterMs = 0, retry = 0, onFail = "continue",
        )
        val wf = workflow("H07 continue 末尾", listOf(step), WorkflowPolicy(aiFallback = false))
        h.db.saveWorkflow(wf)
        val (approver, _) = startApprover(h)
        val first = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 5_000)
        assertTrue("first=$first", first is McpSubmitResult.Started)
        val second = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 5_000)
        assertTrue("second=$second", second is McpSubmitResult.Queued)
        val terminal = awaitTaskTerminal(h)
        assertEquals("state=${terminal.status} err=${terminal.error} code=${terminal.errorCode}", TaskStatus.SUCCEEDED, terminal.status)
        assertTrue("succeeded with unverified dispatch must keep pendingVerify", terminal.pendingVerify)
        assertTrue("human verify hint missing: ${terminal.resultSummary}", terminal.resultSummary.orEmpty().contains("人工核实"))
        val saved = awaitSavedTask(h, terminal.id)
        assertTrue(saved.pendingVerify)
        val actionsAtTerminal = h.service.actions.size
        delay(300)
        assertEquals("queued MCP task must stay paused while pendingVerify is active", actionsAtTerminal, h.service.actions.size)
        assertEquals(terminal.id, h.taskEngine!!.current.value?.id)
        assertEquals(true, h.taskEngine!!.current.value?.pendingVerify)
        approver.cancel()

        // A repeat-block child list ending with the same continue step must propagate too.
        var repeatNow = 1_000L
        val hRepeat = harness(ScriptedProvider(emptyList()), clock = { repeatNow }, pause = { ms -> repeatNow += ms })
        hRepeat.service.current = snapshot(id = "r1", pageText = "聊天", elements = elements)
        hRepeat.service.afterTap = {
            hRepeat.service.current = snapshot(id = "r2", pageText = "聊天", fingerprint = "fp-repeat-after", elements = elements)
        }
        val repeat = WorkflowStep(
            id = "r1", type = "repeat", label = "重复块",
            repeat = dev.droidcue.app.data.RepeatSpec(mode = "count", count = 1),
            steps = listOf(step.copy(id = "c1")),
        )
        val (repeatState, _) = runWorkflowWithConfirmations(
            hRepeat, workflow("H07 continue 重复块", listOf(repeat), WorkflowPolicy(aiFallback = false)),
        )
        assertEquals("state=${repeatState.status} err=${repeatState.error}", TaskStatus.SUCCEEDED, repeatState.status)
        assertTrue("repeat child ending pending must propagate", repeatState.pendingVerify)
        assertTrue(repeatState.resultSummary.orEmpty().contains("人工核实"))
    }

    @Test
    fun h07RepairedOriginalDispatchClearsPendingSoLaterNonDispatchedCancelHasNoPending() = runBlocking {
        var now = 1_000L
        val repairing = java.util.concurrent.atomic.AtomicBoolean(false)
        val provider = ScriptedProvider(listOf({
            repairing.set(true)
            ModelDecision(null, listOf(waitForCall("s1", "已发送", 1000, "wait_done")))
        }))
        lateinit var h: Harness
        val cancelOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        h = harness(
            provider,
            clock = { now },
            pause = { ms ->
                if (ms >= 1_000L) {
                    if (cancelOnce.compareAndSet(false, true)) h.runner.cancel("user_stop")
                } else {
                    now += ms
                }
            },
        )
        val elements = listOf(element(1, text = "发送", viewId = "btn_new", bounds = "10,10,90,90", clickable = true))
        h.service.current = snapshot(id = "s1", pageText = "旧页", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(id = "s1", pageText = "已点击", fingerprint = "fp-after-tap", elements = elements)
        }
        h.service.onCapture = {
            if (repairing.get() && h.service.current.pageText != "已发送") {
                h.service.current = snapshot(id = "s1", pageText = "已发送", fingerprint = "fp-repaired", elements = elements)
            }
        }
        val step1 = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "btn_new"),
            expect = Feature(type = "visible_text", text = "已发送"),
            timeoutMs = 100, waitAfterMs = 0, retry = 0,
        )
        val step2 = WorkflowStep(
            id = "s2", type = "press_key", label = "返回", packageName = "com.android.settings",
            key = "back", waitBeforeMs = 5000, waitAfterMs = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("H07 修复后取消", listOf(step1, step2)))
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.CANCELLED, state.status)
        assertFalse("verified repair must clear earlier original dispatch pending", state.pendingVerify)
        assertFalse(
            "human verify hint must not appear: ${state.error ?: state.resultSummary}",
            (state.error ?: state.resultSummary).orEmpty().contains("人工核实"),
        )
        val saved = h.db.getRun(state.id)!!
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[verify]" && it.result == "success" })
        assertEquals(
            "only original deterministic tap may dispatch",
            1,
            h.service.dispatchedActions.count { it.startsWith("tap") || it.startsWith("tapElement") },
        )
        assertTrue("step2 must not dispatch after cancel during waitBefore", h.service.actions.none { it == "key:back" })
    }

    @Test
    fun recordConfirmedCancelAndExceptionAfterApprovalKeepExplicitlyApproved() = runBlocking {
        suspend fun runCase(failure: Throwable, expectedStatus: TaskStatus, expectedCode: String?) {
            val provider = ScriptedProvider(listOf({ ModelDecision(null, listOf(tapCall("s1", 1))) }))
            val h = harness(provider)
            h.service.current = snapshot(
                id = "s1", pageText = "列表",
                elements = listOf(element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true)),
            )
            h.service.afterReturnToForeground = { throw failure }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
                target = Selector(text = "按钮", resourceId = "old_btn"), waitAfterMs = 0, retry = 0,
            )
            val (state, requests) = runWorkflowWithConfirmations(
                h, workflow("记录确认后异常 ${failure.javaClass.simpleName}", listOf(step)),
            )
            assertTrue("expected confirmation request", requests.isNotEmpty())
            assertTrue("pre-dispatch exception/cancel must not dispatch", h.service.dispatchedActions.isEmpty())
            assertEquals(
                "state=${state.status} err=${state.error} code=${state.errorCode}",
                expectedStatus, state.status,
            )
            if (expectedCode != null) assertEquals(expectedCode, state.errorCode)
            val saved = h.db.getRun(state.id)!!
            val action = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
            assertEquals("approval must survive ${failure.javaClass.simpleName}", true, action.explicitlyApproved)
            assertEquals(false, action.repairActionDispatched)
            val stop = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[stop]" })!!
            assertEquals("terminal approval must survive ${failure.javaClass.simpleName}", true, stop.explicitlyApproved)
        }
        runCase(CancellationException("cancelled after approval"), TaskStatus.CANCELLED, null)
        runCase(IllegalStateException("boom after approval"), TaskStatus.FAILED, "ai_repair_action_error")
    }

    @Test
    fun recordToggleInternalReadbackSystemDialogKeepsNeedsUserAndPendingSideEffect() = runBlocking {
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(setToggleCall("s1", 1, true)))
        }))
        val h = harness(provider)
        val elements = listOf(
            element(
                1, text = "WLAN", viewId = "sw_wlan", bounds = "10,10,90,90",
                className = "android.widget.Switch", clickable = true, checkable = true, checked = false,
            ),
        )
        h.service.current = snapshot(id = "s1", pageText = "设置", elements = elements)
        val postDialogBlock = postVerifyGuardAction(
            DispatchCheckState(
                activePackage = "com.android.permissioncontroller",
                windowPackages = listOf("com.android.permissioncontroller"),
                phase = DispatchPhase.POST_VERIFY,
            ),
            dispatched = true,
        ) as ActionResult.Blocked
        assertEquals(ScreenAccessPolicy.CODE_SYSTEM_DIALOG, postDialogBlock.code)
        assertFalse("real toggle readback guard message must not keep pre-dispatch wording",
            postDialogBlock.message.contains("未派发动作"))
        h.service.toggleReadbackAbort = postDialogBlock
        val step = WorkflowStep(
            id = "s1", type = "set_toggle", label = "打开开关", packageName = "com.android.settings",
            target = Selector(text = "WLAN", resourceId = "old_sw"), value = true,
            waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(h, workflow("记录开关内部回读弹窗", listOf(step)))
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.FAILED, state.status)
        assertEquals("needs_user", state.errorCode)
        assertTrue("dispatched toggle before internal dialog keeps pendingVerify", state.pendingVerify)
        assertTrue("pending hint missing: ${state.error}", state.error.orEmpty().contains("人工核实"))
        assertFalse("post-dispatch guard message must not contain 未派发动作: ${state.error}",
            state.error.orEmpty().contains("未派发动作"))
        assertTrue("post-dispatch guard message must mention 已派发: ${state.error}",
            state.error.orEmpty().contains("已派发"))
        val saved = h.db.getRun(state.id)!!
        val action = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals("set_toggle", action.tool)
        assertEquals(true, action.repairActionDispatched)
        val stop = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[stop]" })!!
        assertEquals("needs_user", stop.endCode)
        assertEquals(true, stop.pendingSideEffect)
    }

    @Test
    fun h11TimedOutWaitForConsumedWindowBuildsFullWindowDraftAndReplaysAtSixthSecond() = runBlocking {
        var now = 1_000L
        val repairing = java.util.concurrent.atomic.AtomicBoolean(false)
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(waitForCall("s1", "完成", 5000, "wait_for_5000"))) },
            {
                repairing.set(true)
                ModelDecision(null, listOf(waitForCall("s1", "完成", 1000, "wait_for_1000")))
            },
        ))
        val h = harness(provider, clock = { now }, pause = { ms -> now += ms })
        h.service.current = snapshot(id = "s1", pageText = "等待")
        val conditionAt = 1_000L + 6_000L
        h.service.onCapture = {
            if (repairing.get() && now >= conditionAt && h.service.current.pageText != "完成") {
                h.service.current = snapshot(id = "s2", pageText = "完成", fingerprint = "fp-done")
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "wait_for", label = "等待完成", packageName = "com.android.settings",
            expect = Feature(type = "visible_text", text = "完成"),
            timeoutMs = 500, waitAfterMs = 0, retry = 0,
        )
        val original = workflow("H11 超时等待链", listOf(step), WorkflowPolicy(aiFallback = true))
        val (state, _) = runWorkflowWithConfirmations(h, original)
        assertEquals("state=${state.status} err=${state.error} code=${state.errorCode}", TaskStatus.SUCCEEDED, state.status)
        val saved = h.db.getRun(state.id)!!
        val firstAction = saved.steps.first { it.iterationPath == "1.repair[1]" }
        assertEquals("failed", firstAction.result)
        val firstDecoded = AiRepairRecordCodec.decode(firstAction)!!
        assertEquals("wait_for", firstDecoded.tool)
        assertEquals(5000L, firstDecoded.workflowStep?.timeoutMs)
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[2]" && it.result == "success" })
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[verify]" && it.result == "success" })

        val draft = AiRepairDraftBuilder.build(original, saved)
        assertTrue(draft.error, draft.ok)
        val draftStep = draft.workflow!!.steps.single()
        assertEquals("wait_for", draftStep.type)
        assertEquals(Feature(type = "visible_text", text = "完成"), draftStep.expect)
        assertEquals(7_500L, draftStep.timeoutMs)

        var replayNow = 1_000L
        val replayStart = 1_000L
        val replay = harness(
            ScriptedProvider(emptyList()),
            clock = { replayNow },
            pause = { ms -> replayNow += ms },
        )
        replay.service.current = snapshot(id = "r1", pageText = "等待")
        replay.service.onCapture = {
            if (replayNow >= replayStart + 6_000L && replay.service.current.pageText != "完成") {
                replay.service.current = snapshot(id = "r2", pageText = "完成", fingerprint = "fp-replay-done")
            }
        }
        val (replayState, _) = runWorkflowWithConfirmations(replay, draft.workflow!!, recordRun = false)
        assertEquals(
            "state=${replayState.status} err=${replayState.error} code=${replayState.errorCode} now=$replayNow",
            TaskStatus.SUCCEEDED, replayState.status,
        )
        assertTrue(
            "replay must cover the consumed timed-out wait window and not fail near 2.5s: now=$replayNow",
            replayNow >= replayStart + 6_000L,
        )
    }

    @Test
    fun t1RuntimeLockSwitchStopsFurtherDeterministicSteps() = runBlocking {
        val h = harness(ScriptedProvider(emptyList()))
        h.service.current = snapshot(
            id = "s1", pageText = "列表",
            elements = listOf(element(1, text = "按钮", viewId = "btn", clickable = true)),
        )
        h.service.afterTap = { h.service.locked = true }
        val steps = listOf(
            WorkflowStep(
                id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
                target = Selector(text = "按钮"), waitAfterMs = 0, retry = 0,
            ),
            WorkflowStep(
                id = "s2", type = "press_key", label = "返回", packageName = "com.android.settings",
                key = "back", waitAfterMs = 0,
            ),
        )
        val (state, _) = runWorkflowWithConfirmations(
            h, workflow("T1 运行中锁屏", steps, WorkflowPolicy(aiFallback = false)),
        )
        assertEquals(TaskStatus.FAILED, state.status)
        assertEquals("device_locked", state.errorCode)
        assertEquals(1, h.service.dispatchedActions.count { it.startsWith("tap") || it.startsWith("tapElement") })
        assertTrue("later step must not run after runtime lock switch", h.service.actions.none { it == "key:back" })
    }

    @Test
    fun h07ManualUntilMaxIterationsKeepsPendingVerifyHintAndPausesMcpQueue() = runBlocking {
        var now = 1_000L
        val h = harness(
            ScriptedProvider(emptyList()),
            clock = { now },
            pause = { ms -> now += ms },
            withTaskEngine = true,
        )
        val elements = listOf(element(1, text = "发送", viewId = "btn_send", bounds = "10,10,90,90", clickable = true))
        h.service.current = snapshot(id = "s1", pageText = "聊天", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(id = "s2", pageText = "聊天", fingerprint = "fp-after-send-manual", elements = elements)
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "btn_send"),
            expect = Feature(type = "visible_text", text = "已发送"),
            timeoutMs = 100, waitAfterMs = 0, retry = 0, onFail = "continue",
        )
        val wf = workflow("H07 手动 until 耗尽", listOf(step), WorkflowPolicy(aiFallback = false))
        h.db.saveWorkflow(wf)
        val manual = ManualRepeatSpec(
            mode = "until",
            until = Feature(type = "visible_text", text = "外层目标"),
            maxIterations = 1,
            timeoutMs = 5_000,
            intervalMs = 0,
        )
        val finished = CompletableDeferred<ActiveRunState>()
        val start = h.runner.run(
            workflow = wf,
            manualRun = manual,
            recordRun = true,
            onFinished = { finished.complete(it) },
            maxDurationMs = 5_000,
        )
        assertTrue("start=$start", start is RunStart.Started)
        val queued = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 5_000)
        assertTrue("queued=$queued", queued is McpSubmitResult.Queued)
        val (approver, _) = startApprover(h)
        val state = withTimeout(20_000) { finished.await() }
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode}",
            TaskStatus.FAILED, state.status,
        )
        assertEquals("repeat_condition_not_met", state.errorCode)
        assertTrue("manual until max iterations must keep pendingVerify", state.pendingVerify)
        assertTrue("human verify hint missing: ${state.error}", state.error.orEmpty().contains("人工核实"))
        val saved = h.db.getRun(state.id)!!
        val step1 = saved.steps.first { it.iterationPath == "run_repeat[1].1" && it.result == "failed" }
        assertTrue("dispatched step record must be kept: ${step1.postcheck}", step1.postcheck.contains("已派发"))
        val actionsAtTerminal = h.service.actions.size
        delay(300)
        assertEquals("queued MCP task must stay paused while pendingVerify is active", actionsAtTerminal, h.service.actions.size)
        assertEquals(true, h.runner.current.value?.pendingVerify)
        assertEquals(null, h.taskEngine!!.current.value)
        approver.cancel()
    }

    @Test
    fun h07ManualCancelExitsInheritPendingVerifyAndHint() = runBlocking {
        suspend fun runCancelCase(label: String, mode: String): ActiveRunState {
            var now = 1_000L
            val cancelOnce = java.util.concurrent.atomic.AtomicBoolean(false)
            lateinit var h: Harness
            h = harness(
                ScriptedProvider(emptyList()),
                clock = { now },
                pause = { ms ->
                    now += ms
                    if (ms == 137L && cancelOnce.compareAndSet(false, true)) {
                        h.runner.cancel("user_stop")
                    }
                },
            )
            val elements = listOf(element(1, text = "发送", viewId = "btn_send", bounds = "10,10,90,90", clickable = true))
            h.service.current = snapshot(id = "s1", pageText = "聊天", elements = elements)
            h.service.afterTap = {
                h.service.current = snapshot(id = "s2", pageText = "聊天", fingerprint = "fp-cancel-$label", elements = elements)
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
                target = Selector(text = "发送", resourceId = "btn_send"),
                expect = Feature(type = "visible_text", text = "已发送"),
                timeoutMs = 100, waitAfterMs = 0, retry = 0, onFail = "continue",
            )
            val manual = ManualRepeatSpec(
                mode = mode,
                count = 2,
                until = if (mode == "until") Feature(type = "visible_text", text = "外层目标") else null,
                maxIterations = 2,
                timeoutMs = 5_000,
                intervalMs = 137,
            )
            val (state, _) = runWorkflowWithConfirmations(
                h,
                workflow("H07 手动取消 $label", listOf(step), WorkflowPolicy(aiFallback = false)),
                manualRun = manual,
                maxDurationMs = 5_000,
            )
            return state
        }
        for (mode in listOf("count", "until")) {
            val state = runCancelCase("cancel-$mode", mode)
            assertEquals(
                "mode=$mode state=${state.status} err=${state.error} summary=${state.resultSummary}",
                TaskStatus.CANCELLED, state.status,
            )
            assertEquals("mode=$mode", "user_stop", state.cancelReason)
            assertTrue("mode=$mode manual cancel must keep pendingVerify", state.pendingVerify)
            assertTrue(
                "mode=$mode human verify hint missing: ${state.resultSummary}",
                state.resultSummary.orEmpty().contains("人工核实"),
            )
        }
    }

    @Test
    fun h07CrossStepPendingDoesNotMarkUndispatchedBlockedStep() = runBlocking {
        var now = 1_000L
        val h = harness(
            ScriptedProvider(emptyList()),
            clock = { now },
            pause = { ms -> now += ms },
        )
        val elements = listOf(element(1, text = "发送", viewId = "btn_send", bounds = "10,10,90,90", clickable = true))
        h.service.current = snapshot(id = "s1", pageText = "聊天", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(id = "s2", pageText = "聊天", fingerprint = "fp-after-step1", elements = elements)
        }
        var sensitiveApplied = false
        h.service.onCapture = {
            if (now >= 1_100L && !sensitiveApplied) {
                sensitiveApplied = true
                h.service.current = snapshot(
                    id = "s3", pageText = "聊天", fingerprint = "fp-sensitive", elements = elements,
                ).copy(hasSensitiveField = true)
            }
        }
        val step1 = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "btn_send"),
            expect = Feature(type = "visible_text", text = "已发送"),
            timeoutMs = 100, waitAfterMs = 0, retry = 0, onFail = "continue",
        )
        val step2 = WorkflowStep(
            id = "s2", type = "press_key", label = "返回", packageName = "com.android.settings",
            key = "back", waitAfterMs = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(
            h,
            workflow("H07 跨步未派发阻断", listOf(step1, step2), WorkflowPolicy(aiFallback = false)),
        )
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode}",
            TaskStatus.FAILED, state.status,
        )
        assertEquals("password_field", state.errorCode)
        assertTrue("run-level pending from step 1 must reach terminal", state.pendingVerify)
        assertTrue("human verify hint missing: ${state.error}", state.error.orEmpty().contains("人工核实"))
        assertEquals(
            "step 2 must never dispatch after the sensitive first snapshot",
            1,
            h.service.dispatchedActions.count { it.startsWith("tap") || it.startsWith("tapElement") },
        )
        assertTrue("step 2 key must not run", h.service.actions.none { it == "key:back" })
        val saved = h.db.getRun(state.id)!!
        val first = saved.steps.first { it.iterationPath == "1" && it.result == "failed" }
        val second = saved.steps.first { it.iterationPath == "2" && it.result == "failed" }
        assertTrue("step 1 really dispatched: ${first.postcheck}", first.postcheck.contains("已派发"))
        assertFalse(
            "step 2 did not dispatch and must not be recorded as dispatched: ${second.postcheck}",
            second.postcheck.contains("已派发"),
        )
        assertFalse("step 2 record must not inherit the run-level pending hint: ${second.error}",
            second.error.orEmpty().contains("人工核实"))
    }

    @Test
    fun recordPostDispatchSystemDialogBlockAtBudgetExpiryKeepsNeedsUserAndPending() = runBlocking {
        var now = 1_000L
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(setToggleCall("s1", 1, true)))
        }))
        val h = harness(provider, clock = { now })
        val elements = listOf(
            element(
                1, text = "WLAN", viewId = "sw_wlan", bounds = "10,10,90,90",
                className = "android.widget.Switch", clickable = true, checkable = true, checked = false,
            ),
        )
        h.service.current = snapshot(id = "s1", pageText = "设置", elements = elements)
        // The toggle action is accepted inside the repair, then the budget expires at the exact
        // moment the internal readback runs the REAL production guard state with the REAL guard
        // callbacks (both budgetExpired=true and the system dialog package at the same instant).
        val guardSawBudgetExpiry = java.util.concurrent.atomic.AtomicBoolean(false)
        h.service.afterSetToggleDispatch = { now = 3_000L }
        h.service.toggleReadbackGuardState = { guard ->
            val expired = guard?.isBudgetExpired?.invoke() == true
            if (expired) guardSawBudgetExpiry.set(true)
            DispatchCheckState(
                cancelled = guard?.isCancelled?.invoke() == true,
                budgetExpired = expired,
                maxDurationMs = guard?.budgetMaxDurationMs
                    ?: dev.droidcue.app.agent.AgentLoopPolicy.TASK_MAX_DURATION_MS,
                activePackage = "com.android.permissioncontroller",
                windowPackages = listOf("com.android.permissioncontroller"),
                phase = DispatchPhase.POST_VERIFY,
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "set_toggle", label = "打开开关", packageName = "com.android.settings",
            target = Selector(text = "WLAN", resourceId = "old_sw"), value = true,
            waitAfterMs = 0, retry = 0,
        )
        val (state, _) = runWorkflowWithConfirmations(
            h,
            workflow(
                "记录阻断与预算同刻到达", listOf(step),
                WorkflowPolicy(aiFallback = true, maxDurationMs = 2_000),
            ),
            maxDurationMs = 2_000,
        )
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode}",
            TaskStatus.FAILED, state.status,
        )
        assertTrue("real guard must have observed budget expiry at readback", guardSawBudgetExpiry.get())
        assertEquals("real security block code must win over timeout", "needs_user", state.errorCode)
        assertTrue("dispatched toggle at block time must keep pendingVerify", state.pendingVerify)
        assertTrue("human verify hint missing: ${state.error}", state.error.orEmpty().contains("人工核实"))
        assertFalse("post-dispatch block must not contain 未派发动作: ${state.error}",
            state.error.orEmpty().contains("未派发动作"))
        assertTrue("post-dispatch block must mention 已派发: ${state.error}",
            state.error.orEmpty().contains("已派发"))
        val saved = h.db.getRun(state.id)!!
        val action = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals("set_toggle", action.tool)
        assertEquals(true, action.repairActionDispatched)
        val stop = AiRepairRecordCodec.decode(saved.steps.first { it.iterationPath == "1.repair[stop]" })!!
        assertEquals("needs_user", stop.endCode)
        assertEquals(true, stop.pendingSideEffect)
    }

    @Test
    fun h11HostRecheckPollingTimeExtendsWaitReplayDraftAndReplaysAtTenAndHalfSeconds() = runBlocking {
        var now = 1_000L
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(waitForCall("s1", "完成", 5000, "wait_for_5000"))) },
            { ModelDecision(null, listOf(waitCall(500, "wait_500"))) },
        ))
        val h = harness(provider, clock = { now }, pause = { ms -> now += ms })
        h.service.current = snapshot(id = "s1", pageText = "等待")
        val conditionAt = 1_000L + 10_500L
        h.service.onCapture = {
            if (now >= conditionAt && h.service.current.pageText != "完成") {
                h.service.current = snapshot(id = "s2", pageText = "完成", fingerprint = "fp-done-host-poll")
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "wait_for", label = "等待完成", packageName = "com.android.settings",
            expect = Feature(type = "visible_text", text = "完成"),
            timeoutMs = 3_000, waitAfterMs = 0, retry = 0,
        )
        val original = workflow("H11 宿主轮询等待", listOf(step), WorkflowPolicy(aiFallback = true))
        val (state, _) = runWorkflowWithConfirmations(h, original)
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode} now=$now",
            TaskStatus.SUCCEEDED, state.status,
        )
        val saved = h.db.getRun(state.id)!!
        val firstAction = saved.steps.first { it.iterationPath == "1.repair[1]" }
        assertEquals("failed", firstAction.result)
        val firstDecoded = AiRepairRecordCodec.decode(firstAction)!!
        assertEquals("wait_for", firstDecoded.tool)
        assertEquals(5000L, firstDecoded.workflowStep?.timeoutMs)
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[2]" && it.result == "success" })
        val verify = saved.steps.first { it.iterationPath == "1.repair[verify]" && it.result == "success" }
        assertTrue("repair verify elapsed must include host polling: ${verify.elapsedMs}", verify.elapsedMs >= 7_500L)
        val draft = AiRepairDraftBuilder.build(original, saved)
        assertTrue(draft.error, draft.ok)
        val draftStep = draft.workflow!!.steps.single()
        assertEquals("wait_for", draftStep.type)
        assertEquals(Feature(type = "visible_text", text = "完成"), draftStep.expect)
        assertEquals(11_500L, draftStep.timeoutMs)

        var replayNow = 1_000L
        val replayStart = 1_000L
        val replay = harness(
            ScriptedProvider(emptyList()),
            clock = { replayNow },
            pause = { ms -> replayNow += ms },
        )
        replay.service.current = snapshot(id = "r1", pageText = "等待")
        replay.service.onCapture = {
            if (replayNow >= replayStart + 10_500L && replay.service.current.pageText != "完成") {
                replay.service.current = snapshot(id = "r2", pageText = "完成", fingerprint = "fp-replay-host-poll")
            }
        }
        val (replayState, _) = runWorkflowWithConfirmations(replay, draft.workflow!!, recordRun = false)
        assertEquals(
            "state=${replayState.status} err=${replayState.error} code=${replayState.errorCode} now=$replayNow",
            TaskStatus.SUCCEEDED, replayState.status,
        )
        assertTrue(
            "draft must cover the 10.5s host polling window and not fail early at 9.5s: now=$replayNow",
            replayNow >= replayStart + 10_500L,
        )
    }

    @Test
    fun h07RepeatBlockUntilFirstCheckBlockedRecordsUndispatchedStepButKeepsRunPendingAndPausesMcp() = runBlocking {
        var now = 1_000L
        val h = harness(
            ScriptedProvider(emptyList()),
            clock = { now },
            pause = { ms -> now += ms },
            withTaskEngine = true,
        )
        val elements = listOf(element(1, text = "发送", viewId = "btn_send", bounds = "10,10,90,90", clickable = true))
        h.service.current = snapshot(id = "s1", pageText = "聊天", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(id = "s2", pageText = "聊天", fingerprint = "fp-after-send-repeat", elements = elements)
        }
        var sensitiveApplied = false
        h.service.onCapture = {
            if (now >= 1_100L && !sensitiveApplied) {
                sensitiveApplied = true
                h.service.current = snapshot(
                    id = "s3", pageText = "聊天", fingerprint = "fp-sensitive-repeat", elements = elements,
                ).copy(hasSensitiveField = true)
            }
        }
        val step1 = WorkflowStep(
            id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
            target = Selector(text = "发送", resourceId = "btn_send"),
            expect = Feature(type = "visible_text", text = "已发送"),
            timeoutMs = 100, waitAfterMs = 0, retry = 0, onFail = "continue",
        )
        val repeatBlock = WorkflowStep(
            id = "s2", type = "repeat", label = "等待目标",
            repeat = dev.droidcue.app.data.RepeatSpec(
                mode = "until", until = Feature(type = "visible_text", text = "目标"),
                maxIterations = 3, timeoutMs = 5_000, intervalMs = 100,
            ),
            steps = listOf(
                WorkflowStep(
                    id = "c1", type = "tap", label = "子动作", packageName = "com.android.settings",
                    target = Selector(text = "发送"), waitAfterMs = 0, retry = 0,
                ),
            ),
        )
        val wf = workflow("M01 重复块阻断归因", listOf(step1, repeatBlock), WorkflowPolicy(aiFallback = false))
        h.db.saveWorkflow(wf)
        val finished = CompletableDeferred<ActiveRunState>()
        val start = h.runner.run(
            workflow = wf,
            manualRun = ManualRepeatSpec(),
            recordRun = true,
            onFinished = { finished.complete(it) },
            maxDurationMs = 5_000,
        )
        assertTrue("start=$start", start is RunStart.Started)
        val queued = h.taskEngine!!.submitMcp("执行 ${wf.name}", maxDurationMs = 5_000)
        assertTrue("queued=$queued", queued is McpSubmitResult.Queued)
        val (approver, _) = startApprover(h)
        val state = withTimeout(20_000) { finished.await() }
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode}",
            TaskStatus.FAILED, state.status,
        )
        assertEquals("password_field", state.errorCode)
        assertTrue("run-level pending from step 1 must reach terminal", state.pendingVerify)
        assertTrue("human verify hint missing: ${state.error}", state.error.orEmpty().contains("人工核实"))
        assertEquals(
            "repeat child action must never execute",
            1,
            h.service.dispatchedActions.count { it.startsWith("tap") },
        )
        val saved = h.db.getRun(state.id)!!
        val first = saved.steps.first { it.iterationPath == "1" && it.result == "failed" }
        val second = saved.steps.first { it.iterationPath == "2" && it.result == "failed" }
        assertTrue("step 1 really dispatched: ${first.postcheck}", first.postcheck.contains("已派发"))
        assertFalse(
            "repeat block dispatched nothing and must not be recorded as dispatched: ${second.postcheck}",
            second.postcheck.contains("已派发"),
        )
        assertFalse(
            "repeat block record must not inherit run-level pending hint: ${second.error}",
            second.error.orEmpty().contains("人工核实"),
        )
        val actionsAtTerminal = h.service.actions.size
        delay(300)
        assertEquals("queued MCP task must stay paused while pendingVerify is active", actionsAtTerminal, h.service.actions.size)
        assertEquals(true, h.runner.current.value?.pendingVerify)
        assertEquals(null, h.taskEngine!!.current.value)
        approver.cancel()
    }

    @Test
    fun h11NoExpectToggleTargetValueDraftCoversFullHostPollingWindowAndReplaysAt3750ms() = runBlocking {
        var now = 1_000L
        val provider = ScriptedProvider(listOf(
            { ModelDecision(null, listOf(waitCall(500, "wait_1"))) },
            { ModelDecision(null, listOf(waitCall(500, "wait_2"))) },
        ))
        val h = harness(provider, clock = { now }, pause = { ms -> now += ms })
        fun toggleElements(checked: Boolean) = listOf(
            element(
                1, text = "WLAN", viewId = "sw_wlan", bounds = "10,10,90,90",
                className = "android.widget.Switch", clickable = true, checkable = true, checked = checked,
            ),
        )
        h.service.current = snapshot(id = "s1", pageText = "设置", elements = toggleElements(false))
        h.service.deferToggleStateChange = true
        h.service.onCapture = {
            if (now >= 1_000L + 3_750L && h.service.current.elements.firstOrNull { it.id == 1 }?.checked == false) {
                val snap = h.service.current
                h.service.current = snap.copy(
                    elements = toggleElements(true),
                    pageText = "设置 WLAN 已开启",
                    fingerprint = "fp-toggle-late",
                    contentVersion = snap.contentVersion + 1,
                )
            }
        }
        val step = WorkflowStep(
            id = "s1", type = "set_toggle", label = "打开开关", packageName = "com.android.settings",
            target = Selector(text = "WLAN", resourceId = "sw_wlan"), value = true,
            timeoutMs = 1_000, waitAfterMs = 0, retry = 0,
        )
        val original = workflow("H11 无 expect 开关", listOf(step), WorkflowPolicy(aiFallback = true))
        val (state, _) = runWorkflowWithConfirmations(h, original)
        assertEquals(
            "state=${state.status} err=${state.error} code=${state.errorCode} now=$now",
            TaskStatus.SUCCEEDED, state.status,
        )
        assertTrue("repair must succeed only after the 3.75s delayed toggle: now=$now", now >= 4_750L)
        val saved = h.db.getRun(state.id)!!
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[1]" && it.result == "success" })
        assertTrue(saved.steps.any { it.iterationPath == "1.repair[2]" && it.result == "success" })
        val verify = saved.steps.first { it.iterationPath == "1.repair[verify]" && it.result == "success" }
        assertTrue("repair verify elapsed must include host polling: ${verify.elapsedMs}", verify.elapsedMs >= 2_750L)
        val draft = AiRepairDraftBuilder.build(original, saved)
        assertTrue(draft.error, draft.ok)
        val draftStep = draft.workflow!!.steps.single()
        assertEquals("set_toggle", draftStep.type)
        assertEquals(true, draftStep.value)
        assertEquals(4_750L, draftStep.timeoutMs)
        assertEquals(0L, draftStep.waitAfterMs)

        var replayNow = 1_000L
        val replayStart = 1_000L
        val replay = harness(
            ScriptedProvider(emptyList()),
            clock = { replayNow },
            pause = { ms -> replayNow += ms },
        )
        replay.service.current = snapshot(id = "r1", pageText = "设置", elements = toggleElements(false))
        replay.service.deferToggleStateChange = true
        replay.service.onCapture = {
            if (replayNow >= replayStart + 3_750L &&
                replay.service.current.elements.firstOrNull { it.id == 1 }?.checked == false
            ) {
                val snap = replay.service.current
                replay.service.current = snap.copy(
                    elements = toggleElements(true),
                    pageText = "设置 WLAN 已开启",
                    fingerprint = "fp-replay-toggle-late",
                    contentVersion = snap.contentVersion + 1,
                )
            }
        }
        val (replayState, _) = runWorkflowWithConfirmations(replay, draft.workflow!!, recordRun = false)
        assertEquals(
            "replay state=${replayState.status} err=${replayState.error} code=${replayState.errorCode} now=$replayNow",
            TaskStatus.SUCCEEDED, replayState.status,
        )
        assertTrue(
            "draft must replay past the old 3s failure point and succeed at 3.75s: now=$replayNow",
            replayNow >= replayStart + 3_750L,
        )
    }

    @Test
    fun m02RepairBlockedResolutionCarriesActualHitPackageForPermissionDialogAndSamePackage() = runBlocking {
        suspend fun runGuardBlocked(
            activePackage: String,
            sensitive: Boolean,
        ): WorkflowFallbackResolution.Blocked {
            var now = 1_000L
            val provider = ScriptedProvider(listOf({
                ModelDecision(null, listOf(setToggleCall("s1", 1, true)))
            }))
            val h = harness(provider, clock = { now }, pause = { ms -> now += ms })
            val elements = listOf(
                element(
                    1, text = "WLAN", viewId = "sw_wlan", bounds = "10,10,90,90",
                    className = "android.widget.Switch", clickable = true, checkable = true, checked = false,
                ),
            )
            h.service.current = snapshot(id = "s1", pageText = "设置", elements = elements)
            h.service.toggleReadbackGuardState = { guard ->
                DispatchCheckState(
                    cancelled = guard?.isCancelled?.invoke() == true,
                    budgetExpired = guard?.isBudgetExpired?.invoke() == true,
                    activePackage = activePackage,
                    windowPackages = listOf(activePackage),
                    sensitiveState = if (sensitive) FieldScanState.SENSITIVE else FieldScanState.CLEAN,
                    phase = DispatchPhase.POST_VERIFY,
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "set_toggle", label = "打开开关", packageName = "com.android.settings",
                target = Selector(text = "WLAN", resourceId = "old_sw"), value = true,
                waitAfterMs = 0, retry = 0,
            )
            val wf = workflow("M02 命中包", listOf(step), WorkflowPolicy(aiFallback = true))
            val recorded = mutableListOf<TaskStepData>()
            val session = WorkflowFallbackSession(
                runner = h.agent,
                recordStep = { recorded += it },
                updateProgress = {},
                audit = { _, _, _, _, _ -> },
                isCancelled = { false },
                awaitConfirmation = { ConfirmationChoice.APPROVED },
                verify = { targetStep, failure, snapshot, evidence, explicitOnly, context ->
                    WorkflowRepairVerifyPolicy.verify(
                        targetStep, failure, snapshot, evidence, explicitOnly, context,
                    )
                },
                clock = { now },
            )
            val resolution = session.handleFailure(
                workflow = wf,
                step = step,
                path = "1",
                failureCode = "element_not_found",
                failureMessage = "目标元素不存在或已消失，未执行动作",
                elapsedMs = 500,
                deviceLocked = false,
                autoUnlockFlow = false,
                remainingBudgetMs = 30_000,
                deadlineElapsedMs = now + 30_000,
                failureDispatched = false,
                failureStage = "pre_dispatch",
                targetPackage = "com.android.settings",
            )
            assertTrue(
                "expected blocked resolution, got $resolution (steps=$recorded)",
                resolution is WorkflowFallbackResolution.Blocked,
            )
            return resolution as WorkflowFallbackResolution.Blocked
        }

        val dialog = runGuardBlocked("com.android.permissioncontroller", sensitive = false)
        assertEquals("needs_user", dialog.code)
        assertEquals("com.android.permissioncontroller", dialog.packageName)

        val samePackage = runGuardBlocked("com.android.settings", sensitive = true)
        assertEquals("password_field", samePackage.code)
        assertEquals("com.android.settings", samePackage.packageName)
    }

    @Test
    fun m02ConfirmedPreDispatchBlockedExitsCarryActualHitPackageIntoResolution() = runBlocking {
        // M-02 (round 9): after the user approves a repair click and the screen is re-verified
        // before dispatch, every VerifyResult.Blocked exit must carry the actually-hit package
        // into AgentOutcome -> WorkflowRepairTerminal -> WorkflowFallbackResolution.Blocked.
        suspend fun runPreDispatchBlocked(
            blockedSnap: UiSnapshot,
            expectedCode: String,
            expectedPackage: String,
            expectedAuditDecision: String,
        ) {
            var now = 1_000L
            val provider = ScriptedProvider(listOf({
                ModelDecision(null, listOf(tapCall("s1", 1)))
            }))
            val h = harness(provider, clock = { now }, pause = { ms -> now += ms })
            val elements = listOf(
                element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
            )
            h.service.current = snapshot(id = "s1", pageText = "列表", elements = elements)
            h.service.afterReturnToForeground = { h.service.current = blockedSnap }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
                target = Selector(text = "按钮", resourceId = "old_btn"),
                waitAfterMs = 0, retry = 0,
            )
            val wf = workflow(
                "M02 确认后派发前 $expectedAuditDecision", listOf(step), WorkflowPolicy(aiFallback = true),
            )
            val recorded = mutableListOf<TaskStepData>()
            val audits = mutableListOf<Triple<String, String, String>>()
            var confirmations = 0
            val session = WorkflowFallbackSession(
                runner = h.agent,
                recordStep = { recorded += it },
                updateProgress = {},
                audit = { actionType, _, decision, targetApp, _ ->
                    audits += Triple(actionType, decision, targetApp)
                },
                isCancelled = { false },
                awaitConfirmation = {
                    confirmations++
                    ConfirmationChoice.APPROVED
                },
                verify = { targetStep, failure, snapshot, evidence, explicitOnly, context ->
                    WorkflowRepairVerifyPolicy.verify(
                        targetStep, failure, snapshot, evidence, explicitOnly, context,
                    )
                },
                clock = { now },
            )
            val resolution = session.handleFailure(
                workflow = wf,
                step = step,
                path = "1",
                failureCode = "element_not_found",
                failureMessage = "目标元素不存在或已消失，未执行动作",
                elapsedMs = 500,
                deviceLocked = false,
                autoUnlockFlow = false,
                remainingBudgetMs = 30_000,
                deadlineElapsedMs = now + 30_000,
                failureDispatched = false,
                failureStage = "pre_dispatch",
                targetPackage = "com.android.settings",
            )
            assertTrue(
                "$expectedAuditDecision expected blocked resolution, got $resolution (steps=$recorded)",
                resolution is WorkflowFallbackResolution.Blocked,
            )
            val blocked = resolution as WorkflowFallbackResolution.Blocked
            assertEquals(expectedCode, blocked.code)
            assertEquals(expectedPackage, blocked.packageName)
            assertTrue("expected confirmation request for approved repair", confirmations > 0)
            assertTrue("blocked before dispatch must not dispatch", h.service.dispatchedActions.isEmpty())
            val action = AiRepairRecordCodec.decode(recorded.first { it.iterationPath == "1.repair[1]" })!!
            assertEquals(true, action.explicitlyApproved)
            assertEquals(false, action.repairActionDispatched)
            val stop = AiRepairRecordCodec.decode(recorded.first { it.iterationPath == "1.repair[stop]" })!!
            assertEquals(expectedCode, stop.endCode)
            assertEquals(true, stop.explicitlyApproved)
            assertTrue("pre-dispatch block must not mark a pending side effect", stop.pendingSideEffect != true)
            val blockedAudits = audits.filter { it.second == expectedAuditDecision }
            assertTrue("missing independent blocked audit $expectedAuditDecision: $audits", blockedAudits.isNotEmpty())
            assertTrue(
                "blocked audit must carry the actual hit package $expectedPackage: $blockedAudits",
                blockedAudits.all { it.third == expectedPackage },
            )
        }

        // Confirmed pre-dispatch system permission dialog: the active package changes to the
        // permission controller and must not fall back to the original step package.
        runPreDispatchBlocked(
            snapshot(
                id = "dialog", packageName = "com.android.permissioncontroller",
                windowPackages = listOf("com.android.permissioncontroller"),
                windowIdentity = "id=9|title=Permission|class=GrantActivity",
                elements = emptyList(),
            ),
            expectedCode = "needs_user",
            expectedPackage = "com.android.permissioncontroller",
            expectedAuditDecision = "blocked_system_dialog",
        )
        // Sensitive page, incomplete scan and FLAG_SECURE exits keep the real hit package too.
        runPreDispatchBlocked(
            snapshot(id = "sensitive", pageText = "密码", elements = emptyList())
                .copy(hasSensitiveField = true),
            expectedCode = "password_field",
            expectedPackage = "com.android.settings",
            expectedAuditDecision = "blocked_password_field",
        )
        runPreDispatchBlocked(
            snapshot(id = "scan", pageText = "表单", elements = emptyList())
                .copy(sensitiveScanIncomplete = true),
            expectedCode = "sensitive_scan_incomplete",
            expectedPackage = "com.android.settings",
            expectedAuditDecision = "blocked_sensitive_scan_incomplete",
        )
        runPreDispatchBlocked(
            snapshot(
                id = "secure", packageName = "com.android.settings",
                secureBlocked = true, secureProbed = true, elements = emptyList(),
            ),
            expectedCode = "secure_blocked",
            expectedPackage = "com.android.settings",
            expectedAuditDecision = "blocked_secure_blocked",
        )
    }

    @Test
    fun m02PostDispatchWindowListDialogAuditAndResolutionUseActualHitPackage() = runBlocking {
        // M-02 (round 9): a permission dialog appears only in windowPackages while the active
        // package stays the original app. Both the independent audit and the blocked resolution
        // must attribute the actual hit package (com.android.permissioncontroller).
        var now = 1_000L
        val provider = ScriptedProvider(listOf({
            ModelDecision(null, listOf(tapCall("s1", 1)))
        }))
        val h = harness(provider, clock = { now }, pause = { ms -> now += ms })
        val elements = listOf(
            element(1, text = "按钮", viewId = "btn_new", bounds = "10,10,90,90", clickable = true),
        )
        h.service.current = snapshot(id = "s1", pageText = "设置", elements = elements)
        h.service.afterTap = {
            h.service.current = snapshot(
                id = "post-window-dialog",
                packageName = "com.android.settings",
                windowPackages = listOf("com.android.settings", "com.android.permissioncontroller"),
                windowIdentity = "id=1|title=Main|class=MainActivity",
                pageText = "设置",
                elements = elements,
            )
        }
        val step = WorkflowStep(
            id = "s1", type = "tap", label = "点击按钮", packageName = "com.android.settings",
            target = Selector(text = "按钮", resourceId = "old_btn"),
            waitAfterMs = 0, retry = 0,
        )
        val wf = workflow("M02 派发后窗口列表弹窗", listOf(step), WorkflowPolicy(aiFallback = true))
        val recorded = mutableListOf<TaskStepData>()
        val audits = mutableListOf<Triple<String, String, String>>()
        var confirmations = 0
        val session = WorkflowFallbackSession(
            runner = h.agent,
            recordStep = { recorded += it },
            updateProgress = {},
            audit = { actionType, _, decision, targetApp, _ ->
                audits += Triple(actionType, decision, targetApp)
            },
            isCancelled = { false },
            awaitConfirmation = {
                confirmations++
                ConfirmationChoice.APPROVED
            },
            verify = { targetStep, failure, snapshot, evidence, explicitOnly, context ->
                WorkflowRepairVerifyPolicy.verify(
                    targetStep, failure, snapshot, evidence, explicitOnly, context,
                )
            },
            clock = { now },
        )
        val resolution = session.handleFailure(
            workflow = wf,
            step = step,
            path = "1",
            failureCode = "element_not_found",
            failureMessage = "目标元素不存在或已消失，未执行动作",
            elapsedMs = 500,
            deviceLocked = false,
            autoUnlockFlow = false,
            remainingBudgetMs = 30_000,
            deadlineElapsedMs = now + 30_000,
            failureDispatched = false,
            failureStage = "pre_dispatch",
            targetPackage = "com.android.settings",
        )
        assertEquals("active package remains the original app", "com.android.settings", h.service.current.packageName)
        assertTrue(
            "permission dialog only appears in the window list",
            "com.android.permissioncontroller" in h.service.current.windowPackages,
        )
        assertTrue("expected blocked resolution, got $resolution (steps=$recorded)", resolution is WorkflowFallbackResolution.Blocked)
        val blocked = resolution as WorkflowFallbackResolution.Blocked
        assertEquals("needs_user", blocked.code)
        assertEquals("com.android.permissioncontroller", blocked.packageName)
        assertTrue("expected confirmation request", confirmations > 0)
        assertTrue("repair click must be dispatched before the post snapshot", h.service.dispatchedActions.any { it.startsWith("tap") })
        val action = AiRepairRecordCodec.decode(recorded.first { it.iterationPath == "1.repair[1]" })!!
        assertEquals(true, action.explicitlyApproved)
        assertEquals(true, action.repairActionDispatched)
        val stop = AiRepairRecordCodec.decode(recorded.first { it.iterationPath == "1.repair[stop]" })!!
        assertEquals("needs_user", stop.endCode)
        assertEquals(true, stop.pendingSideEffect)
        assertEquals(true, stop.explicitlyApproved)
        val blockedAudits = audits.filter { it.second == "blocked_needs_user" }
        assertTrue("missing blocked audit: $audits", blockedAudits.isNotEmpty())
        assertTrue(
            "post-dispatch audit must attribute the actual hit package, got $blockedAudits",
            blockedAudits.all { it.third == "com.android.permissioncontroller" },
        )
    }

    @Test
    fun n03SameElementSecondaryFieldsNegateAcrossWaitExpectAndFinishPaths() = runBlocking {
        suspend fun runWaitSameElement(text: String, description: String, expectText: String): TaskStatus {
            var now = 1_000L
            val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms })
            h.service.current = snapshot(
                id = "s1",
                // Label-only pageText: verification must rely on the element's complete fields.
                pageText = text,
                elements = listOf(
                    element(
                        id = 2, text = text, description = description, viewId = "txt_result",
                        bounds = "10,110,90,190", clickable = false,
                    ),
                ),
            )
            val step = WorkflowStep(
                id = "s1", type = "wait_for", label = "等待", packageName = "com.android.settings",
                expect = Feature(type = "visible_text", text = expectText),
                timeoutMs = 300, waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("N03 wait $text/$description", listOf(step), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        suspend fun runExpectSameElement(text: String, description: String, expectText: String): TaskStatus {
            var now = 1_000L
            val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms })
            val target = element(1, text = "发送", viewId = "btn_send", bounds = "10,10,90,90", clickable = true)
            h.service.current = snapshot(id = "s1", pageText = "首页", elements = listOf(target))
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2", pageText = text, fingerprint = "fp-n03-expect-$text-$description",
                    elements = listOf(
                        target,
                        element(
                            id = 2, text = text, description = description, viewId = "txt_result",
                            bounds = "10,110,90,190", clickable = false,
                        ),
                    ),
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
                target = Selector(text = "发送"),
                expect = Feature(type = "visible_text", text = expectText),
                timeoutMs = 150, waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("N03 expect $text/$description", listOf(step), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        suspend fun runFinishSameElement(text: String, description: String, evidence: String): TaskStatus {
            val provider = ScriptedProvider(listOf(
                { ModelDecision(null, listOf(tapCall("s1", 1))) },
                { ModelDecision(null, listOf(finishCall("done", evidence))) },
            ))
            val h = harness(provider)
            val target = element(1, text = "发送", viewId = "btn_send_new", bounds = "10,10,90,90", clickable = true)
            h.service.current = snapshot(id = "s1", pageText = "首页", elements = listOf(target))
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2", pageText = text, fingerprint = "fp-n03-finish-$text-$description",
                    elements = listOf(
                        target,
                        element(
                            id = 2, text = text, description = description, viewId = "txt_result",
                            bounds = "10,110,90,190", clickable = false,
                        ),
                    ),
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
                target = Selector(text = "发送", resourceId = "old_send"), waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("N03 finish $text/$description", listOf(step)),
            ).first.status
        }
        val negCases = listOf(
            Triple("发送成功", "false", "发送成功"),
            Triple("发送成功", "发送成功 false", "发送成功"),
            Triple("Send successful", "false", "Send successful"),
        )
        for ((text, description, evidence) in negCases) {
            assertEquals(
                "wait_for must reject same-element negative '$text'/'$description'",
                TaskStatus.FAILED, runWaitSameElement(text, description, evidence),
            )
            assertEquals(
                "explicit expect must reject same-element negative '$text'/'$description'",
                TaskStatus.FAILED, runExpectSameElement(text, description, evidence),
            )
            assertEquals(
                "finish readback must reject same-element negative '$text'/'$description'",
                TaskStatus.FAILED, runFinishSameElement(text, description, evidence),
            )
        }
        assertEquals(TaskStatus.SUCCEEDED, runWaitSameElement("发送成功", "true", "发送成功"))
        assertEquals(TaskStatus.SUCCEEDED, runExpectSameElement("发送成功", "true", "发送成功"))
        assertEquals(TaskStatus.SUCCEEDED, runFinishSameElement("发送成功", "true", "发送成功"))
    }

    // M-1: production-form split title/value elements must be judged as one result context across
    // wait_for, explicit expect, repeat until and Agent finish (same rule as repair readback).
    @Test
    fun m1AdjacentIndependentControlNegationIsConsistentAcrossAllVisibleTextPaths() = runBlocking {
        fun resultElements(
            title: String,
            value: String?,
            extra: List<ScreenElement> = emptyList(),
            source: String = "tree",
        ): List<ScreenElement> = buildList {
            add(
                element(
                    2, text = title, viewId = "txt_result_title", bounds = "10,110,90,150",
                    clickable = false, source = source,
                )
            )
            if (value != null) {
                add(
                    element(
                        3, text = value, viewId = "txt_result_value", bounds = "10,150,90,190",
                        clickable = false, source = source,
                    )
                )
            }
            addAll(extra)
        }
        fun pageOf(elements: List<ScreenElement>): String = elements.joinToString("\n") { it.text }

        suspend fun runWaitElements(elements: List<ScreenElement>, expectText: String): TaskStatus {
            var now = 1_000L
            val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms })
            h.service.current = snapshot(id = "s1", pageText = pageOf(elements), elements = elements)
            val step = WorkflowStep(
                id = "s1", type = "wait_for", label = "等待", packageName = "com.android.settings",
                expect = Feature(type = "visible_text", text = expectText),
                timeoutMs = 300, waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("M1 wait $expectText", listOf(step), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        suspend fun runExpectElements(elements: List<ScreenElement>, expectText: String): TaskStatus {
            var now = 1_000L
            val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms })
            val target = element(1, text = "发送", viewId = "btn_send", bounds = "10,10,90,90", clickable = true)
            h.service.current = snapshot(id = "s1", pageText = "首页", elements = listOf(target))
            h.service.afterTap = {
                h.service.current = snapshot(
                    id = "s2",
                    pageText = pageOf(elements),
                    fingerprint = "fp-m1-expect-${pageOf(elements).hashCode()}",
                    elements = listOf(target) + elements,
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
                target = Selector(text = "发送"),
                expect = Feature(type = "visible_text", text = expectText),
                timeoutMs = 150, waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("M1 expect $expectText", listOf(step), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        suspend fun runRepeatUntil(elements: List<ScreenElement>, untilText: String): TaskStatus {
            var now = 1_000L
            val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms })
            h.service.current = snapshot(id = "s1", pageText = pageOf(elements), elements = elements)
            val child = WorkflowStep(
                id = "child", type = "press_key", key = "back", label = "返回",
                packageName = "com.android.settings", waitAfterMs = 0, retry = 0,
            )
            val repeat = WorkflowStep(
                id = "r1", type = "repeat", label = "等待结果",
                repeat = dev.droidcue.app.data.RepeatSpec(
                    mode = "until",
                    until = Feature(type = "visible_text", text = untilText),
                    maxIterations = 1,
                    timeoutMs = 5_000,
                    intervalMs = 100,
                ),
                steps = listOf(child),
            )
            return runWorkflowWithConfirmations(
                h, workflow("M1 repeat $untilText", listOf(repeat), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        fun agentFinishVerified(elements: List<ScreenElement>, evidence: String): Boolean {
            val base = snapshot(id = "s1", pageText = "首页", elements = emptyList())
            val fresh = snapshot(
                id = "s2",
                pageText = pageOf(elements),
                fingerprint = "fp-m1-finish-${pageOf(elements).hashCode()}",
                elements = elements,
            )
            val state = dev.droidcue.app.agent.AgentLoopState()
            val outcome = state.finishOutcome("完成", null, evidence, fresh, base, executedInBatch = 0)
            assertEquals(
                "AgentLoopState.finishOutcome and finishVerified must agree",
                dev.droidcue.app.agent.AgentLoopPolicy.finishVerified(evidence, fresh, base, 0),
                outcome.verified,
            )
            return outcome.verified
        }

        val negCases = listOf(
            Triple("发送成功：", "false", "成功"),
            Triple("发送成功：", "否", "成功"),
            Triple("发送成功：", "no", "成功"),
            Triple("发送成功", "false", "发送成功"),
            Triple("Send successful:", "false", "successful"),
            Triple("Send successful", "no", "successful"),
        )
        for ((title, value, shortNeedle) in negCases) {
            val elements = resultElements(title, value)
            val needle = if (title.startsWith("Send")) "successful" else shortNeedle
            assertEquals(
                "wait_for must reject split adjacent negative $title/$value",
                TaskStatus.FAILED, runWaitElements(elements, needle),
            )
            assertEquals(
                "explicit expect must reject split adjacent negative $title/$value",
                TaskStatus.FAILED, runExpectElements(elements, needle),
            )
            assertEquals(
                "repeat until must reject split adjacent negative $title/$value",
                TaskStatus.FAILED, runRepeatUntil(elements, needle),
            )
            assertFalse(
                "Agent finish must reject split adjacent negative $title/$value",
                agentFinishVerified(elements, needle),
            )
        }
        val positives = listOf(
            Triple("发送成功：", "true", "发送成功："),
            Triple("发送成功：", "是", "发送成功："),
            Triple("发送成功", "true", "发送成功"),
            Triple("Send successful:", "true", "Send successful:"),
            Triple("Send successful", "yes", "Send successful"),
        )
        for ((title, value, evidence) in positives) {
            val elements = resultElements(title, value)
            assertEquals(
                "wait_for positive $title/$value",
                TaskStatus.SUCCEEDED, runWaitElements(elements, evidence),
            )
            assertEquals(
                "explicit expect positive $title/$value",
                TaskStatus.SUCCEEDED, runExpectElements(elements, evidence),
            )
            assertEquals(
                "repeat until positive $title/$value",
                TaskStatus.SUCCEEDED, runRepeatUntil(elements, evidence),
            )
            assertTrue(
                "Agent finish positive $title/$value",
                agentFinishVerified(elements, evidence),
            )
        }

        // OCR line-split result controls and same-row label/value controls share the same rule.
        val ocrElements = resultElements("发送成功：", "false", source = "ocr")
        assertEquals(TaskStatus.FAILED, runWaitElements(ocrElements, "发送成功："))
        assertEquals(TaskStatus.FAILED, runExpectElements(ocrElements, "发送成功："))
        assertEquals(TaskStatus.FAILED, runRepeatUntil(ocrElements, "发送成功："))
        assertFalse(agentFinishVerified(ocrElements, "发送成功："))
        val sideBySideTitle = element(
            2, text = "发送成功：", viewId = "txt_side_title", bounds = "10,110,90,150", clickable = false,
        )
        val sideBySideValue = element(
            3, text = "false", viewId = "txt_side_value", bounds = "90,110,150,150", clickable = false,
        )
        val sideElements = listOf(sideBySideTitle, sideBySideValue)
        assertEquals(TaskStatus.FAILED, runWaitElements(sideElements, "发送成功："))
        assertEquals(TaskStatus.SUCCEEDED, runWaitElements(resultElements("发送成功：", "true"), "成功"))

        // Unrelated far boolean / composite region must not reject the positive title.
        val farFalse = element(
            9, text = "false", viewId = "txt_far_region", bounds = "10,310,90,350", clickable = false,
        )
        val unrelatedComposite = element(
            10, text = "Auto backup: false", viewId = "txt_unrelated_composite",
            bounds = "10,150,90,190", clickable = false,
        )
        for (extra in listOf(farFalse, unrelatedComposite)) {
            val elements = resultElements("发送成功", null, listOf(extra))
            assertEquals(
                "far/unrelated control must not reject wait_for: ${extra.text}",
                TaskStatus.SUCCEEDED, runWaitElements(elements, "发送成功"),
            )
            assertEquals(
                "far/unrelated control must not reject expect: ${extra.text}",
                TaskStatus.SUCCEEDED, runExpectElements(elements, "发送成功"),
            )
            assertEquals(
                "far/unrelated control must not reject repeat until: ${extra.text}",
                TaskStatus.SUCCEEDED, runRepeatUntil(elements, "发送成功"),
            )
            assertTrue(
                "far/unrelated control must not reject Agent finish: ${extra.text}",
                agentFinishVerified(elements, "发送成功"),
            )
        }

        // M-1 residual (v0.15.24): titles with non-empty secondary fields or multi-line text plus
        // an adjacent pure negative result value must reject across all four visible-text paths.
        fun multiFieldElements(
            title: String,
            description: String = "",
            value: String? = null,
            source: String = "tree",
            extra: List<ScreenElement> = emptyList(),
        ): List<ScreenElement> = buildList {
            add(
                element(
                    2, text = title, description = description, viewId = "txt_result_title",
                    bounds = "10,110,90,150", clickable = false, source = source,
                )
            )
            if (value != null) {
                add(
                    element(
                        3, text = value, viewId = "txt_result_value", bounds = "10,150,90,190",
                        clickable = false, source = source,
                    )
                )
            }
            addAll(extra)
        }
        val residualNegatives = listOf(
            Triple("发送成功", "点击查看", "false"),
            Triple("发送成功", "点击查看", "否"),
            Triple("发送成功", "点击查看", "no"),
            Triple("发送成功", "点击查看", "不是"),
            Triple("发送成功", "点击查看", "未"),
            Triple("发送成功\n点击查看详情", "", "false"),
            Triple("发送成功\n点击查看详情", "", "否"),
            Triple("Send successful", "点击查看", "no"),
        )
        for ((title, description, value) in residualNegatives) {
            val elements = multiFieldElements(title, description, value)
            val needle = if (title.startsWith("Send")) "successful" else "发送成功"
            assertEquals(
                "wait_for must reject secondary/multi-line title $title/$description + $value",
                TaskStatus.FAILED, runWaitElements(elements, needle),
            )
            assertEquals(
                "explicit expect must reject secondary/multi-line title $title/$description + $value",
                TaskStatus.FAILED, runExpectElements(elements, needle),
            )
            assertEquals(
                "repeat until must reject secondary/multi-line title $title/$description + $value",
                TaskStatus.FAILED, runRepeatUntil(elements, needle),
            )
            assertFalse(
                "Agent finish must reject secondary/multi-line title $title/$description + $value",
                agentFinishVerified(elements, needle),
            )
        }

        // Tree title + tree adjacent negative value + OCR-only duplicate title (no value of its
        // own): the duplicate anchor must not resurrect a result already rejected by the tree.
        val treeTitleWithOcrCopy = buildList {
            add(
                element(
                    2, text = "发送成功", viewId = "txt_tree_title", bounds = "10,110,90,150",
                    clickable = false,
                )
            )
            add(
                element(
                    3, text = "false", viewId = "txt_tree_value", bounds = "10,150,90,190",
                    clickable = false,
                )
            )
            add(
                element(
                    4, text = "发送成功", viewId = "ocr_title_dup", bounds = "10,110,90,150",
                    clickable = false, source = "ocr",
                )
            )
            add(
                element(
                    5, text = "否", viewId = "txt_tree_second_value", bounds = "10,190,90,230",
                    clickable = false,
                )
            )
        }
        assertEquals(TaskStatus.FAILED, runWaitElements(treeTitleWithOcrCopy, "发送成功"))
        assertEquals(TaskStatus.FAILED, runExpectElements(treeTitleWithOcrCopy, "发送成功"))
        assertEquals(TaskStatus.FAILED, runRepeatUntil(treeTitleWithOcrCopy, "发送成功"))
        assertFalse(agentFinishVerified(treeTitleWithOcrCopy, "发送成功"))
        val ocrCopyOnly = listOf(
            element(
                2, text = "发送成功", viewId = "txt_tree_title", bounds = "10,110,90,150",
                clickable = false,
            ),
            element(
                3, text = "false", viewId = "txt_tree_value", bounds = "10,150,90,190",
                clickable = false,
            ),
            element(
                4, text = "发送成功", viewId = "ocr_title_dup", bounds = "10,110,90,150",
                clickable = false, source = "ocr",
            ),
        )
        assertEquals(TaskStatus.FAILED, runWaitElements(ocrCopyOnly, "发送成功"))
        assertEquals(TaskStatus.FAILED, runExpectElements(ocrCopyOnly, "发送成功"))
        assertEquals(TaskStatus.FAILED, runRepeatUntil(ocrCopyOnly, "发送成功"))
        assertFalse(agentFinishVerified(ocrCopyOnly, "发送成功"))

        // Positive regressions: true/是 remain accepted for secondary/multi-line titles, and an
        // unrelated far false region must not reject the positive result.
        val residualPositives = listOf(
            Triple("发送成功", "点击查看", "true"),
            Triple("发送成功", "点击查看", "是"),
            Triple("发送成功\n点击查看详情", "", "true"),
            Triple("发送成功\n点击查看详情", "", "是"),
            Triple("Send successful", "点击查看", "yes"),
        )
        for ((title, description, value) in residualPositives) {
            val elements = multiFieldElements(title, description, value)
            val needle = if (title.startsWith("Send")) "successful" else "发送成功"
            assertEquals(
                "wait_for positive secondary/multi-line title $title/$description + $value",
                TaskStatus.SUCCEEDED, runWaitElements(elements, needle),
            )
            assertEquals(
                "explicit expect positive secondary/multi-line title $title/$description + $value",
                TaskStatus.SUCCEEDED, runExpectElements(elements, needle),
            )
            assertEquals(
                "repeat until positive secondary/multi-line title $title/$description + $value",
                TaskStatus.SUCCEEDED, runRepeatUntil(elements, needle),
            )
            assertTrue(
                "Agent finish positive secondary/multi-line title $title/$description + $value",
                agentFinishVerified(elements, needle),
            )
        }
        val multiFieldFarFalse = multiFieldElements(
            "发送成功", "点击查看", "true", extra = listOf(farFalse),
        )
        assertEquals(TaskStatus.SUCCEEDED, runWaitElements(multiFieldFarFalse, "发送成功"))
        assertEquals(TaskStatus.SUCCEEDED, runExpectElements(multiFieldFarFalse, "发送成功"))
        assertEquals(TaskStatus.SUCCEEDED, runRepeatUntil(multiFieldFarFalse, "发送成功"))
        assertTrue(agentFinishVerified(multiFieldFarFalse, "发送成功"))
        val multiFieldNoAdjacentFarFalse = multiFieldElements(
            "发送成功", "点击查看", null, extra = listOf(farFalse),
        )
        assertEquals(TaskStatus.SUCCEEDED, runWaitElements(multiFieldNoAdjacentFarFalse, "发送成功"))
        assertEquals(TaskStatus.SUCCEEDED, runExpectElements(multiFieldNoAdjacentFarFalse, "发送成功"))
        assertEquals(TaskStatus.SUCCEEDED, runRepeatUntil(multiFieldNoAdjacentFarFalse, "发送成功"))
        assertTrue(agentFinishVerified(multiFieldNoAdjacentFarFalse, "发送成功"))
    }

    // M-1 residual (v0.15.25): sentence-end punctuation, real SnapshotOcrEnricher
    // description-field/punctuation copies and no-element pageText with an intermediate
    // description line must reject across wait_for / explicit expect / repeat until / Agent finish.
    @Test
    fun m1ResidualPunctuationOcrAndPageTextNegationsAcrossFourPaths() = runBlocking {
        fun pageOf(elements: List<ScreenElement>): String = elements.joinToString("\n") { it.text }

        suspend fun runWaitSnapshot(
            target: UiSnapshot,
            expectText: String,
            ocr: SnapshotOcrEnricher? = null,
        ): TaskStatus {
            var now = 1_000L
            val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms }, snapshotOcr = ocr)
            h.service.current = target
            val step = WorkflowStep(
                id = "s1", type = "wait_for", label = "等待", packageName = "com.android.settings",
                expect = Feature(type = "visible_text", text = expectText),
                timeoutMs = 300, waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("M1R wait $expectText", listOf(step), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        suspend fun runExpectSnapshot(
            target: UiSnapshot,
            expectText: String,
            ocr: SnapshotOcrEnricher? = null,
        ): TaskStatus {
            var now = 1_000L
            val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms }, snapshotOcr = ocr)
            val button = element(1, text = "发送", viewId = "btn_send", bounds = "10,10,90,90", clickable = true)
            h.service.current = snapshot(id = "s1", pageText = "首页", elements = listOf(button))
            h.service.afterTap = {
                h.service.current = target.copy(
                    elements = listOf(button) +
                        target.elements.map { it.copy(windowIdentity = target.windowIdentity) },
                    fingerprint = "fp-expect-${target.pageText.hashCode()}",
                )
            }
            val step = WorkflowStep(
                id = "s1", type = "tap", label = "发送", packageName = "com.android.settings",
                target = Selector(text = "发送"),
                expect = Feature(type = "visible_text", text = expectText),
                timeoutMs = 150, waitAfterMs = 0, retry = 0,
            )
            return runWorkflowWithConfirmations(
                h, workflow("M1R expect $expectText", listOf(step), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        suspend fun runRepeatSnapshot(
            target: UiSnapshot,
            untilText: String,
            ocr: SnapshotOcrEnricher? = null,
        ): TaskStatus {
            var now = 1_000L
            val h = harness(ScriptedProvider(emptyList()), clock = { now }, pause = { ms -> now += ms }, snapshotOcr = ocr)
            h.service.current = target
            val child = WorkflowStep(
                id = "child", type = "press_key", key = "back", label = "返回",
                packageName = "com.android.settings", waitAfterMs = 0, retry = 0,
            )
            val repeat = WorkflowStep(
                id = "r1", type = "repeat", label = "等待结果",
                repeat = dev.droidcue.app.data.RepeatSpec(
                    mode = "until",
                    until = Feature(type = "visible_text", text = untilText),
                    maxIterations = 1,
                    timeoutMs = 5_000,
                    intervalMs = 100,
                ),
                steps = listOf(child),
            )
            return runWorkflowWithConfirmations(
                h, workflow("M1R repeat $untilText", listOf(repeat), WorkflowPolicy(aiFallback = false)),
            ).first.status
        }
        fun finishVerified(target: UiSnapshot, evidence: String): Boolean {
            val base = snapshot(id = "s1", pageText = "首页", elements = emptyList())
            val fresh = target.copy(fingerprint = "fp-finish-${target.pageText.hashCode()}")
            val state = dev.droidcue.app.agent.AgentLoopState()
            val outcome = state.finishOutcome("完成", null, evidence, fresh, base, executedInBatch = 0)
            assertEquals(
                "AgentLoopState.finishOutcome and finishVerified must agree",
                dev.droidcue.app.agent.AgentLoopPolicy.finishVerified(evidence, fresh, base, 0),
                outcome.verified,
            )
            return outcome.verified
        }
        suspend fun assertAllFour(
            label: String,
            target: UiSnapshot,
            needle: String,
            expected: TaskStatus,
            ocrFactory: (() -> Pair<SnapshotOcrEnricher, FixedTextRecognizer>)? = null,
            enrichForFinish: (suspend (UiSnapshot) -> UiSnapshot)? = null,
        ) {
            val (waitOcr, waitRec) = ocrFactory?.invoke() ?: (null to null)
            assertEquals("$label wait_for", expected, runWaitSnapshot(target, needle, waitOcr))
            if (waitRec != null && expected == TaskStatus.FAILED) {
                assertTrue("$label wait_for must really run OCR", waitRec.calls >= 1)
            }
            val (expectOcr, expectRec) = ocrFactory?.invoke() ?: (null to null)
            assertEquals("$label explicit expect", expected, runExpectSnapshot(target, needle, expectOcr))
            if (expectRec != null && expected == TaskStatus.FAILED) {
                assertTrue("$label expect must really run OCR", expectRec.calls >= 1)
            }
            val (repeatOcr, repeatRec) = ocrFactory?.invoke() ?: (null to null)
            assertEquals("$label repeat until", expected, runRepeatSnapshot(target, needle, repeatOcr))
            if (repeatRec != null && expected == TaskStatus.FAILED) {
                assertTrue("$label repeat until must really run OCR", repeatRec.calls >= 1)
            }
            val finishTarget = enrichForFinish?.invoke(target) ?: target
            assertEquals("$label Agent finish", expected == TaskStatus.SUCCEEDED, finishVerified(finishTarget, needle))
        }
        fun resultSnapshot(
            text: String,
            description: String = "",
            pageText: String = "",
            extra: List<ScreenElement> = emptyList(),
        ): UiSnapshot {
            val elements = listOf(
                element(
                    2, text = text, description = description, viewId = "txt_result",
                    bounds = "10,110,90,150", clickable = false,
                ),
            ) + extra
            return snapshot(
                id = "s2",
                pageText = pageText.ifEmpty { pageOf(elements) },
                elements = elements,
            )
        }
        val shot = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        fun ocrEnricherFactory(
            recognized: String,
            bounds: String = "10,110,90,150",
        ): () -> Pair<SnapshotOcrEnricher, FixedTextRecognizer> = {
            val parts = bounds.split(",").map { it.toInt() }
            val recognizer = FixedTextRecognizer(
                RecognizedText(recognized, parts[0], parts[1], parts[2], parts[3], 0.99f),
            )
            SnapshotOcrEnricher(
                recognizer,
                { true },
                { true },
                { l, t, r, b -> android.graphics.Rect(l, t, r, b) },
            ) to recognizer
        }
        val farFalse = element(
            9, text = "false", viewId = "txt_far_region", bounds = "10,310,90,350", clickable = false,
        )
        // 1. Punctuation title + same-element secondary/multiline negative value.
        for ((text, description, needle) in listOf(
            Triple("发送成功！", "false", "发送成功"),
            Triple("发送成功！", "否", "发送成功"),
            Triple("发送成功！\nfalse", "", "发送成功"),
            Triple("Send successful!", "false", "successful"),
        )) {
            assertAllFour(
                "punctuation negative $text/$description",
                resultSnapshot(text, description),
                needle,
                TaskStatus.FAILED,
            )
        }
        // 2. OCR description-field copy and punctuation OCR copy via real SnapshotOcrEnricher.
        val treeDescription = snapshot(
            id = "s2",
            pageText = "状态\n发送成功 false",
            elements = listOf(
                element(
                    2, text = "状态", description = "发送成功 false", viewId = "txt_result",
                    bounds = "10,110,90,150", clickable = false,
                ),
            ),
            screenshotBase64 = shot,
            screenshotWidth = 1000,
            screenshotHeight = 1000,
        )
        val descriptionOcr = ocrEnricherFactory("发送成功")
        assertAllFour(
            "OCR description-field copy",
            treeDescription,
            "发送成功",
            TaskStatus.FAILED,
            ocrFactory = descriptionOcr,
            enrichForFinish = { tree ->
                val (enricher, recognizer) = ocrEnricherFactory("发送成功").invoke()
                val enriched = enricher.enrich(tree, force = true)
                assertEquals(1, recognizer.calls)
                enriched
            },
        )
        val treePunctuation = snapshot(
            id = "s2",
            pageText = "发送成功\nfalse",
            elements = listOf(
                element(
                    2, text = "发送成功", description = "false", viewId = "txt_result",
                    bounds = "10,110,90,150", clickable = false,
                ),
            ),
            screenshotBase64 = shot,
            screenshotWidth = 1000,
            screenshotHeight = 1000,
        )
        val punctuationOcr = ocrEnricherFactory("发送成功！")
        assertAllFour(
            "OCR punctuation copy",
            treePunctuation,
            "发送成功！",
            TaskStatus.FAILED,
            ocrFactory = punctuationOcr,
            enrichForFinish = { tree ->
                val (enricher, recognizer) = ocrEnricherFactory("发送成功！").invoke()
                val enriched = enricher.enrich(tree, force = true)
                assertEquals(1, recognizer.calls)
                enriched
            },
        )
        // 3. No-element pageText with intermediate description line + negative value.
        val pageOnly = snapshot(id = "s2", pageText = "发送成功\n点击查看\nfalse", elements = emptyList())
        assertAllFour("pageText intermediate description negative", pageOnly, "发送成功", TaskStatus.FAILED)
        // Positive regressions: true/是, positive pageText, and unrelated far false never reject.
        for ((text, description, needle) in listOf(
            Triple("发送成功！", "true", "发送成功"),
            Triple("发送成功！", "是", "发送成功"),
            Triple("Send successful!", "true", "successful"),
        )) {
            assertAllFour(
                "punctuation positive $text/$description",
                resultSnapshot(text, description),
                needle,
                TaskStatus.SUCCEEDED,
            )
        }
        assertAllFour(
            "pageText intermediate description positive",
            snapshot(id = "s2", pageText = "发送成功\n点击查看\ntrue", elements = emptyList()),
            "发送成功",
            TaskStatus.SUCCEEDED,
        )
        assertAllFour(
            "unrelated far false",
            resultSnapshot("发送成功！", pageText = "发送成功！\nfalse", extra = listOf(farFalse)),
            "发送成功",
            TaskStatus.SUCCEEDED,
        )
        val positiveDescriptionOcr = ocrEnricherFactory("发送成功！")
        assertAllFour(
            "OCR positive result stays accepted with skipped duplicate",
            snapshot(
                id = "s2",
                pageText = "发送成功\ntrue",
                elements = listOf(
                    element(
                        2, text = "发送成功", description = "true", viewId = "txt_result",
                        bounds = "10,110,90,150", clickable = false,
                    ),
                ),
                screenshotBase64 = shot,
                screenshotWidth = 1000,
                screenshotHeight = 1000,
            ),
            "发送成功",
            TaskStatus.SUCCEEDED,
            ocrFactory = positiveDescriptionOcr,
            enrichForFinish = { tree ->
                val (enricher, recognizer) = ocrEnricherFactory("发送成功！").invoke()
                val enriched = enricher.enrich(tree, force = true)
                assertEquals(1, recognizer.calls)
                enriched
            },
        )
    }

}
