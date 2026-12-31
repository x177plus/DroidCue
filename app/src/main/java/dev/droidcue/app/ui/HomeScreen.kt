package dev.droidcue.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.realtime.GeminiLiveProtocol
import dev.droidcue.app.task.LiveRouteResult
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.voice.VoiceCommandRouter
import dev.droidcue.app.voice.VoiceMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(
    vm: AppViewModel,
    onStartRun: () -> Unit,
    onOpenLive: () -> Unit,
    onOpenRealtime: () -> Unit,
    onOpenSettings: () -> Unit,
    ensureMic: (onGranted: () -> Unit) -> Unit,
    ensureNotification: (onGranted: () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val voice = vm.container.voiceManager.state.collectAsStateWithLifecycle().value
    val settings = vm.container.settingsStore.state.collectAsStateWithLifecycle().value
    val realtimeConfigured = settings.realtimeEnabled &&
        vm.container.realtimeSessionManager.resolveApiKey(settings).isNotBlank() &&
        GeminiLiveProtocol.validateModelName(settings.realtimeModel.trim()) == null
    val serviceConnected = DroidCueAccessibilityService.connected.collectAsStateWithLifecycle().value
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    val activeRouteMutex = remember { Mutex() }

    LaunchedEffect(voice.dictationText) {
        val text = voice.dictationText
        if (text != null) {
            input = text
            vm.container.voiceManager.consumeDictation()
            vm.showToast("听写完成，已填入输入框；确认或修改后点「开始任务」")
        }
    }
    LaunchedEffect(voice.error) {
        voice.error?.let {
            vm.showToast(it)
            vm.container.voiceManager.clearError()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DroidCueColors.surface)
            .imePadding(),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                BrandRow()
                val enabled = DroidCueAccessibilityService.isServiceEnabled(context) && serviceConnected
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(role = Role.Button, onClick = onOpenSettings)
                ) {
                    Pill(
                        text = if (enabled) "无障碍已连接" else "无障碍未开启",
                        tone = if (enabled) PillTone.SUCCESS else PillTone.WARN,
                    )
                }
            }
            Spacer(Modifier.height(26.dp))
            Text(
                "想让手机\n替你做什么？",
                fontFamily = SerifFamily,
                fontSize = 32.sp,
                lineHeight = 39.sp,
                fontWeight = FontWeight.SemiBold,
                color = DroidCueColors.ink,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "先看清当前屏幕，再一步步操作。",
                fontSize = 14.sp,
                lineHeight = 21.sp,
                color = DroidCueColors.inkSoft,
            )
            Spacer(Modifier.height(22.dp))

            // Entry 1: text task card
            val cardShape = RoundedCornerShape(18.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(DroidCueColors.card)
                    .border(
                        width = if (focused) 1.5.dp else 1.dp,
                        color = if (focused) DroidCueColors.ink else DroidCueColors.line,
                        shape = cardShape,
                    )
                    .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(DroidCueColors.ink)
                        )
                        Text("文字任务", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
                    }
                    Text(
                        "输入或听写",
                        fontFamily = MonoFamily,
                        fontSize = 11.sp,
                        color = DroidCueColors.muted,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 84.dp)
                        .onFocusChanged { focused = it.isFocused },
                ) {
                    BasicTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 84.dp),
                        textStyle = TextStyle(
                            fontSize = 16.sp,
                            lineHeight = 24.sp,
                            color = DroidCueColors.ink,
                        ),
                        cursorBrush = SolidColor(DroidCueColors.cue),
                        maxLines = 5,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = ImeAction.Default),
                        decorationBox = { inner ->
                            if (input.isEmpty()) {
                                Text(
                                    "把明早 6:40 的闹钟设好，并确认已经开启",
                                    fontSize = 16.sp,
                                    lineHeight = 24.sp,
                                    color = DroidCueColors.muted.copy(alpha = 0.8f),
                                )
                            }
                            inner()
                        },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(DroidCueColors.line))
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val dictating = voice.mode == VoiceMode.DICTATION
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .then(
                                if (dictating) Modifier.background(DroidCueColors.cue)
                                else Modifier.border(1.dp, DroidCueColors.lineStrong, CircleShape).background(DroidCueColors.card)
                            )
                            .clickable(role = Role.Button) {
                                if (dictating) {
                                    vm.container.voiceManager.stopDictation()
                                } else {
                                    ensureMic {
                                        if (!vm.container.voiceManager.startDictation()) {
                                            vm.container.voiceManager.state.value.error?.let { vm.showToast(it) }
                                        }
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        MicGlyph(color = if (dictating) DroidCueColors.white else DroidCueColors.ink)
                    }
                    Text(
                        text = if (dictating) "正在听写…（单轮，不会边说边执行）" else "发送、支付、删除先确认",
                        modifier = Modifier.weight(1f),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = if (dictating) DroidCueColors.cueStrong else DroidCueColors.muted,
                    )
                    PrimaryButton(
                        text = "开始任务",
                        onClick = {
                            val text = input.trim()
                            if (text.isBlank()) {
                                vm.showToast("先告诉我你想让手机做什么")
                                return@PrimaryButton
                            }
                            focusManager.clearFocus()
                            keyboard?.hide()
                            if (vm.container.voiceManager.state.value.mode == VoiceMode.DICTATION) {
                                vm.container.voiceManager.stopDictation()
                            }
                            val active = vm.container.taskEngine.current.value?.takeIf { it.isActive }
                            if (active != null) {
                                // Active task (including paused): route through the shared live router so
                                // pause/resume/cancel and pause->new-instruction supersede stay consistent.
                                ensureNotification {
                                    scope.launch {
                                        // Single-flight: a double-tap while a route is in flight is dropped.
                                        if (!activeRouteMutex.tryLock()) return@launch
                                        try {
                                            val result = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    vm.container.liveInstructionRouter.routeActive(
                                                        active = active,
                                                        text = text,
                                                        source = TaskSource.APP,
                                                        voiceLine = VoiceLine(text, "instruction"),
                                                    )
                                                }.getOrElse { error ->
                                                    LiveRouteResult.Error(error.message?.takeIf { it.isNotBlank() } ?: "指令发送失败")
                                                }
                                            }
                                            var started = false
                                            when (result) {
                                                is LiveRouteResult.Started -> {
                                                    val label = dev.droidcue.app.context.ContextIntentLabels.fromReason(result.reason)
                                                    vm.showToast(if (label != null) "已开始执行 · $label" else "已开始执行")
                                                    input = ""
                                                    started = true
                                                }
                                                is LiveRouteResult.Replaced -> {
                                                    vm.showToast("已切换并开始新任务")
                                                    input = ""
                                                    started = true
                                                }
                                                is LiveRouteResult.Appended -> {
                                                    vm.showToast("已追加到当前任务")
                                                    input = ""
                                                }
                                                is LiveRouteResult.Paused -> {
                                                    vm.showToast("已暂停 · 可说继续或终止操作")
                                                    input = ""
                                                }
                                                is LiveRouteResult.Resumed -> {
                                                    vm.showToast("已继续执行")
                                                    input = ""
                                                }
                                                is LiveRouteResult.Stopped -> {
                                                    vm.showToast("已终止当前任务")
                                                    input = ""
                                                }
                                                is LiveRouteResult.Busy -> vm.showToast(result.message)
                                                is LiveRouteResult.Error -> vm.showToast(result.message)
                                                LiveRouteResult.Cancelled -> Unit
                                            }
                                            if (started) onStartRun()
                                        } finally {
                                            activeRouteMutex.unlock()
                                        }
                                    }
                                }
                            } else {
                                val control = VoiceCommandRouter.classify(text, isFinal = true)
                                if (control == VoiceCommandRouter.ControlCommand.CANCEL ||
                                    control == VoiceCommandRouter.ControlCommand.PAUSE
                                ) {
                                    vm.showToast("当前没有正在执行的任务")
                                    return@PrimaryButton
                                }
                                ensureNotification {
                                    // Conservative sync-only resolution (T0/T1/T2, no T3 model call on the UI thread).
                                    val decision = vm.container.contextInstructionResolver.resolveIdleConservative(text)
                                    if (decision.kind == dev.droidcue.app.context.ContextRouteKind.REJECTED) {
                                        vm.showToast(decision.errorMessage ?: "指令无法执行")
                                    } else {
                                        val continuation = decision.kind == dev.droidcue.app.context.ContextRouteKind.CONTINUATION
                                        when (val result = vm.container.taskEngine.submit(
                                            text,
                                            TaskSource.APP,
                                            continuedFromTaskId = decision.continuedFromTaskId.takeIf { continuation },
                                            contextBlock = decision.contextBlock.takeIf { continuation },
                                            contextIntent = decision.intent?.name.takeIf { continuation },
                                            resolvedPreviousPackage = decision.previousPackage.takeIf {
                                                decision.kind == dev.droidcue.app.context.ContextRouteKind.PREVIOUS_APP
                                            },
                                        )) {
                                            is SubmitResult.Started -> {
                                                input = ""
                                                onStartRun()
                                            }
                                            is SubmitResult.Busy -> vm.showToast("当前有任务正在执行，请先等待或终止它")
                                            is SubmitResult.Cancelled -> vm.showToast(result.message)
                                            is SubmitResult.PersistenceUnavailable -> vm.showToast(result.message)
                                            is SubmitResult.Error -> vm.showToast(result.message)
                                        }
                                    }
                                }
                            }
                        },
                        modifier = Modifier.width(104.dp),
                    )
                }
            }

            Spacer(Modifier.height(22.dp))

            // Entry 2: live voice panel
            val liveShape = RoundedCornerShape(22.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(liveShape)
                    .background(DroidCueColors.ink)
                    .clickable(role = Role.Button) {
                        if (vm.container.voiceManager.state.value.mode == VoiceMode.LIVE) {
                            onOpenLive()
                        } else {
                            ensureMic {
                                ensureNotification {
                                    if (vm.container.voiceManager.startLive()) {
                                        onOpenLive()
                                    } else {
                                        vm.container.voiceManager.state.value.error?.let { vm.showToast(it) }
                                    }
                                }
                            }
                        }
                    }
                    .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 0.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(DroidCueColors.cue.copy(alpha = 0.10f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(DroidCueColors.cue),
                            contentAlignment = Alignment.Center,
                        ) {
                            WaveGlyph(modifier = Modifier, color = DroidCueColors.white, barCount = 5)
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            "实时指令",
                            fontFamily = SerifFamily,
                            fontSize = 23.sp,
                            lineHeight = 28.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = DroidCueColors.white,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "点一下开始 · 说完一句立即执行",
                            fontSize = 12.sp,
                            color = DroidCueColors.white.copy(alpha = 0.72f),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .border(1.dp, DroidCueColors.white.copy(alpha = 0.22f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Default.KeyboardArrowRight,
                            contentDescription = null,
                            tint = DroidCueColors.white.copy(alpha = 0.82f),
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(DroidCueColors.white.copy(alpha = 0.12f)))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    WaveGlyph(modifier = Modifier, color = DroidCueColors.cue, barCount = 7)
                    Text(
                        "说「终止操作」停任务 · 关闭才退出 · 音频不保存",
                        fontSize = 11.sp,
                        color = DroidCueColors.white.copy(alpha = 0.65f),
                    )
                }
            }

            if (realtimeConfigured) {
                Spacer(Modifier.height(14.dp))

                // Entry 3: experimental realtime session (Gemini Live)
                val realtimeShape = RoundedCornerShape(18.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(realtimeShape)
                        .background(DroidCueColors.card)
                        .border(1.dp, DroidCueColors.cue.copy(alpha = 0.55f), realtimeShape)
                        .clickable(role = Role.Button, onClick = onOpenRealtime)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(DroidCueColors.cueSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        WaveGlyph(modifier = Modifier, color = DroidCueColors.cueStrong, barCount = 5)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            "实时会话 Live · Beta",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = DroidCueColors.ink,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "Gemini Live · 语音 + 屏幕实时对话 · 实验功能，需自备 Key",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = DroidCueColors.muted,
                        )
                    }
                    Icon(
                        Icons.Default.KeyboardArrowRight,
                        contentDescription = null,
                        tint = DroidCueColors.muted,
                    )
                }
            }

            Spacer(Modifier.height(26.dp))
            Text(
                "操作自动记入「记录」；截图仅内存；微信已硬保护。",
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                fontSize = 11.sp,
                lineHeight = 17.sp,
                color = DroidCueColors.muted,
                textAlign = TextAlign.Start,
            )
        }
    }
}
