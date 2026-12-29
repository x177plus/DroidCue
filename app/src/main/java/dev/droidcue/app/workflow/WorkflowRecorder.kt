package dev.droidcue.app.workflow

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.droidcue.app.accessibility.CaptureResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.data.newId
import dev.droidcue.app.safety.ProtectedApps
import dev.droidcue.app.service.RecorderForegroundService
import dev.droidcue.app.task.DataClearBarrier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RecordingState(
    val active: Boolean = false,
    val paused: Boolean = false,
    val startedAt: Long = 0,
    val stepCount: Int = 0,
    val draftId: String? = null,
    val message: String? = null,
    val aborted: Boolean = false,
)

class WorkflowRecorder(
    context: Context,
    private val db: AppDatabase,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val dataBarrier: DataClearBarrier? = null,
) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    private val lock = Any()
    private val steps = mutableListOf<WorkflowStep>()
    private var lastPackage: String? = null
    private var baselineCaptured = false
    private var lastStepAt = 0L
    private var timeoutJob: Job? = null
    private var activeListener: ((AccessibilityEvent, DroidCueAccessibilityService) -> Unit)? = null
    /** H12-02 residual: data generation frozen when recording started. */
    private var recordingEpoch = 0L
    private var sessionCounter = 0L
    private var activeSession = 0L
    private var stopInProgressSession = 0L
    /** H12-02 residual test hook: runs after stop snapshots steps and before the barrier/DB write. */
    @Volatile internal var beforeSaveDraftHook: (() -> Unit)? = null

    private data class DraftPlan(
        val session: Long,
        val epoch: Long,
        val definition: WorkflowDefinition,
        val stepCount: Int,
    )

    fun start(): Boolean = synchronized(lock) {
        if (_state.value.active) return true
        val service = DroidCueAccessibilityService.instance
        if (service == null || !service.isConnected()) {
            _state.value = RecordingState(message = "无障碍服务未连接，请先在设置中开启")
            return false
        }
        steps.clear()
        lastPackage = null
        baselineCaptured = false
        lastStepAt = 0L
        sessionCounter++
        activeSession = sessionCounter
        stopInProgressSession = 0L
        recordingEpoch = dataBarrier?.currentDataEpoch() ?: 0L
        val listener: (AccessibilityEvent, DroidCueAccessibilityService) -> Unit = { event, svc -> onAccessibilityEvent(event, svc) }
        activeListener = listener
        service.eventListener = listener
        _state.value = RecordingState(active = true, startedAt = System.currentTimeMillis())
        RecorderForegroundService.start(appContext)
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(10 * 60 * 1000L)
            if (_state.value.active) {
                stop()
            }
        }
        true
    }

    fun stop() {
        var plan: DraftPlan? = null
        var emptyMessage: String? = null
        synchronized(lock) {
            val current = _state.value
            if (!current.active) return
            if (stopInProgressSession != 0L && stopInProgressSession == activeSession) return
            detachActiveCaptureLocked()
            if (current.aborted || steps.isEmpty()) {
                emptyMessage = if (current.aborted) "录制已因硬保护/敏感 App 终止，未生成草案" else "没有捕获到可操作步骤"
                _state.value = current.copy(active = false, stepCount = steps.size, message = emptyMessage)
                steps.clear()
                activeSession = 0L
                stopInProgressSession = 0L
                return
            }
            val now = System.currentTimeMillis()
            val name = "录制流程 " + SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(now))
            val definition = WorkflowDefinition(
                id = newId("wf"),
                name = name,
                version = 1,
                source = "record",
                enabled = false,
                draft = true,
                trigger = Trigger(),
                policy = WorkflowPolicy(),
                steps = steps.toList(),
                createdAt = now,
                updatedAt = now,
            )
            plan = DraftPlan(
                session = activeSession,
                epoch = recordingEpoch,
                definition = definition,
                stepCount = steps.size,
            )
            stopInProgressSession = activeSession
        }
        val pending = plan ?: return
        beforeSaveDraftHook?.invoke()
        var saved = false
        val persist = {
            synchronized(lock) {
                if (activeSession == pending.session && stopInProgressSession == pending.session) {
                    db.saveWorkflow(pending.definition)
                    _state.value = _state.value.copy(
                        active = false,
                        paused = false,
                        stepCount = pending.stepCount,
                        draftId = pending.definition.id,
                        message = "已生成草案「${pending.definition.name}」：共 ${pending.definition.countSteps()} 个动作，请审阅、编辑并试运行后再保存启用",
                    )
                    steps.clear()
                    activeSession = 0L
                    stopInProgressSession = 0L
                    saved = true
                    true
                } else {
                    false
                }
            }
        }
        val barrier = dataBarrier
        if (barrier != null) {
            runCatching {
                barrier.withDataEpoch(pending.epoch) { persist() }
            }.onFailure { t ->
                synchronized(lock) {
                    if (activeSession == pending.session) {
                        activeSession = 0L
                        stopInProgressSession = 0L
                        steps.clear()
                        _state.value = RecordingState(message = "保存录制草案失败：${t.message ?: t.javaClass.simpleName}")
                    }
                }
            }
        } else {
            runCatching { persist() }.onFailure { t ->
                synchronized(lock) {
                    if (activeSession == pending.session) {
                        activeSession = 0L
                        stopInProgressSession = 0L
                        steps.clear()
                        _state.value = RecordingState(message = "保存录制草案失败：${t.message ?: t.javaClass.simpleName}")
                    }
                }
            }
        }
        if (!saved) {
            synchronized(lock) {
                if (activeSession == pending.session) {
                    // Generation advanced (clear-all-data) without an explicit discard/hook.
                    activeSession = 0L
                    stopInProgressSession = 0L
                    steps.clear()
                    _state.value = RecordingState(message = "数据已清除，录制草案已丢弃")
                }
            }
        }
    }

    fun discard() = synchronized(lock) {
        if (!_state.value.active) {
            activeSession = 0L
            stopInProgressSession = 0L
            _state.value = RecordingState()
            return
        }
        detachActiveCaptureLocked()
        steps.clear()
        activeSession = 0L
        stopInProgressSession = 0L
        _state.value = RecordingState(message = "已取消录制")
    }

    /** H12-02 residual: clear-all-data revokes the recorder BEFORE advancing the data epoch. */
    fun invalidateForDataClear() = synchronized(lock) {
        val wasActive = _state.value.active
        if (wasActive) detachActiveCaptureLocked()
        steps.clear()
        activeSession = 0L
        stopInProgressSession = 0L
        _state.value = if (wasActive) {
            RecordingState(message = "数据已清除，录制已取消")
        } else {
            RecordingState()
        }
    }

    fun clearNotice() = synchronized(lock) {
        if (!_state.value.active) _state.value = RecordingState()
    }

    private fun detachActiveCaptureLocked() {
        activeListener?.let { listener ->
            DroidCueAccessibilityService.instance?.eventListener?.let { if (it === listener) DroidCueAccessibilityService.instance?.eventListener = null }
        }
        activeListener = null
        timeoutJob?.cancel()
        timeoutJob = null
        RecorderForegroundService.stop(appContext)
    }

    private fun abort(message: String) = synchronized(lock) {
        val current = _state.value
        if (!current.active) return
        _state.value = current.copy(active = false, aborted = true, stepCount = steps.size, message = message)
        detachActiveCaptureLocked()
        steps.clear()
        activeSession = 0L
        stopInProgressSession = 0L
    }

    private fun onAccessibilityEvent(event: AccessibilityEvent, service: DroidCueAccessibilityService) {
        synchronized(lock) {
        if (activeSession == 0L) return
        val state = _state.value
        if (!state.active || state.aborted) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank()) return
        if (ProtectedApps.isHardProtected(pkg)) {
            abort("检测到微信（com.tencent.mm），硬保护名单已立即终止录制")
            return
        }
        if (ProtectedApps.isSensitive(pkg)) {
            if (!state.paused) {
                _state.value = state.copy(paused = true, message = "检测到敏感 App（${ProtectedApps.displayName(pkg)}），录制已暂停；离开后继续")
            }
            return
        }
        if (state.paused) {
            _state.value = state.copy(paused = false, message = null)
        }
        if (pkg == appContext.packageName || pkg == "android" || pkg == "com.android.systemui") return
        if (isIme(pkg)) return
        if (isLauncher(pkg)) {
            if (!baselineCaptured) baselineCaptured = true
            lastPackage = pkg
            return
        }

        var current = _state.value
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val sinceStart = System.currentTimeMillis() - current.startedAt
                if (!baselineCaptured && sinceStart < 1200) {
                    // The app restored immediately by moveTaskToBack is the baseline, not a launch step.
                    baselineCaptured = true
                    lastPackage = pkg
                } else if (!baselineCaptured || pkg != lastPackage) {
                    baselineCaptured = true
                    lastPackage = pkg
                    if (steps.none { it.type == "launch_app" && it.packageName == pkg }) {
                        steps += WorkflowStep(
                            type = "launch_app",
                            packageName = pkg,
                            label = "打开 ${ProtectedApps.displayName(pkg)}",
                            timeoutMs = 5000,
                        )
                        current = current.copy(stepCount = steps.size)
                        _state.value = current
                    }
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val node = event.source ?: return
                if (node.isPassword || isOtpNode(node) || hasSensitiveDescendant(node)) return
                val bounds = Rect().also { runCatching { node.getBoundsInScreen(it) } }
                val eventLabel = event.text.mapNotNull { it?.toString()?.trim() }.firstOrNull { it.isNotBlank() }
                val foldedLabel = foldNodeLabel(node) ?: eventLabel ?: service.labelForBounds(bounds)
                val selector = selectorOf(node, foldedLabel) ?: return
                val label = foldedLabel ?: nodeLabel(node)
                ensureLaunchStep(pkg)
                if (selector.bounds == null && selector.text == null && selector.resourceId == null && selector.contentDescription == null) return
                val clickableValue = if (node.isCheckable) !node.isChecked else null
                val step = if (clickableValue != null) {
                    WorkflowStep(
                        type = "set_toggle",
                        packageName = pkg,
                        target = selector,
                        value = clickableValue,
                        label = "切换「${label.take(24)}」为${if (clickableValue) "开启" else "关闭"}",
                        timeoutMs = 5000,
                    )
                } else {
                    WorkflowStep(
                        type = "tap",
                        packageName = pkg,
                        target = selector,
                        label = "点击「${label.take(24)}」",
                        timeoutMs = 5000,
                    )
                }
                steps += step
                lastStepAt = System.currentTimeMillis()
                _state.value = current.copy(stepCount = steps.size)

            }
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                val node = event.source ?: return
                if (node.isPassword || isOtpNode(node) || hasSensitiveDescendant(node)) return
                val bounds = Rect().also { runCatching { node.getBoundsInScreen(it) } }
                val foldedLabel = foldNodeLabel(node) ?: service.labelForBounds(bounds)
                val selector = selectorOf(node, foldedLabel) ?: return
                val lp = WorkflowStep(
                    type = "long_press",
                    packageName = pkg,
                    target = selector,
                    label = "长按「${(foldedLabel ?: nodeLabel(node)).take(24)}」",
                    timeoutMs = 5000,
                )
                steps += lp
                lastStepAt = System.currentTimeMillis()
                _state.value = current.copy(stepCount = steps.size)

            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val deltaY = runCatching { event.scrollDeltaY }.getOrDefault(0)
                val deltaX = runCatching { event.scrollDeltaX }.getOrDefault(0)
                if (deltaY == 0 && deltaX == 0) return
                val direction = if (deltaY > 0) "down" else "up"
                val last = steps.lastOrNull()
                if (last?.type == "scroll" && last.packageName == pkg && System.currentTimeMillis() - lastStepAt < 600) {
                    // Coalesce scroll bursts into one semantic step.
                } else {
                    ensureLaunchStep(pkg)
                    steps += WorkflowStep(
                        type = "scroll",
                        packageName = pkg,
                        direction = direction,
                        label = "向下滚动" .takeIf { direction == "down" } ?: "向上滚动",
                        timeoutMs = 5000,
                    )
                    _state.value = current.copy(stepCount = steps.size)
                }
                lastStepAt = System.currentTimeMillis()
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val node = event.source ?: return
                if (node.isPassword || isOtpNode(node) || hasSensitiveDescendant(node)) return
                if (node.isEditable.not() && node.className?.toString()?.contains("EditText") != true) return
                val text = event.text.joinToString("").ifBlank { node.text?.toString().orEmpty() }
                val selector = selectorOf(node, foldNodeLabel(node)) ?: return
                val last = steps.lastOrNull()
                val now = System.currentTimeMillis()
                val label = foldNodeLabel(node) ?: nodeLabel(node)
                if (last?.type == "type" && last.packageName == pkg && last.target == selector && now - lastStepAt < 2500) {
                    steps[steps.lastIndex] = last.copy(text = text, label = "在「${label.take(20)}」输入文本")
                } else {
                    ensureLaunchStep(pkg)
                    steps += WorkflowStep(
                        type = "type",
                        packageName = pkg,
                        target = selector,
                        text = text,
                        label = "在「${label.take(20)}」输入文本",
                        timeoutMs = 5000,
                    )
                    _state.value = current.copy(stepCount = steps.size)
                }
                lastStepAt = now
            }
            else -> Unit
        }
        }
    }

    /** Guarantee deterministic replay starts the target app before its first interaction. */
    private fun ensureLaunchStep(pkg: String) {
        val lastPkg = steps.lastOrNull { !it.packageName.isNullOrBlank() }?.packageName
        if (lastPkg == pkg) return
        steps += WorkflowStep(
            type = "launch_app",
            packageName = pkg,
            label = "打开 ${ProtectedApps.displayName(pkg)}",
            timeoutMs = 5000,
        )
    }

    private fun selectorOf(node: AccessibilityNodeInfo, foldedLabel: String? = null): Selector? {
        val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
        val bounds = if (rect.width() > 0 && rect.height() > 0) Selector.bounds(rect.left, rect.top, rect.right, rect.bottom) else null
        val ownText = node.text?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val ownDesc = node.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val selector = Selector(
            text = ownText ?: foldedLabel?.takeIf { it.isNotBlank() },
            resourceId = node.viewIdResourceName?.takeIf { it.isNotBlank() },
            contentDescription = ownDesc,
            bounds = bounds,
        )
        return selector.takeIf { !it.isEmpty }
    }

    /** For clickable containers (LinearLayout rows), fold a child label to keep selectors human-readable. */
    private fun foldNodeLabel(node: AccessibilityNodeInfo): String? {
        val own = node.text?.toString()?.trim().orEmpty().ifBlank { node.contentDescription?.toString()?.trim().orEmpty() }
        if (own.isNotBlank()) return own
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until minOf(count, 8)) {
            runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it to 1) }
        }
        while (queue.isNotEmpty()) {
            val (child, depth) = queue.removeFirst()
            if (runCatching { child.isPassword }.getOrDefault(false) || isOtpNode(child)) continue
            val t = child.text?.toString()?.trim().orEmpty()
            val d = child.contentDescription?.toString()?.trim().orEmpty()
            val value = t.ifBlank { d }
            if (value.isNotBlank() && value !in GENERIC_LABELS) return value
            if (depth < 2) {
                val c = runCatching { child.childCount }.getOrDefault(0)
                for (i in 0 until minOf(c, 4)) {
                    runCatching { child.getChild(i) }.getOrNull()?.let { queue.add(it to depth + 1) }
                }
            }
        }
        return null
    }

    private fun hasSensitiveDescendant(node: AccessibilityNodeInfo): Boolean {
        if (runCatching { node.isPassword }.getOrDefault(false) || isOtpNode(node)) return true
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until minOf(count, 8)) {
            runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it to 1) }
        }
        var visited = 0
        while (queue.isNotEmpty() && visited < 60) {
            visited++
            val (child, depth) = queue.removeFirst()
            if (runCatching { child.isPassword }.getOrDefault(false) || isOtpNode(child)) return true
            if (depth < 3) {
                val c = runCatching { child.childCount }.getOrDefault(0)
                for (i in 0 until minOf(c, 5)) {
                    runCatching { child.getChild(i) }.getOrNull()?.let { queue.add(it to depth + 1) }
                }
            }
        }
        return false
    }

    private fun isIme(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("inputmethod") || lower.endsWith(".ime") || lower.contains("keyboard")
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String =
        node.text?.toString()?.trim()?.takeIf { it.isNotBlank() }
            ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }
            ?: node.viewIdResourceName?.substringAfterLast('/').orEmpty().ifBlank { node.className?.toString()?.substringAfterLast('.') ?: "元素" }

    private fun isOtpNode(node: AccessibilityNodeInfo): Boolean {
        val hint = if (android.os.Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty() else ""
        val text = node.text?.toString().orEmpty()
        return hint.contains("验证码") || hint.contains("OTP", true) || hint.contains("verification", true) ||
            text.contains("验证码") || text.contains("OTP", true)
    }

    private fun isLauncher(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("launcher") || lower.contains(".home") || lower.contains("miui.home") ||
            lower.contains("oppo.launcher") || lower.contains("hihonor") || lower.contains("huawei.android.launcher") ||
            lower == "com.sec.android.app.launcher" || lower == "com.android.launcher3"
    }

    companion object {
        private val GENERIC_LABELS = setOf("LinearLayout", "FrameLayout", "RelativeLayout", "ConstraintLayout", "View", "ViewGroup")
    }
}
