package dev.droidcue.app.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.task.ActiveTaskState
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationPhraseAction
import dev.droidcue.app.task.ConfirmationPhraseRouter
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.voice.VoiceMode
import dev.droidcue.app.workflow.ActiveRunState
import kotlinx.coroutines.delay

@Composable
fun RunScreen(
    vm: AppViewModel,
    onOpenRecord: (String) -> Unit,
    onExit: () -> Unit,
    onSaveRepairDraft: (ActiveRunState) -> Unit = {},
    onSaveTaskRepairDraft: (ActiveTaskState) -> Unit = {},
) {
    val container = vm.container
    val dataEpoch = vm.dataEpoch.collectAsStateWithLifecycle().value
    // M16-02: RunScreen filters old-generation runner/task state so cleared terminal runs are
    // neither displayed nor actionable on the new generation.
    val task = container.taskEngine.current.collectAsStateWithLifecycle().value
        ?.takeIf { it.dataEpoch == dataEpoch }
    val run = container.workflowRunner.current.collectAsStateWithLifecycle().value
        ?.takeIf { it.dataEpoch == dataEpoch }

    val showRun = when {
        run?.isActive == true -> true
        task?.isActive == true -> false
        run == null -> false
        task == null -> true
        else -> (run.finishedAt ?: run.startedAt) >= (task.finishedAt ?: task.createdAt)
    }
    val active = if (showRun) run?.isActive == true else task?.isActive == true

    if (task == null && run == null) {
        LaunchedEffect(Unit) { onExit() }
        return
    }
    // If the other engine has an active task, show that one instead.
    if (!showRun && run?.isActive == true) {
        LaunchedEffect(Unit) { Unit }
    }

    val stopSingleOwner: (String) -> Unit = { source ->
        // M19-02: freeze ONE execution owner (task id or runner id) at entry; empty target does
        // nothing instead of issuing a second targetless cancellation that could hit successor B.
        val taskOwner = container.taskEngine.current.value?.takeIf { it.isActive }?.id
        val owner = taskOwner ?: container.workflowRunner.current.value?.takeIf { it.isActive }?.id
        if (owner != null) {
            if (taskOwner != null) {
                container.taskEngine.cancelLocalTaskById(taskOwner, source)
            } else {
                container.workflowRunner.cancel(source, expectedRunId = owner)
            }
        }
    }
    BackHandler {
        if (active) {
            stopSingleOwner("app_stop")
        } else {
            container.taskEngine.dismissCurrent()
            container.workflowRunner.dismissCurrent()
            onExit()
        }
    }

    val pill = when {
        showRun && run != null -> statusDisplay(run.status)
        task != null && task.isActive && task.paused -> "已暂停" to PillTone.WARN
        task != null -> statusDisplay(task.status)
        else -> "运行中" to PillTone.CUE
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DroidCueColors.surface)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                if (showRun) "自动化执行" else "任务运行",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = DroidCueColors.inkSoft,
            )
            Pill(pill.first, pill.second)
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            if (showRun && run != null) {
                RunContent(
                    title = run.workflowName,
                    subtitle = "${if (run.triggerType == "schedule") "定时触发" else "手动"} · ${run.progress}",
                    status = run.status,
                    progress = run.progress,
                    steps = run.steps,
                    error = run.error,
                    errorCode = run.errorCode,
                    cancelReason = run.cancelReason,
                    reflectionSummary = run.resultSummary,
                    active = run.isActive,
                    outer = if (run.triggerType == "manual_repeat") "第 ${run.outerIteration}/${run.outerTotal ?: "?"} 轮" else null,
                    showSaveRepairDraft = !run.isActive &&
                        dev.droidcue.app.workflow.WorkflowVersionPolicy.canOfferRepairDraft(
                            run.workflowId, run.workflowVersion, run.steps,
                        ),
                    onSaveRepairDraft = { onSaveRepairDraft(run) },
                )
            } else if (task != null) {
                RunContent(
                    title = task.instruction,
                    subtitle = "来源：${TaskSource.labelFor(task.source.wire, task.clientName)} · 本次操作保存为 1 条记录",
                    status = task.status,
                    progress = task.progress,
                    steps = task.steps,
                    error = task.error,
                    errorCode = task.errorCode,
                    cancelReason = task.cancelReason,
                    reflectionSummary = task.resultSummary,
                    active = task.isActive,
                    paused = task.isActive && task.paused,
                    outer = null,
                    pendingUserMessage = task.pendingUserMessage,
                    showSaveRepairDraft = !task.isActive &&
                        dev.droidcue.app.workflow.WorkflowVersionPolicy.canOfferRepairDraft(
                            task.workflowId, task.workflowVersion, task.steps,
                        ),
                    onSaveRepairDraft = { onSaveTaskRepairDraft(task) },
                )
            }
            Spacer(Modifier.height(20.dp))
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(DroidCueColors.card)
                .border(1.dp, DroidCueColors.line, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp),
        ) {
            if (active) {
                DangerButton(
                    text = "终止操作",
                    onClick = { stopSingleOwner("app_stop") },
                    modifier = Modifier.fillMaxWidth(),
                    filled = true,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "通知栏可直接终止 · 返回 DroidCue 自动终止 · 已发出的单次手势可能完成",
                    modifier = Modifier.fillMaxWidth(),
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = DroidCueColors.muted,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                Text(
                    "截图仅存在于内存 · 声音与原始音频不保存",
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    fontSize = 11.sp,
                    color = DroidCueColors.muted,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            } else {
                val recordId = if (showRun) run?.id else task?.id
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    SecondaryButton(
                        text = "返回首页",
                        onClick = {
                            container.taskEngine.dismissCurrent()
                            container.workflowRunner.dismissCurrent()
                            onExit()
                        },
                        modifier = Modifier.weight(1f),
                    )
                    PrimaryButton(
                        text = "查看记录",
                        onClick = {
                            if (recordId != null) onOpenRecord(recordId)
                            container.taskEngine.dismissCurrent()
                            container.workflowRunner.dismissCurrent()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun RunContent(
    title: String,
    subtitle: String,
    status: TaskStatus,
    progress: String,
    steps: List<TaskStepData>,
    error: String?,
    errorCode: String?,
    cancelReason: String?,
    reflectionSummary: String?,
    active: Boolean,
    outer: String?,
    paused: Boolean = false,
    pendingUserMessage: String? = null,
    showSaveRepairDraft: Boolean = false,
    onSaveRepairDraft: (() -> Unit)? = null,
) {
    Text(
        title,
        fontFamily = SerifFamily,
        fontSize = 25.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.SemiBold,
        color = DroidCueColors.ink,
    )
    Spacer(Modifier.height(6.dp))
    Text(subtitle, fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.muted)
    if (outer != null) {
        Spacer(Modifier.height(6.dp))
        Pill(outer, PillTone.INK)
    }
    Spacer(Modifier.height(16.dp))

    if (active) {
        SectionCard {
            val transition = rememberInfiniteTransition(label = "running")
            val alpha by transition.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(animation = tween(900), repeatMode = RepeatMode.Reverse),
                label = "pulse",
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Box(
                    Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(DroidCueColors.cue.copy(alpha = alpha))
                )
                Text(
                    if (paused) "已暂停" else "正在执行",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (paused) DroidCueColors.amber else DroidCueColors.cueStrong,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(progress.ifBlank { "准备执行" }, fontSize = 15.sp, lineHeight = 22.sp, color = DroidCueColors.ink)
        }
        Spacer(Modifier.height(16.dp))
    } else {
        val (label, tone) = statusDisplay(status)
        val resultTitle = when (status) {
            TaskStatus.SUCCEEDED -> "已完成并回读验证"
            TaskStatus.DONE_UNVERIFIED -> "已执行"
            TaskStatus.NEEDS_USER -> "需要你处理"
            TaskStatus.FAILED -> "执行失败"
            TaskStatus.CANCELLED -> "已终止"
            else -> label
        }
        val resultBody = when (status) {
            TaskStatus.CANCELLED -> reflectionSummary?.takeIf { it.isNotBlank() }
                ?: cancelReason?.let { TaskEngine.cancelReasonLabel(it) }
                ?: "已终止"
            TaskStatus.NEEDS_USER -> pendingUserMessage ?: reflectionSummary ?: "请回到手机处理"
            TaskStatus.FAILED -> buildString {
                append(error ?: "执行失败")
                if (!errorCode.isNullOrBlank()) append("\n错误码：$errorCode")
            }
            else -> reflectionSummary ?: "任务已结束"
        }
        NoticeCard(
            text = resultBody,
            tone = when (status) {
                TaskStatus.SUCCEEDED, TaskStatus.DONE_UNVERIFIED -> PillTone.SUCCESS
                TaskStatus.FAILED -> PillTone.DANGER
                TaskStatus.NEEDS_USER -> PillTone.WARN
                else -> PillTone.NEUTRAL
            },
            title = resultTitle,
        )
        Spacer(Modifier.height(16.dp))
    }

    if (showSaveRepairDraft && onSaveRepairDraft != null) {
        SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(13.dp)) {
            PrimaryButton(
                "将修复另存为草稿",
                onClick = onSaveRepairDraft,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "基于原流程确定性步骤，把失败步骤替换为本次 AI 修复动作生成新草案（不覆盖原流程、不自动启用、不授予风险权限）。",
                fontSize = 11.sp,
                lineHeight = 17.sp,
                color = DroidCueColors.muted,
            )
        }
        Spacer(Modifier.height(16.dp))
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("实际操作记录", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
        Text("${steps.size} 步", fontFamily = MonoFamily, fontSize = 11.sp, color = DroidCueColors.muted)
    }
    Spacer(Modifier.height(8.dp))
    if (steps.isEmpty()) {
        SectionCard {
            Text(
                if (active) "还没有已完成的动作；当前进展显示在上方。" else "本次操作没有记录到动作步骤。",
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = DroidCueColors.muted,
            )
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            steps.forEach { step -> TraceStepCard(step) }
        }
    }
}

@Composable
fun TraceStepCard(step: TaskStepData, modifier: Modifier = Modifier) {
    val isRepeatChild = step.iterationPath?.contains(".repeat[") == true
    val (resultLabel, resultTone) = when (step.result) {
        "success" -> "已校验" to PillTone.SUCCESS
        "failed" -> "失败" to PillTone.DANGER
        "denied" -> "未批准" to PillTone.WARN
        "skipped" -> "已跳过" to PillTone.NEUTRAL
        else -> step.result to PillTone.NEUTRAL
    }
    val actorLabel = when (step.actor) {
        "fast" -> "快速"
        "workflow" -> "流程"
        "ai_repair" -> "AI 修复"
        "ai" -> "AI"
        "user" -> "你"
        "record" -> "录制"
        else -> "其他"
    }
    SectionCard(
        modifier = modifier,
        background = if (isRepeatChild) DroidCueColors.paper.copy(alpha = 0.65f) else DroidCueColors.card,
        border = if (step.actor == "ai_repair") DroidCueColors.cue else DroidCueColors.line,
        padding = androidx.compose.foundation.layout.PaddingValues(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!step.iterationPath.isNullOrBlank()) {
                Text(
                    step.iterationPath,
                    fontFamily = MonoFamily,
                    fontSize = 10.sp,
                    color = DroidCueColors.muted,
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(DroidCueColors.paper)
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
            Text(
                step.actionSummary.ifBlank { step.actionJson.take(40) },
                modifier = Modifier.weight(1f),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = DroidCueColors.ink,
                maxLines = 2,
            )
            Pill(resultLabel, resultTone)
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill(actorLabel, if (step.actor == "ai_repair") PillTone.CUE else PillTone.NEUTRAL)
            if (step.elapsedMs > 0) {
                Text(formatDuration(step.elapsedMs), fontFamily = MonoFamily, fontSize = 10.sp, color = DroidCueColors.muted)
            }
        }
        if (step.targetSummary.isNotBlank()) {
            Spacer(Modifier.height(5.dp))
            Text("目标：${step.targetSummary}", fontSize = 11.sp, lineHeight = 16.sp, color = DroidCueColors.muted, maxLines = 2)
        }
        if (step.precheck.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text("前置：${step.precheck}", fontSize = 11.sp, lineHeight = 16.sp, color = DroidCueColors.muted, maxLines = 2)
        }
        if (step.postcheck.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text("后置：${step.postcheck}", fontSize = 11.sp, lineHeight = 16.sp, color = DroidCueColors.muted, maxLines = 2)
        }
        if (!step.error.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(step.error, fontSize = 11.sp, lineHeight = 16.sp, color = DroidCueColors.danger)
        }
    }
}

@Composable
fun ConfirmationDialog(vm: AppViewModel) {
    val container = vm.container
    val manager = container.confirmationManager
    val voiceManager = container.voiceManager
    val pending = manager.pending.collectAsStateWithLifecycle().value
    // The full dialog (action/target/risk/buttons) stays available even while the compact overlay
    // bar is visible, so the 详情 button / notification can always show the complete request.
    if (pending == null) return
    val realtimeActive = container.realtimeSessionManager.state.collectAsStateWithLifecycle().value.isActive
    val voice = voiceManager.state.collectAsStateWithLifecycle().value
    var remainingMs by remember(pending) {
        mutableStateOf(manager.remainingMs() ?: pending.timeoutMs)
    }
    var confirmText by remember(pending) { mutableStateOf("") }
    var confirmError by remember(pending) { mutableStateOf<String?>(null) }
    val submitConfirmText: () -> Unit = {
        when (ConfirmationPhraseRouter.match(confirmText)) {
            ConfirmationPhraseAction.APPROVE -> {
                confirmError = null
                if (!manager.approve(
                        ConfirmationChannel.PHONE_DIALOG,
                        pending.instanceId,
                        pending.requestId,
                        pending.sessionId,
                    )
                ) confirmError = "确认已变化或已结束"
            }
            ConfirmationPhraseAction.DENY -> {
                confirmError = null
                if (!manager.deny(
                        ConfirmationChannel.PHONE_DIALOG,
                        pending.instanceId,
                        pending.requestId,
                        pending.sessionId,
                    )
                ) confirmError = "确认已变化或已结束"
            }
            null -> confirmError = "请输入「允许」或「拒绝」"
        }
    }
    LaunchedEffect(pending) {
        voiceManager.clearConfirmationMessage()
        while (true) {
            // M27: countdown uses the manager's actual remaining time (single monotonic deadline),
            // so opening details late never restarts the 60s display.
            val remaining = manager.remainingMs()
            if (remaining == null) {
                remainingMs = 0
                break
            }
            remainingMs = remaining
            if (remaining <= 0) break
            delay(100)
        }
    }
    DisposableEffect(pending) {
        onDispose {
            if (voiceManager.state.value.mode == VoiceMode.CONFIRM) voiceManager.stopConfirmationVoice()
        }
    }
    Dialog(
        onDismissRequest = { },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            // M24: secure the confirmation dialog via Compose's platform-supported policy instead
            // of relying only on a manual window flag lookup.
            securePolicy = SecureFlagPolicy.SecureOn,
        ),
    ) {
        PinDialogWindowFullscreen()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xAA101C1E)),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                    .background(DroidCueColors.card)
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 22.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Pill("需要你确认", PillTone.CUE)
                    Text(
                        "${(remainingMs + 999) / 1000}s 后自动拒绝",
                        fontFamily = MonoFamily,
                        fontSize = 12.sp,
                        color = DroidCueColors.muted,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    pending.title,
                    fontFamily = SerifFamily,
                    fontSize = 24.sp,
                    lineHeight = 30.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DroidCueColors.ink,
                )
                Spacer(Modifier.height(14.dp))
                SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                    InfoLine("目标 App", pending.targetApp)
                    Spacer(Modifier.height(8.dp))
                    InfoLine("动作", pending.action)
                    Spacer(Modifier.height(8.dp))
                    InfoLine("对象", pending.objectText)
                    Spacer(Modifier.height(8.dp))
                    InfoLine("风险类型", pending.riskLabel)
                }
                Spacer(Modifier.height(12.dp))
                NoticeCard(
                    text = pending.riskNote,
                    tone = PillTone.WARN,
                )
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(
                    progress = { (remainingMs.toFloat() / pending.timeoutMs.coerceAtLeast(1)).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(999.dp)),
                    color = DroidCueColors.cue,
                    trackColor = DroidCueColors.line,
                )
                Spacer(Modifier.height(12.dp))
                DcTextField(
                    value = confirmText,
                    onValueChange = {
                        confirmText = it
                        confirmError = null
                    },
                    placeholder = "输入「允许」或「拒绝」",
                    imeAction = ImeAction.Done,
                    onImeAction = submitConfirmText,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (confirmError != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(confirmError ?: "", fontSize = 12.sp, color = DroidCueColors.danger)
                }
                val confirmListening = voice.mode == VoiceMode.CONFIRM && voice.confirmationListening
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    // Gemini Live owns the microphone; hide the phone voice-confirm entry while it
                    // is active and rely on the overlay/button confirmation instead.
                    if (!realtimeActive) {
                        SecondaryButton(
                            text = when {
                                voice.mode == VoiceMode.LIVE -> "实时指令中可直接说"
                                confirmListening -> "停止语音确认"
                                else -> "语音确认"
                            },
                            enabled = voice.mode != VoiceMode.LIVE,
                            onClick = {
                                confirmError = null
                                if (confirmListening) {
                                    voiceManager.stopConfirmationVoice()
                                } else {
                                    if (!voiceManager.startConfirmationVoice()) {
                                        val hint = voiceManager.state.value.confirmationMessage
                                        if (!hint.isNullOrBlank()) confirmError = hint
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    SecondaryButton(
                        text = "提交文字",
                        onClick = submitConfirmText,
                        modifier = Modifier.weight(1f),
                    )
                }
                val voiceHint = when {
                    realtimeActive ->
                        "Gemini 实时会话正在使用麦克风，无法语音确认；请用悬浮窗按钮或本弹窗按钮确认"
                    voice.mode == VoiceMode.CONFIRM && voice.confirmationListening ->
                        voice.confirmationPartial.ifBlank { "正在聆听…请说「允许」或「拒绝」" }
                    voice.mode == VoiceMode.CONFIRM -> voice.confirmationPartial
                    voice.mode == VoiceMode.LIVE -> "实时指令正在聆听：直接说「允许」或「拒绝」即可确认"
                    !voice.confirmationMessage.isNullOrBlank() -> voice.confirmationMessage
                    else -> null
                }
                if (!voiceHint.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(voiceHint ?: "", fontSize = 12.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    SecondaryButton(
                        text = "拒绝",
                        onClick = {
                            manager.deny(
                                ConfirmationChannel.PHONE_DIALOG,
                                pending.instanceId,
                                pending.requestId,
                                pending.sessionId,
                            )
                        },
                        modifier = Modifier.weight(1f),
                        textColor = DroidCueColors.danger,
                        borderColor = DroidCueColors.danger.copy(alpha = 0.5f),
                    )
                    PrimaryButton(
                        text = if (pending.riskLabel == "发送") "允许并发送" else "允许并继续",
                        onClick = {
                            manager.approve(
                                ConfirmationChannel.PHONE_DIALOG,
                                pending.instanceId,
                                pending.requestId,
                                pending.sessionId,
                            )
                        },
                        modifier = Modifier.weight(1.3f),
                    )
                }
                Spacer(Modifier.height(6.dp))
                TextAction(
                    text = "交给我自己操作",
                    onClick = {
                        manager.takeOver(
                            ConfirmationChannel.PHONE_DIALOG,
                            pending.instanceId,
                            pending.requestId,
                            pending.sessionId,
                        )
                    },
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                Text(
                    if (realtimeActive) {
                        "Gemini 实时会话期间不提供语音确认：请在悬浮窗或本弹窗按钮确认；确认只在本弹窗有效，MCP 不能代确认。请点悬浮窗/通知栏的「结束」或运行页停止按钮结束 Live 会话（Live 语音主要发送给远程模型，不保证本地语音停止词生效）"
                    } else {
                        "也可以直接说或输入「允许」/「拒绝」确认；确认只在本弹窗或你正在使用的实时指令中有效，MCP 不能代确认。说「终止操作」或点通知栏「终止操作」仍可立即停止"
                    },
                    modifier = Modifier.fillMaxWidth(),
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = DroidCueColors.muted,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(label, fontSize = 12.sp, color = DroidCueColors.muted, modifier = Modifier.width(68.dp))
        Text(value, fontSize = 13.sp, lineHeight = 19.sp, color = DroidCueColors.ink, modifier = Modifier.weight(1f))
    }
}
