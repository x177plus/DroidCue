package dev.droidcue.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.service.RecorderForegroundService
import dev.droidcue.app.workflow.AiRepairDraftBuilder
import androidx.compose.material3.Surface
import kotlinx.coroutines.delay

@Composable
fun AppRoot(vm: AppViewModel) {
    val container = vm.container
    val context = LocalContext.current
    val dataEpoch = vm.dataEpoch.collectAsStateWithLifecycle().value
    // M16-02/M16-03: never consume task/runner state from an old cleared generation.
    val task = container.taskEngine.current.collectAsStateWithLifecycle().value
        ?.takeIf { it.dataEpoch == dataEpoch }
    val run = container.workflowRunner.current.collectAsStateWithLifecycle().value
        ?.takeIf { it.dataEpoch == dataEpoch }
    val showRunFlag = vm.showRun.collectAsStateWithLifecycle().value
    val navRequest = vm.navRequest.collectAsStateWithLifecycle().value
    val recorderState = container.workflowRecorder.state.collectAsStateWithLifecycle().value
    val toast = vm.toast.collectAsStateWithLifecycle().value

    var tab by rememberSaveable { mutableStateOf("home") }
    var showLive by rememberSaveable { mutableStateOf(false) }
    var showRealtime by rememberSaveable { mutableStateOf(false) }
    var liveEpoch by rememberSaveable { mutableStateOf(dataEpoch) }
    var realtimeEpoch by rememberSaveable { mutableStateOf(dataEpoch) }
    var highlightRecordId by remember { mutableStateOf<String?>(null) }
    var pendingWorkflowId by remember { mutableStateOf<String?>(null) }
    var editorOverlay by remember { mutableStateOf(WorkflowEditorOverlayState()) }
    var observedDataEpoch by remember { mutableStateOf(dataEpoch) }

    // --- Permission helpers -------------------------------------------------
    // Some OEMs backport the runtime POST_NOTIFICATIONS permission to Android 12; detect it safely.
    val notificationRuntime = remember {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ||
            runCatching { context.packageManager.getPermissionInfo("android.permission.POST_NOTIFICATIONS", 0) }.isSuccess
    }
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingMicAction
        pendingMicAction = null
        if (granted && action != null) {
            action()
        } else if (!granted) {
            vm.showToast("未授予麦克风权限；单轮听写与实时指令不可用，可改用文字任务")
        }
    }
    val ensureMic: (() -> Unit) -> Unit = { action ->
        if (container.voiceManager.hasMicPermission()) action()
        else {
            pendingMicAction = action
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    var pendingNotificationAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingNotificationAction
        pendingNotificationAction = null
        if (granted) {
            action?.invoke()
        } else {
            vm.showToast("未授予通知权限；后台任务将无法显示进度和「终止操作」")
            if (action != null && !notificationRuntime) action()
        }
    }
    val ensureNotification: (() -> Unit) -> Unit = { action ->
        if (NotificationManagerCompat.from(context).areNotificationsEnabled() || !notificationRuntime) {
            action()
        } else {
            pendingNotificationAction = action
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Ask once per process for notification permission when the platform/OEM requires it.
    var askedNotification by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!askedNotification && notificationRuntime &&
            !NotificationManagerCompat.from(context).areNotificationsEnabled()
        ) {
            askedNotification = true
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // --- Navigation effects --------------------------------------------
    LaunchedEffect(navRequest) {
        when (navRequest) {
            "live" -> {
                if (container.voiceManager.state.value.mode == dev.droidcue.app.voice.VoiceMode.LIVE) {
                    showLive = true
                    liveEpoch = dataEpoch
                } else {
                    vm.showToast("实时指令没有在运行")
                }
                vm.consumeNavRequest()
            }
            "draft" -> {
                val draftId = container.workflowRecorder.state.value.draftId
                if (draftId != null) {
                    tab = "automation"
                    pendingWorkflowId = draftId
                    container.workflowRecorder.clearNotice()
                }
                vm.consumeNavRequest()
            }
        }
    }
    LaunchedEffect(recorderState.draftId) {
        val draftId = recorderState.draftId
        if (draftId != null && !recorderState.active) {
            tab = "automation"
            pendingWorkflowId = draftId
            vm.showToast(recorderState.message ?: "已生成录制草案，请审阅")
            container.workflowRecorder.clearNotice()
            vm.refreshLists()
        }
    }
    LaunchedEffect(showRunFlag, task, run) {
        if (showRunFlag && task == null && run == null) vm.closeRun()
    }
    // H14-03 residual: a clear-all-data generation change closes every overlay/editor/navigation
    // target that carried old-generation data; the new generation renders only new snapshots.
    LaunchedEffect(dataEpoch) {
        if (dataEpoch != observedDataEpoch) {
            observedDataEpoch = dataEpoch
            editorOverlay = WorkflowEditorOverlayState()
            pendingWorkflowId = null
            highlightRecordId = null
            showLive = false
            showRealtime = false
            vm.closeRun()
            vm.refreshLists()
        }
    }

    val settingsState = container.settingsStore.state.collectAsStateWithLifecycle().value
    var showOnboarding by rememberSaveable { mutableStateOf(!settingsState.onboardingSeen) }

    val showRecording = recorderState.active
    // Real-time / web / MCP tasks are driven away from DroidCue UI; auto-opening the full-screen
    // run page would cover DroidCue itself when the task is operating DroidCue. Only in-app tasks
    // auto-open RunScreen; background tasks rely on the compact overlay + notification.
    val autoShowTaskRun = task?.isActive == true && task.source == TaskSource.APP
    val showLiveEffective = showLive && liveEpoch == dataEpoch
    val showRealtimeEffective = showRealtime && realtimeEpoch == dataEpoch
    val editorWorkflow = editorOverlay.visibleWorkflow(dataEpoch)
    val showRun = (showRunFlag || autoShowTaskRun || run?.isActive == true) && (task != null || run != null) && !showLiveEffective && !showRealtimeEffective && !showRecording
    val showEditor = editorWorkflow != null && !showRun && !showLiveEffective && !showRealtimeEffective && !showRecording

    Box(Modifier.fillMaxSize()) {
        when {
            showRecording -> RecordingOverlay(vm, onDone = { })
            showEditor -> {
                val wf = editorWorkflow!!
                key(editorOverlay.epoch, wf.id, wf.version) {
                    WorkflowEditorScreen(
                        vm = vm,
                        workflow = wf,
                        workflowEpoch = editorOverlay.epoch,
                        currentDataEpoch = dataEpoch,
                        onBack = {
                            val returnId = wf.id
                            val returnToDetail = tab == "automation" && editorOverlay.epoch == dataEpoch
                            editorOverlay = editorOverlay.close()
                            if (returnToDetail) pendingWorkflowId = returnId
                        },
                        onSaved = { saved ->
                            editorOverlay = editorOverlay.close()
                            pendingWorkflowId = saved.id
                            tab = "automation"
                        },
                    )
                }
            }
            showRealtimeEffective -> RealtimeLiveScreen(
                vm = vm,
                onExit = { showRealtime = false },
                onRestart = {
                    if (!container.realtimeSessionManager.start()) {
                        vm.showToast(container.realtimeSessionManager.state.value.error ?: "无法开启实时会话")
                    }
                },
            )
            showLiveEffective -> LiveVoiceScreen(
                vm = vm,
                onOpenRecord = { id ->
                    highlightRecordId = id
                    showLive = false
                    tab = "history"
                },
                onExit = { showLive = false },
            )
            showRun -> RunScreen(
                vm = vm,
                onOpenRecord = { id ->
                    highlightRecordId = id
                    tab = "history"
                    vm.closeRun()
                },
                onExit = { vm.closeRun() },
                onSaveRepairDraft = { finished ->
                    val frozenEpoch = finished.dataEpoch
                    if (container.taskEngine.currentDataEpoch() != frozenEpoch) {
                        vm.showToast("数据已清除或快照已过期，修复草稿未保存")
                    } else {
                        val builtRead = runCatching {
                            container.taskEngine.withDataEpoch(frozenEpoch) {
                                val original = dev.droidcue.app.workflow.WorkflowVersionPolicy.resolveBoundVersion(
                                    finished.workflowId, finished.workflowVersion,
                                ) { id, version ->
                                    when (val read = container.db.readWorkflowVersion(id, version)) {
                                        is dev.droidcue.app.data.WorkflowReadResult.Found -> read.workflow
                                        else -> null
                                    }
                                }
                                original?.let { orig ->
                                    val list = container.db.readWorkflowList()
                                    if (list.error != null) throw list.error
                                    if (list.corruptedIds.isNotEmpty()) throw IllegalStateException("流程存储包含损坏数据")
                                    AiRepairDraftBuilder.build(
                                        original = orig,
                                        steps = finished.steps,
                                        existing = list.workflows,
                                    )
                                }
                            }
                        }
                        val builtFailure = builtRead.exceptionOrNull()
                        val built = builtRead.getOrNull()
                        if (builtFailure != null) {
                            vm.showToast("读取流程数据失败：${builtFailure.message ?: builtFailure.javaClass.simpleName}")
                        } else if (built == null) {
                            vm.showToast("数据已清除或快照已过期，修复草稿未保存")
                        } else if (!built.ok) {
                            vm.showToast(built.error ?: "无法从记录重建 AI 修复步骤")
                        } else {
                            val draft = built.workflow!!
                            val outcome = WorkflowUiActions.saveWorkflow(
                                barrier = container.taskEngine,
                                db = container.db,
                                scheduler = container.scheduler,
                                workflow = draft,
                                epoch = frozenEpoch,
                                schedule = false,
                            )
                            vm.refreshLists()
                            if (!outcome.saved) {
                                vm.showToast(outcome.error ?: "数据已清除或快照已过期，修复草稿未保存")
                            } else {
                                vm.closeRun()
                                editorOverlay = WorkflowEditorOverlayState().open(draft, frozenEpoch)
                                tab = "automation"
                                vm.showToast("已生成 AI 修复草稿，请审阅后保存")
                            }
                        }
                    }
                },
                onSaveTaskRepairDraft = { finished ->
                    val frozenEpoch = finished.dataEpoch
                    if (container.taskEngine.currentDataEpoch() != frozenEpoch) {
                        vm.showToast("数据已清除或快照已过期，修复草稿未保存")
                    } else {
                        val builtRead = runCatching {
                            container.taskEngine.withDataEpoch(frozenEpoch) {
                                val original = dev.droidcue.app.workflow.WorkflowVersionPolicy.resolveBoundVersion(
                                    finished.workflowId, finished.workflowVersion,
                                ) { id, version ->
                                    when (val read = container.db.readWorkflowVersion(id, version)) {
                                        is dev.droidcue.app.data.WorkflowReadResult.Found -> read.workflow
                                        else -> null
                                    }
                                }
                                original?.let { orig ->
                                    val list = container.db.readWorkflowList()
                                    if (list.error != null) throw list.error
                                    if (list.corruptedIds.isNotEmpty()) throw IllegalStateException("流程存储包含损坏数据")
                                    AiRepairDraftBuilder.build(
                                        original = orig,
                                        steps = finished.steps,
                                        existing = list.workflows,
                                    )
                                }
                            }
                        }
                        val builtFailure = builtRead.exceptionOrNull()
                        val built = builtRead.getOrNull()
                        if (builtFailure != null) {
                            vm.showToast("读取流程数据失败：${builtFailure.message ?: builtFailure.javaClass.simpleName}")
                        } else if (built == null) {
                            vm.showToast("数据已清除或快照已过期，修复草稿未保存")
                        } else if (!built.ok) {
                            vm.showToast(built.error ?: "无法从记录重建 AI 修复步骤")
                        } else {
                            val draft = built.workflow!!
                            val outcome = WorkflowUiActions.saveWorkflow(
                                barrier = container.taskEngine,
                                db = container.db,
                                scheduler = container.scheduler,
                                workflow = draft,
                                epoch = frozenEpoch,
                                schedule = false,
                            )
                            vm.refreshLists()
                            if (!outcome.saved) {
                                vm.showToast(outcome.error ?: "数据已清除或快照已过期，修复草稿未保存")
                            } else {
                                vm.closeRun()
                                editorOverlay = WorkflowEditorOverlayState().open(draft, frozenEpoch)
                                tab = "automation"
                                vm.showToast("已生成 AI 修复草稿，请审阅后保存")
                            }
                        }
                    }
                },
            )
            else -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(DroidCueColors.surface),
            ) {
                Box(Modifier.weight(1f)) {
                    when (tab) {
                        "automation" -> key(dataEpoch) {
                            AutomationScreen(
                                vm = vm,
                                openWorkflowId = pendingWorkflowId,
                                onWorkflowOpened = { pendingWorkflowId = null },
                                onEditWorkflow = { wf, epoch ->
                                    if (epoch == dataEpoch) {
                                        editorOverlay = WorkflowEditorOverlayState().open(wf, epoch)
                                    }
                                },
                            )
                        }
                        "history" -> key(dataEpoch) {
                            HistoryScreen(
                                vm = vm,
                                highlightRecordId = highlightRecordId,
                                onClearHighlight = { highlightRecordId = null },
                                onEditWorkflow = { wf, epoch ->
                                    if (epoch == dataEpoch) {
                                        editorOverlay = WorkflowEditorOverlayState().open(wf, epoch)
                                    }
                                },
                            )
                        }
                        "settings" -> SettingsScreen(
                            vm = vm,
                            ensureMic = ensureMic,
                            ensureNotification = ensureNotification,
                        )
                        else -> key(dataEpoch) {
                            HomeScreen(
                                vm = vm,
                                onStartRun = { vm.openRun() },
                                onOpenLive = {
                                    showLive = true
                                    liveEpoch = dataEpoch
                                },
                                onOpenRealtime = {
                                    val settings = container.settingsStore.state.value
                                    if (!settings.realtimeEnabled) {
                                        vm.showToast("请先在「设置 → 实时会话（Live）」开启并保存 Gemini API Key")
                                        tab = "settings"
                                    } else {
                                        ensureMic {
                                            ensureNotification {
                                                if (container.realtimeSessionManager.start()) {
                                                    showRealtime = true
                                                    realtimeEpoch = dataEpoch
                                                } else {
                                                    vm.showToast(container.realtimeSessionManager.state.value.error ?: "无法开启实时会话")
                                                }
                                            }
                                        }
                                    }
                                },
                                onOpenSettings = { tab = "settings" },
                                ensureMic = ensureMic,
                                ensureNotification = ensureNotification,
                            )
                        }
                    }
                }
                BottomNav(selected = tab, onSelect = { tab = it })
            }
        }

        // Toast overlay
        AnimatedVisibility(
            visible = toast != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = if (showRecording || showEditor || showRun || showLiveEffective || showRealtimeEffective) 24.dp else 82.dp),
        ) {
            val message = toast
            if (message != null) {
                LaunchedEffect(message.id) {
                    delay(2400)
                    vm.dismissToast(message.id)
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(13.dp))
                        .background(DroidCueColors.ink)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(message.text, color = DroidCueColors.white, fontSize = 13.sp, lineHeight = 19.sp, textAlign = TextAlign.Center)
                }
            }
        }

        // First-run explanation (FR-A5 / FR-S10). Rendered as an in-window overlay instead of a
        // separate Dialog window so system bars, cutouts, and OEM dialog offsets can never push
        // half of the sheet off-screen.
        if (showOnboarding) {
            val dismissOnboarding: () -> Unit = {
                showOnboarding = false
                container.settingsStore.update { it.copy(onboardingSeen = true) }
                Unit
            }
            OnboardingOverlay(
                onOpenSelfCheck = {
                    dismissOnboarding()
                    tab = "settings"
                },
                onDismiss = dismissOnboarding,
            )
        }
    }

    // Confirmation is global: it must be reachable on any screen and can never be approved by voice/MCP.
    ConfirmationDialog(vm)
}

@Composable
private fun OnboardingOverlay(
    onOpenSelfCheck: () -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x99101C1E))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
        )
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            val maxSheetHeight = maxHeight * 0.92f
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                    .background(DroidCueColors.card)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 20.dp, top = 16.dp),
                ) {
                    Box(
                        Modifier
                            .align(Alignment.CenterHorizontally)
                            .padding(bottom = 12.dp)
                            .size(width = 42.dp, height = 4.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(DroidCueColors.lineStrong)
                    )
                    Text("使用前先了解", fontSize = 12.sp, color = DroidCueColors.muted, fontWeight = FontWeight.SemiBold, letterSpacing = 0.4.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "DroidCue 怎么工作",
                        fontFamily = SerifFamily,
                        fontSize = 23.sp,
                        lineHeight = 29.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = DroidCueColors.ink,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
                ) {
                    NoticeCard(
                        text = "DroidCue 通过 Android 无障碍服务读取当前界面并执行点击、滑动、输入；需要你手动开启无障碍、悬浮窗、通知（实时指令还需麦克风）。不 Root、不 Hook、不绕过系统锁屏安全机制。",
                        tone = PillTone.NEUTRAL,
                    )
                    Spacer(Modifier.height(10.dp))
                    NoticeCard(
                        text = "屏幕树与任务过程中的截图会发送给你在设置中配置的模型供应商；截图仅在内存中使用，不落盘；原始语音音频不保存，语音转写随记录保存在本机。",
                        tone = PillTone.NEUTRAL,
                    )
                    Spacer(Modifier.height(10.dp))
                    NoticeCard(
                        text = "微信（com.tencent.mm）在当前版本是硬保护名单：不读取、不截图、不启动、不操作，命中即失败；银行/支付/密码页不自动操作；发送、删除、支付、修改设置等高风险动作需要你在手机上确认（点击按钮，或直接说/输入「允许」或「拒绝」）。",
                        tone = PillTone.WARN,
                    )
                    Spacer(Modifier.height(10.dp))
                    NoticeCard(
                        text = "请只用于你自己的设备和账号，不要用于批量养号、刷量或抢购等违规场景。你可以在运行页、实时指令页、通知栏或悬浮控制条上随时终止操作。",
                        tone = PillTone.WARN,
                    )
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(DroidCueColors.line)
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 16.dp),
                ) {
                    SheetButtonsRow(
                        left = { mod ->
                            SecondaryButton("先看自检", onClick = onOpenSelfCheck, modifier = mod)
                        },
                        right = { mod ->
                            PrimaryButton("开始使用", onClick = onDismiss, modifier = mod)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun BottomNav(selected: String, onSelect: (String) -> Unit) {
    val items = listOf(
        Triple("home", "任务", Icons.Default.Home),
        Triple("automation", "自动化", Icons.Default.Refresh),
        Triple("history", "记录", Icons.Default.List),
        Triple("settings", "设置", Icons.Default.Settings),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(DroidCueColors.card)
            .border(1.dp, DroidCueColors.line)
            .navigationBarsPadding()
            .height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEach { (key, label, icon) ->
            val isSelected = selected == key
            NavItem(
                label = label,
                icon = icon,
                selected = isSelected,
                onClick = { onSelect(key) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun NavItem(label: String, icon: ImageVector, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 42.dp, height = 26.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(if (selected) DroidCueColors.cueSoft else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription = label,
                tint = if (selected) DroidCueColors.cueStrong else DroidCueColors.muted,
                modifier = Modifier.size(19.dp),
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) DroidCueColors.ink else DroidCueColors.muted,
        )
    }
}

@Composable
private fun RecordingOverlay(vm: AppViewModel, onDone: () -> Unit) {
    val context = LocalContext.current
    val state = vm.container.workflowRecorder.state.collectAsStateWithLifecycle().value
    var elapsed by remember { mutableStateOf(0L) }
    LaunchedEffect(state.active, state.startedAt) {
        while (state.active) {
            elapsed = ((System.currentTimeMillis() - state.startedAt) / 1000).coerceAtLeast(0)
            delay(500)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DroidCueColors.surface)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BrandMark(28.dp)
            Text("录制操作", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
            Spacer(Modifier.weight(1f))
            Pill(if (state.paused) "已暂停" else "录制中", if (state.paused) PillTone.WARN else PillTone.CUE)
        }
        Spacer(Modifier.height(16.dp))
        SectionCard(background = DroidCueColors.ink, border = DroidCueColors.ink) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(DroidCueColors.cue))
                Text(
                    RecorderForegroundService.formatElapsed(elapsed),
                    fontFamily = MonoFamily,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    color = DroidCueColors.white,
                )
                Spacer(Modifier.weight(1f))
                Text("已捕获 ${state.stepCount} 个动作", fontSize = 12.sp, color = DroidCueColors.white.copy(alpha = 0.72f))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (state.paused) state.message ?: "检测到敏感 App，录制已暂停；离开后自动继续。"
                else "只记录无障碍语义动作，不保存视频/截图，不记录密码与验证码。",
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = if (state.paused) DroidCueColors.marker else DroidCueColors.white.copy(alpha = 0.72f),
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "现在请切换到要操作的 App，手动走一遍流程。\n完成后从系统通知栏点「结束录制」，或回到本页点下方按钮。",
            fontFamily = SerifFamily,
            fontSize = 22.sp,
            lineHeight = 31.sp,
            fontWeight = FontWeight.SemiBold,
            color = DroidCueColors.ink,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            "遇到微信（com.tencent.mm）会立即终止录制；遇到银行、支付、密码管理器等敏感 App 会自动暂停。录制最长 10 分钟。",
            fontSize = 12.sp, lineHeight = 19.sp, color = DroidCueColors.muted,
        )
        Spacer(Modifier.weight(1f))
        PrimaryButton(
            text = "回到其他 App 继续录制",
            onClick = {
                findActivity(context)?.moveTaskToBack(true)
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            SecondaryButton(
                text = "取消录制",
                onClick = {
                    vm.container.workflowRecorder.discard()
                    onDone()
                },
                modifier = Modifier.weight(1f),
                textColor = DroidCueColors.danger,
                borderColor = DroidCueColors.danger.copy(alpha = 0.45f),
            )
            PrimaryButton(
                text = "结束录制",
                onClick = { vm.container.workflowRecorder.stop() },
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(16.dp))
    }
}

private fun findActivity(context: Context): Activity? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}
