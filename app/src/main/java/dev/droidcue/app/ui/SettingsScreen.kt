package dev.droidcue.app.ui

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.execution.DeviceRelockController
import dev.droidcue.app.execution.LockCredentialClearOutcome
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.perception.OcrModelState
import dev.droidcue.app.provider.ModelException
import dev.droidcue.app.provider.ProviderFactory
import dev.droidcue.app.realtime.GeminiLiveProtocol
import dev.droidcue.app.safety.ProtectedApps
import dev.droidcue.app.task.DataClearReceipt
import dev.droidcue.app.update.UpdateConfig
import dev.droidcue.app.update.UpdateInstallOutcome
import dev.droidcue.app.update.UpdateState
import dev.droidcue.app.voice.SpeechModelState
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    vm: AppViewModel,
    ensureMic: (onGranted: () -> Unit) -> Unit,
    ensureNotification: (onGranted: () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val container = vm.container
    val settings = container.settingsStore.state.collectAsStateWithLifecycle().value
    val speechModelState = container.speechModelManager.state.collectAsStateWithLifecycle().value
    val ocrModelState = container.ocrModelManager.state.collectAsStateWithLifecycle().value
    val offlineVoiceSelected = settings.voiceEngine != "system"
    val mcpState = container.mcpServer.state.collectAsStateWithLifecycle().value
    val webConsoleState = container.webConsoleServer.state.collectAsStateWithLifecycle().value
    val updateState = container.updateManager.state.collectAsStateWithLifecycle().value
    val accessibilityConnected = DroidCueAccessibilityService.connected.collectAsStateWithLifecycle().value
    val scope = rememberCoroutineScope()

    var tick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) tick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Refresh permission-derived states whenever the screen is resumed.
    keyResume(tick)
    val relockAdminActive = runCatching { container.relockController.isAdminActive() }.getOrDefault(false)

    val accessibilityOn = DroidCueAccessibilityService.isServiceEnabled(context)
    val accessibilityReady = accessibilityOn && (accessibilityConnected || DroidCueAccessibilityService.instance != null)
    val overlayOn = Settings.canDrawOverlays(context)
    val notificationsOn = NotificationManagerCompat.from(context).areNotificationsEnabled()
    val micOn = container.voiceManager.hasMicPermission()
    val speechAvailable = container.voiceManager.recognitionAvailable()
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val batteryOk = powerManager.isIgnoringBatteryOptimizations(context.packageName)
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    val exactAlarmOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
    val modelConfigured = !container.secureStore.getSecret(SecureStore.API_KEY).isNullOrBlank()
    val checks = listOf(
        accessibilityReady, overlayOn, notificationsOn, micOn && speechAvailable,
        batteryOk, exactAlarmOk, modelConfigured,
    )
    val okCount = checks.count { it }

    var showLockSheet by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showCredentialClearConfirm by remember { mutableStateOf(false) }
    var showToken by remember { mutableStateOf(false) }

    // Self-check rows jump straight to the matching settings panel below.
    val scrollState = rememberScrollState()
    val panelY = remember { mutableStateMapOf<String, Float>() }
    val anchor: (String) -> Modifier = { key ->
        Modifier.onGloballyPositioned { coordinates -> panelY[key] = coordinates.positionInParent().y }
    }
    val scrollToPanel: (String) -> Unit = { key ->
        val y = panelY[key]
        if (y != null) {
            scope.launch { scrollState.animateScrollTo((y.toInt() - 12).coerceAtLeast(0)) }
        }
    }

    // Model local form state
    var providerIndex by remember { mutableIntStateOf(providerToIndex(settings.provider)) }
    var baseUrl by remember { mutableStateOf(settings.baseUrl) }
    var model by remember { mutableStateOf(settings.model) }
    var thinkingMode by remember { mutableStateOf(settings.thinkingMode) }
    var apiKey by remember { mutableStateOf(container.secureStore.getSecret(SecureStore.API_KEY).orEmpty()) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(settings.lastModelTest.takeIf { it.isNotBlank() }) }
    // M11: config generation + job guard so a cancelled/late connection test can never write
    // results back after clear-data or after a newer configuration.
    var configGeneration by remember { mutableIntStateOf(0) }
    var testJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // Realtime session (Gemini Live) local form state
    var realtimeKey by remember { mutableStateOf(container.secureStore.getSecret(SecureStore.LIVE_API_KEY).orEmpty()) }
    var realtimeModel by remember { mutableStateOf(settings.realtimeModel) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DroidCueColors.surface)
            .statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("设置与自检", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
                Pill(
                    if (okCount == checks.size) "自检 $okCount/${checks.size} · 全部可用" else "自检 $okCount/${checks.size} · 待处理",
                    if (okCount == checks.size) PillTone.SUCCESS else PillTone.WARN,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text("权限、模型、语音、锁屏与安全边界集中在这里。", fontSize = 12.sp, color = DroidCueColors.muted)
            Spacer(Modifier.height(18.dp))

            PanelTitle("运行前自检", "逐项检查并跳转系统设置；权限状态每次返回本页刷新")
            SectionCard {
                CheckRow("无障碍服务", if (accessibilityReady) "已开启，可读取界面树并执行手势" else if (accessibilityOn) "已授权但服务尚未连接，请重新开启一次" else "未开启，识屏与点击无法工作", accessibilityReady) {
                    openSettings(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                DividerLine()
                CheckRow("截图能力", if (accessibilityReady) "Android 11+ AccessibilityService.takeScreenshot 可用；FLAG_SECURE 页面会明确降级" else "依赖无障碍服务", accessibilityReady)
                DividerLine()
                CheckRow("悬浮窗", if (overlayOn) "已允许，运行中可在其他 App 上显示控制条" else "未允许，将无法显示悬浮控制条", overlayOn) {
                    openSettings(context, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                }
                DividerLine()
                CheckRow(
                    "通知与麦克风",
                    notificationSubtitle(notificationsOn, micOn, speechAvailable, offlineVoiceSelected),
                    notificationsOn && micOn && speechAvailable,
                ) {
                    if (!notificationsOn) {
                        ensureNotification {
                            openSettings(context, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                        }
                    } else if (!micOn) {
                        ensureMic { }
                    } else if (!speechAvailable) {
                        scrollToPanel("voice")
                        vm.showToast(
                            if (offlineVoiceSelected) "已定位到「语音与实时指令」：下载离线语音模型，或切换为系统识别"
                            else "已定位到「语音与实时指令」：设备未提供系统识别，请切换离线模型"
                        )
                    } else {
                        openSettings(context, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                    }
                }
                DividerLine()
                CheckRow("电池优化", if (batteryOk) "已忽略电池优化，后台定时更可靠" else "未忽略电池优化，部分机型可能延迟后台任务", batteryOk) {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
                    }.onFailure { openSettings(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
                DividerLine()
                CheckRow("精确闹钟", if (exactAlarmOk) "允许精确触发；拒绝时会降级为非精确并明确提示" else "未授予「闹钟和提醒」，定时自动化将使用非精确触发", exactAlarmOk) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        openSettings(context, Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")))
                    }
                }
                DividerLine()
                CheckRow("模型配置", if (modelConfigured) "已保存 API Key（加密存储）" else "未填写 API Key，无法调用云端多模态模型", modelConfigured) {
                    scrollToPanel("model")
                    vm.showToast("已定位到「模型」面板")
                }
                DividerLine()
                CheckRow(
                    "界面文字识别（OCR）",
                    when {
                        !settings.ocrEnabled -> "已关闭（可选功能，仅使用界面树）"
                        ocrModelState is OcrModelState.Ready -> "OCR 模型已就绪（PP-OCRv6 Small）"
                        else -> "未安装（可选，约 30 MB）"
                    },
                    !settings.ocrEnabled || ocrModelState is OcrModelState.Ready,
                ) {
                    scrollToPanel("ocr")
                    vm.showToast("已定位到「界面文字识别（OCR）」面板")
                }
            }

            if (!accessibilityReady) {
                Spacer(Modifier.height(10.dp))
                NoticeCard(
                    tone = PillTone.WARN,
                    text = "通过浏览器或安装包安装（非应用商店）时，Android 13+ 会限制开启无障碍：如果系统无障碍页里 DroidCue 的开关是灰色或提示「受限设置」，请打开「应用信息」→ 右上角菜单 →「允许受限设置」，再回来开启无障碍。部分机型还需允许「自启动 / 后台运行 / 悬浮窗」。",
                )
                Spacer(Modifier.height(8.dp))
                SecondaryButton(
                    "打开应用信息",
                    onClick = {
                        openSettings(
                            context,
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}"),
                            ),
                        )
                    },
                    height = 36.dp,
                )
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("语音与实时指令", "离线双级识别优先；终止指令在本地识别，不经过模型", modifier = anchor("voice"))
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("识别源", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink, modifier = Modifier.weight(1f))
                    val sourceLabel = when {
                        offlineVoiceSelected && speechAvailable -> "离线模型可用"
                        offlineVoiceSelected -> "离线模型未安装"
                        speechAvailable -> "系统识别可用"
                        else -> "系统识别不可用"
                    }
                    Pill(sourceLabel, if (speechAvailable) PillTone.SUCCESS else PillTone.WARN)
                }
                Spacer(Modifier.height(8.dp))
                SegmentedControl(
                    options = listOf("离线模型（推荐）", "系统识别"),
                    selectedIndex = if (offlineVoiceSelected) 0 else 1,
                    onSelect = { index ->
                        container.settingsStore.update { it.copy(voiceEngine = if (index == 1) "system" else "offline") }
                    },
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    if (offlineVoiceSelected) {
                        "流式小模型实时出草稿（约 25 MB）+ Paraformer 整句定稿（约 78 MB）+ Silero VAD 端点检测；下载后完全离线可用。"
                    } else {
                        "调用设备端 SpeechRecognizer（优先离线）；不同机型可用性与连续识别能力不同，不可用时请改用离线模型或文字。"
                    },
                    fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.muted,
                )
                Spacer(Modifier.height(8.dp))
                DividerLine()
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("离线语音模型", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink, modifier = Modifier.weight(1f))
                    when (speechModelState) {
                        is SpeechModelState.Ready -> Pill("已就绪", PillTone.SUCCESS)
                        is SpeechModelState.Downloading -> Pill("下载中", PillTone.CUE)
                        is SpeechModelState.Failed -> Pill("下载失败", PillTone.DANGER)
                        SpeechModelState.Absent -> Pill("未安装", PillTone.WARN)
                    }
                }
                Spacer(Modifier.height(6.dp))
                when (speechModelState) {
                    is SpeechModelState.Absent -> {
                        Text(
                            "离线语音模型未安装（约 104 MB）。首次使用前下载，下载后单轮听写与实时指令均可完全离线运行。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.muted,
                        )
                        Spacer(Modifier.height(8.dp))
                        PrimaryButton(
                            text = "下载模型",
                            onClick = { container.speechModelManager.download() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is SpeechModelState.Downloading -> {
                        val fraction = if (speechModelState.bytesTotal > 0) {
                            (speechModelState.bytesDone.toFloat() / speechModelState.bytesTotal.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        val percent = (fraction * 100).toInt()
                        Text(
                            "正在下载 · 文件 ${speechModelState.fileIndex}/${speechModelState.totalFiles} · $percent%（${formatMb(speechModelState.bytesDone)} / ${formatMb(speechModelState.bytesTotal)}）",
                            fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.inkSoft,
                        )
                        Spacer(Modifier.height(6.dp))
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(DroidCueColors.line),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(fraction)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(DroidCueColors.cue),
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        SecondaryButton(
                            text = "取消下载",
                            onClick = { container.speechModelManager.cancel() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is SpeechModelState.Ready -> {
                        Text(
                            "离线语音模型已就绪（约 104 MB），可完全离线识别中文语音。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.muted,
                        )
                        Spacer(Modifier.height(8.dp))
                        SecondaryButton(
                            text = "删除模型",
                            onClick = {
                                container.speechModelManager.delete()
                                vm.showToast("已删除离线语音模型")
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is SpeechModelState.Failed -> {
                        NoticeCard(
                            text = "下载失败：${speechModelState.message}",
                            tone = PillTone.DANGER,
                        )
                        Spacer(Modifier.height(8.dp))
                        PrimaryButton(
                            text = "重试",
                            onClick = { container.speechModelManager.download() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "音频只在内存中识别、不保存原始音频；模型来自 hf-mirror.com，按需下载，不打包进 APK。",
                    fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
                )
                Spacer(Modifier.height(6.dp))
                DividerLine()
                ToggleRow(
                    title = "在操作记录中保留语音转写",
                    subtitle = "默认开启；关闭后仅保留操作步骤。原始音频始终不落盘。",
                    checked = settings.retainTranscript,
                    onCheckedChange = { checked -> container.settingsStore.update { it.copy(retainTranscript = checked) } },
                )
                DividerLine()
                Text("默认终止指令词表（只读）", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                Spacer(Modifier.height(4.dp))
                Text(SettingsStore.STOP_PHRASES_ALL.joinToString(" / "), fontSize = 12.sp, lineHeight = 19.sp, color = DroidCueColors.muted)
                Spacer(Modifier.height(4.dp))
                Text("长短语可在部分转写时立即触发；「停下 / 停 / 取消」等短词仅在最终结果触发以降低误触。实时指令仅在你主动开启时采集；原始音频不保存。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("模型", "用户自带 Key；只发送给你配置的供应商", modifier = anchor("model"))
            SectionCard {
                SegmentedControl(
                    options = listOf("OpenAI 兼容", "Anthropic", "Gemini"),
                    selectedIndex = providerIndex,
                    onSelect = { index ->
                        providerIndex = index
                        val newProvider = indexToProvider(index)
                        val defaults = defaultBaseAndModel(newProvider)
                        val oldDefaults = listOf(
                            "https://api.openai.com/v1", "https://api.anthropic.com", "https://generativelanguage.googleapis.com",
                        )
                        val oldModels = listOf("gpt-4o-mini", "claude-3-5-sonnet-latest", "gemini-2.0-flash")
                        if (baseUrl.trim() in oldDefaults || baseUrl.isBlank()) baseUrl = defaults.first
                        if (model.trim() in oldModels || model.isBlank()) model = defaults.second
                    },
                )
                Spacer(Modifier.height(10.dp))
                DcTextField(value = baseUrl, onValueChange = { baseUrl = it }, label = "Base URL", placeholder = "https://api.openai.com/v1")
                Spacer(Modifier.height(8.dp))
                DcTextField(value = model, onValueChange = { model = it }, label = "模型名", placeholder = "gpt-4o-mini")
                Spacer(Modifier.height(8.dp))
                Text("思考模式", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                Spacer(Modifier.height(4.dp))
                SegmentedControl(
                    options = listOf("关闭（默认）", "自动"),
                    selectedIndex = if (thinkingMode == "auto") 1 else 0,
                    onSelect = { index -> thinkingMode = if (index == 1) "auto" else "off" },
                )
                Spacer(Modifier.height(4.dp))
                Text("关闭：按所选供应商与模型发送关闭或最低思考参数，部分模型无法完全关闭；自动：不传思考参数，跟随模型默认。不影响本地语音终止指令。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
                Spacer(Modifier.height(8.dp))
                ToggleRow(
                    title = "流式输出（SSE）",
                    subtitle = "默认开启；关闭后使用一次性 JSON 响应。流式请求失败且尚未收到内容时自动回退一次非流式请求。",
                    checked = settings.streaming,
                    onCheckedChange = { checked -> container.settingsStore.update { it.copy(streaming = checked) } },
                )
                Spacer(Modifier.height(4.dp))
                DcTextField(value = apiKey, onValueChange = { apiKey = it }, label = "API Key", placeholder = "sk-…", password = true)
                Spacer(Modifier.height(6.dp))
                Text("多模态模型需支持图片输入（识屏截图）；Key 使用 Android Keystore AES-GCM 加密保存，不进入日志、数据库或备份。不支持图片的模型仍可仅凭界面树运行部分任务。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    SecondaryButton(
                        text = if (testing) "测试中…" else "测试连接",
                        onClick = {
                            if (testing) return@SecondaryButton
                            val provider = indexToProvider(providerIndex)
                            if (apiKey.trim().isBlank()) {
                                testResult = "测试失败：请先填写 API Key"
                                return@SecondaryButton
                            }
                            container.secureStore.putSecret(SecureStore.API_KEY, apiKey.trim())
                            container.settingsStore.update {
                                it.copy(provider = provider, baseUrl = baseUrl.trim(), model = model.trim(), thinkingMode = thinkingMode)
                            }
                            testing = true
                            testResult = null
                            val generationAtStart = configGeneration
                            testJob?.cancel()
                            testJob = scope.launch {
                                val result = runCatching {
                                    val p = container.providerFactory.create(container.settingsStore.state.value)
                                    val startedNs = System.nanoTime()
                                    val reply = p.complete("你是连接测试助手。", "请只回复：OK", maxOutputTokens = 16)
                                    val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000).coerceAtLeast(0)
                                    reply.trim().take(80).ifBlank { "OK" } to elapsedMs
                                }.fold(
                                    onSuccess = { (reply, elapsedMs) ->
                                        "测试成功：${reply}（响应延迟 ${elapsedMs} ms）"
                                    },
                                    onFailure = { e -> "测试失败：${e.message ?: "未知错误"}" },
                                )
                                // M11: stale/cancelled generation (e.g. after clear-data) never writes back.
                                if (generationAtStart == configGeneration) {
                                    testing = false
                                    testResult = result
                                    container.settingsStore.update { it.copy(lastModelTest = result) }
                                }
                            }
                        },
                        enabled = !testing,
                        modifier = Modifier.weight(1f),
                    )
                    PrimaryButton(
                        text = "保存配置",
                        onClick = {
                            val provider = indexToProvider(providerIndex)
                            if (baseUrl.trim().isBlank() || model.trim().isBlank()) {
                                vm.showToast("Base URL 与模型名不能为空")
                                return@PrimaryButton
                            }
                            container.secureStore.putSecret(SecureStore.API_KEY, apiKey.trim())
                            container.settingsStore.update {
                                it.copy(provider = provider, baseUrl = baseUrl.trim(), model = model.trim(), thinkingMode = thinkingMode)
                            }
                            vm.showToast("模型配置已保存")
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                testResult?.let {
                    Spacer(Modifier.height(8.dp))
                    NoticeCard(
                        text = it,
                        tone = if (it.startsWith("测试成功")) PillTone.SUCCESS else PillTone.DANGER,
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("实时会话（Live）", "实验功能 · Google Gemini Live · 需自备 API Key", modifier = anchor("realtime"))
            SectionCard {
                ToggleRow(
                    title = "启用实时会话（Live）",
                    subtitle = "默认关闭。开启并配置 API Key 与模型名后首页显示「实时会话 Live · Beta」入口；仅会话激活时采集麦克风与屏幕，返回 App / 停止 / 约 10 分钟超时即结束并断开。",
                    checked = settings.realtimeEnabled,
                    onCheckedChange = { checked -> container.settingsStore.update { it.copy(realtimeEnabled = checked) } },
                )
                Spacer(Modifier.height(6.dp))
                DividerLine()
                Spacer(Modifier.height(8.dp))
                val realtimeKeyConfigured = realtimeKey.isNotBlank() ||
                    (settings.provider == "gemini" && !container.secureStore.getSecret(SecureStore.API_KEY).isNullOrBlank())
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Gemini API Key", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink, modifier = Modifier.weight(1f))
                    Pill(if (realtimeKeyConfigured) "已配置" else "未配置", if (realtimeKeyConfigured) PillTone.SUCCESS else PillTone.WARN)
                }
                Spacer(Modifier.height(6.dp))
                DcTextField(
                    value = realtimeKey,
                    onValueChange = { realtimeKey = it },
                    label = "Gemini API Key（Live 独立保存）",
                    placeholder = "AIza…",
                    password = true,
                )
                Spacer(Modifier.height(8.dp))
                DcTextField(
                    value = realtimeModel,
                    onValueChange = { realtimeModel = it },
                    label = "Live 模型名（必填，需填写官方可用模型名）",
                    placeholder = "例如 gemini-2.0-flash-live-001（以 Google 官方文档为准，本版本未预置默认值、未联网验证）",
                )
                Spacer(Modifier.height(8.dp))
                Text("输出模态", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                Spacer(Modifier.height(4.dp))
                SegmentedControl(
                    options = listOf("语音（AUDIO）", "文本（TEXT）"),
                    selectedIndex = if (settings.realtimeModality == GeminiLiveProtocol.MODALITY_TEXT) 1 else 0,
                    onSelect = { index ->
                        container.settingsStore.update {
                            it.copy(
                                realtimeModality = if (index == 1) GeminiLiveProtocol.MODALITY_TEXT else GeminiLiveProtocol.MODALITY_AUDIO,
                            )
                        }
                    },
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "AUDIO 模态用 AudioTrack 播放 24 kHz 模型语音（未做应用级回声消除，外放可能被麦克风再次采集，建议佩戴耳机或降低音量）；TEXT 模态仅显示模型文本。",
                    fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Key 使用 Android Keystore AES-GCM 独立加密保存；留空且当前模型供应商为 Gemini 时回退使用「模型」中的 Gemini Key。模型名必须手动填写（本版本未预置默认 Live 模型，官方模型名以 Google 文档为准且未联网验证；格式仅允许字母、数字、点、下划线和短横线）。",
                    fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
                )
                Spacer(Modifier.height(10.dp))
                PrimaryButton(
                    text = "保存实时会话配置",
                    onClick = {
                        val trimmedModel = realtimeModel.trim()
                        // M13: validate before persisting so an illegal model name cannot overwrite
                        // the previously valid configuration; blank remains an explicit clear.
                        val formatError = if (trimmedModel.isBlank()) null else GeminiLiveProtocol.validateModelName(trimmedModel)
                        if (formatError != null) {
                            vm.showToast(formatError)
                            return@PrimaryButton
                        }
                        container.secureStore.putSecret(SecureStore.LIVE_API_KEY, realtimeKey.trim())
                        container.settingsStore.update { it.copy(realtimeModel = trimmedModel) }
                        realtimeModel = trimmedModel
                        vm.showToast(
                            if (trimmedModel.isBlank()) "实时会话配置已保存；尚未填写 Live 模型名，启动前需要填写"
                            else "实时会话配置已保存"
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "实验功能（Beta）：仅接入 Google Gemini Live API；需要无障碍服务、麦克风权限与网络；高风险动作仍需在手机悬浮窗/弹窗手动确认（60 秒超时自动拒绝），微信硬保护、敏感 App、密码/验证码页与 FLAG_SECURE 页不发送画面；原始音频与截图不落盘；当前不接入自动化流程、MCP 或记录库。",
                    fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
                )
                if (!accessibilityReady) {
                    Spacer(Modifier.height(8.dp))
                    NoticeCard(
                        text = "实时会话需要无障碍服务读取界面并执行动作，请先在「运行前自检」开启 DroidCue 屏幕操作。",
                        tone = PillTone.WARN,
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("界面文字识别（OCR）", "离线兜底：界面树缺失、文本稀疏、目标缺失或离线校验时使用", modifier = anchor("ocr"))
            SectionCard {
                ToggleRow(
                    title = "启用 OCR",
                    subtitle = "默认开启；关闭后任务与流程不再截图 OCR，仅使用界面树",
                    checked = settings.ocrEnabled,
                    onCheckedChange = { checked -> container.settingsStore.update { it.copy(ocrEnabled = checked) } },
                )
                Spacer(Modifier.height(8.dp))
                DividerLine()
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("离线 OCR 模型", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink, modifier = Modifier.weight(1f))
                    when (ocrModelState) {
                        is OcrModelState.Ready -> Pill("已就绪", PillTone.SUCCESS)
                        is OcrModelState.Downloading -> Pill("下载中", PillTone.CUE)
                        is OcrModelState.Failed -> Pill("下载失败", PillTone.DANGER)
                        OcrModelState.Absent -> Pill("未安装", PillTone.WARN)
                    }
                }
                Spacer(Modifier.height(6.dp))
                when (ocrModelState) {
                    is OcrModelState.Absent -> {
                        Text(
                            "离线 OCR 模型未安装（约 30 MB）。下载后可在界面树缺失或文本稀疏的页面识别屏幕文字。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.muted,
                        )
                        Spacer(Modifier.height(8.dp))
                        PrimaryButton(
                            text = "下载模型",
                            onClick = { container.ocrModelManager.download() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is OcrModelState.Downloading -> {
                        val fraction = if (ocrModelState.bytesTotal > 0) {
                            (ocrModelState.bytesDone.toFloat() / ocrModelState.bytesTotal.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        val percent = (fraction * 100).toInt()
                        Text(
                            "正在下载 · 文件 ${ocrModelState.fileIndex}/${ocrModelState.totalFiles} · $percent%（${formatMb(ocrModelState.bytesDone)} / ${formatMb(ocrModelState.bytesTotal)}）",
                            fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.inkSoft,
                        )
                        Spacer(Modifier.height(6.dp))
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(DroidCueColors.line),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(fraction)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(DroidCueColors.cue),
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        SecondaryButton(
                            text = "取消下载",
                            onClick = { container.ocrModelManager.cancel() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is OcrModelState.Ready -> {
                        Text(
                            "离线 OCR 模型已就绪（PP-OCRv6 Small），可离线识别屏幕文字。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.muted,
                        )
                        Spacer(Modifier.height(8.dp))
                        SecondaryButton(
                            text = "删除模型",
                            onClick = {
                                container.ocrEngine.release()
                                container.ocrModelManager.delete()
                                vm.showToast("已删除离线 OCR 模型")
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is OcrModelState.Failed -> {
                        NoticeCard(
                            text = "下载失败：${ocrModelState.message}",
                            tone = PillTone.DANGER,
                        )
                        Spacer(Modifier.height(8.dp))
                        PrimaryButton(
                            text = "重试",
                            onClick = { container.ocrModelManager.download() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "仅在界面树缺失/文本稀疏、目标缺失或离线校验时使用；离线运行；截图只在内存中处理、不落盘；硬保护 App 与密码/验证码页不截图不 OCR；模型来自 hf-mirror.com，按需下载，不打包进 APK。",
                    fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
                )
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("锁屏与自动解锁", "仅本地定时流程 + 显式开启「锁屏时自动解锁」可使用")
            val hasCredential = settings.lockCredentialType != "none" && container.lockCredentialManager.hasCredential()
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("设备解锁方式", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            if (hasCredential) "已录入 · ${container.lockCredentialManager.typeLabel()}（已加密保存）" else "未录入 · 支持数字 PIN 或图案手势",
                            fontSize = 12.sp,
                            color = if (hasCredential) DroidCueColors.moss else DroidCueColors.muted,
                        )
                    }
                    TextAction(if (hasCredential) "更改" else "录入", onClick = { showLockSheet = true }, color = DroidCueColors.ink, modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(DroidCueColors.paper))
                    if (hasCredential) {
                        Spacer(Modifier.width(6.dp))
                        TextAction(
                            "清除",
                            onClick = {
                                val busyReason = LockCredentialClearPolicy.busyReason(
                                    taskBusy = container.taskEngine.isBusy,
                                    runActive = container.workflowRunner.isActive,
                                    dataClearFrozen = container.taskEngine.isDataClearFrozen(),
                                )
                                if (busyReason != null) {
                                    vm.showToast(busyReason)
                                } else {
                                    showCredentialClearConfirm = true
                                }
                            },
                            color = DroidCueColors.danger,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "凭据仅用 Android Keystore AES-GCM 保存，不进入日志、备份、导出或模型上下文；AI 任务与远程任务（MCP）不可解锁；每次运行最多尝试 1 次，失败即终止。不绕过系统锁屏安全机制。",
                    fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
                )
                Spacer(Modifier.height(8.dp))
                DividerLine()
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("锁屏回锁（设备管理员）", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            if (relockAdminActive) "已启用 · 定时流程可在执行结束后回锁" else "未启用 · 定时流程结束后不会回锁",
                            fontSize = 12.sp,
                            color = if (relockAdminActive) DroidCueColors.moss else DroidCueColors.muted,
                        )
                    }
                    if (!relockAdminActive) {
                        TextAction(
                            "启用设备管理员",
                            onClick = {
                                val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                                    putExtra(
                                        DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                                        DeviceRelockController.adminComponent(context),
                                    )
                                    putExtra(
                                        DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                                        "用于定时流程锁屏自动解锁执行完成后重新锁屏",
                                    )
                                }
                                runCatching { context.startActivity(intent) }
                            },
                            color = DroidCueColors.ink,
                            modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(DroidCueColors.paper),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "未启用设备管理员时，锁屏流程仍可解锁执行，但结束后不会回锁；回锁只使用系统 force-lock 策略。",
                    fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
                )
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("安全与保护", "代码强制执行，不依赖提示词约束")
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("硬保护名单", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                        Spacer(Modifier.height(3.dp))
                        Text("微信 · com.tencent.mm", fontFamily = MonoFamily, fontSize = 12.sp, color = DroidCueColors.inkSoft)
                    }
                    Pill("禁止读取与操作", PillTone.DANGER)
                }
                Spacer(Modifier.height(4.dp))
                Text("解除仅需后续版本更新；不可在设置、任务或 Workflow 中临时放行。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
                Spacer(Modifier.height(6.dp))
                DividerLine()
                Text("普通敏感 App（银行、支付、钱包、密码管理器）默认禁止自动操作；密码与验证码页面不读取、不输入、不发送，转交给你自己处理。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
                Spacer(Modifier.height(6.dp))
                DividerLine()
                ToggleRow(
                    title = "发送类动作需要确认",
                    subtitle = "默认开启；关闭后自动化流程仍需单独窄授权",
                    checked = settings.confirmSend,
                    onCheckedChange = { checked -> container.settingsStore.update { it.copy(confirmSend = checked) } },
                )
                ToggleRow(
                    title = "修改设置需要确认",
                    subtitle = "默认关闭；开启后切换开关、改闹钟、亮度等会请求确认",
                    checked = settings.confirmChange,
                    onCheckedChange = { checked -> container.settingsStore.update { it.copy(confirmChange = checked) } },
                )
                ToggleRow(
                    title = "安全相关动作需要确认",
                    subtitle = "默认关闭；开启后账号、权限、密码、绑定等会请求确认",
                    checked = settings.confirmSecurity,
                    onCheckedChange = { checked -> container.settingsStore.update { it.copy(confirmSecurity = checked) } },
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("删除 / 支付类动作始终确认", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                        Text("不可关闭，也不可被语音或电脑代答", fontSize = 12.sp, color = DroidCueColors.muted)
                    }
                    Pill("强制", PillTone.DANGER)
                }
                Text("确认在手机悬浮窗/弹窗完成：可点击按钮、输入或说「允许」或「拒绝」；网页端也可输入或语音确认；MCP 不能代确认。截图仅内存使用不落盘，实时指令原始音频不保存。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("远程连接（MCP）", "电脑只提交任务级指令；屏幕、决策、确认与执行都在手机端")
            SectionCard {
                ToggleRow(
                    title = "启用本地 MCP Server",
                    subtitle = if (mcpState.running) "远程控制中 · 监听 ${if (mcpState.allowLan) "0.0.0.0" else "127.0.0.1"}:${mcpState.port}" else if (mcpState.error != null) mcpState.error else "关闭 · 局域网未连接",
                    checked = mcpState.running,
                    onCheckedChange = { checked ->
                        if (checked) {
                            if (!container.startMcp()) {
                                vm.showToast(container.mcpServer.state.value.error ?: "MCP 启动失败")
                            } else {
                                vm.showToast("MCP 已启动：TCP ${container.settingsStore.state.value.mcpPort} · 所有请求需 Bearer Token")
                            }
                        } else {
                            container.stopMcp()
                            vm.showToast("已断开 MCP 远程连接")
                        }
                    },
                )
                ToggleRow(
                    title = "允许局域网访问",
                    subtitle = "关闭时只监听 127.0.0.1（配合电脑执行 adb forward）；开启后局域网设备携带 Token 可连，请勿暴露到公网。切换会重启正在运行的 MCP/网页服务。",
                    checked = settings.mcpAllowLan,
                    onCheckedChange = { checked ->
                        container.settingsStore.update { it.copy(mcpAllowLan = checked) }
                        if (container.mcpServer.state.value.running) {
                            container.stopMcp()
                            container.startMcp()
                        }
                        if (container.webConsoleServer.state.value.running) {
                            container.stopWeb()
                            container.startWeb()
                        }
                    },
                )
                DividerLine()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("忙时排队上限：${settings.mcpQueueLimit} 个（0 关闭）", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                        Spacer(Modifier.height(2.dp))
                        Text("设备忙时 run_task 默认排队等待，按提交顺序逐个执行；设为 0 关闭排队，忙时立即返回 busy。", fontSize = 12.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
                    }
                    TextAction(
                        "−",
                        onClick = { container.settingsStore.update { it.copy(mcpQueueLimit = (it.mcpQueueLimit - 1).coerceIn(0, 10)) } },
                        enabled = settings.mcpQueueLimit > 0,
                    )
                    Text("${settings.mcpQueueLimit}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                    TextAction(
                        "+",
                        onClick = { container.settingsStore.update { it.copy(mcpQueueLimit = (it.mcpQueueLimit + 1).coerceIn(0, 10)) } },
                        enabled = settings.mcpQueueLimit < 10,
                    )
                }
                if (mcpState.running) {
                    DividerLine()
                    val token = remember(mcpState.running) { container.mcpServer.currentToken() }
                    Text("端点", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                    Spacer(Modifier.height(3.dp))
                    Text("http://127.0.0.1:${mcpState.port}/mcp", fontFamily = MonoFamily, fontSize = 12.sp, color = DroidCueColors.inkSoft)
                    Spacer(Modifier.height(8.dp))
                    Text("Bearer Token", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                    Spacer(Modifier.height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            if (showToken) token else "••••••••••••••••••••••••",
                            modifier = Modifier.weight(1f),
                            fontFamily = MonoFamily,
                            fontSize = 11.sp,
                            color = DroidCueColors.inkSoft,
                        )
                        TextAction(if (showToken) "隐藏" else "显示", onClick = { showToken = !showToken })
                        TextAction(
                            "复制",
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("DroidCue MCP Token", token))
                                vm.showToast("Token 已复制")
                            },
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("USB：电脑运行 adb forward tcp:${mcpState.port} tcp:${mcpState.port} 后连接上面的地址。输出不返回屏幕截图或界面树。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
                } else {
                    Spacer(Modifier.height(4.dp))
                    Text("工具：run_task / get_task / stop_task / send_instruction。任务异步执行，设备忙时 run_task 默认排队（on_busy 可设为 reject 立即拒绝，队列上限可在上方设置）；get_task 支持 30 秒长轮询并查询排队任务；确认只能由手机（按钮/语音）或已配对网页控制台（文字/语音）完成，MCP 无法代答。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
                }
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("网页控制台（电脑浏览器）", "电脑浏览器下指令；屏幕、识别、决策、确认与执行都在手机端")
            SectionCard {
                val webRunning = webConsoleState.running
                val webPort = if (webRunning) webConsoleState.port else container.webPort()
                var showWebPin by remember { mutableStateOf(false) }
                var webPin by remember(webRunning) {
                    mutableStateOf(if (webRunning) container.currentWebPin() else "")
                }
                ToggleRow(
                    title = "启用网页控制台",
                    subtitle = if (webRunning) {
                        val host = if (webConsoleState.allowLan) {
                            webConsoleState.lanAddresses.firstOrNull() ?: "127.0.0.1"
                        } else {
                            "127.0.0.1"
                        }
                        "运行中 · https://$host:$webPort/"
                    } else {
                        webConsoleState.error ?: "关闭"
                    },
                    checked = webRunning,
                    onCheckedChange = { checked ->
                        if (checked) {
                            if (!container.startWeb()) {
                                vm.showToast(container.webConsoleServer.state.value.error ?: "网页控制台启动失败")
                            } else {
                                vm.showToast("网页控制台已启动：HTTPS 端口 $webPort")
                            }
                        } else {
                            container.stopWeb()
                            vm.showToast("已关闭网页控制台")
                        }
                    },
                )
                ToggleRow(
                    title = "允许局域网访问",
                    subtitle = "与 MCP 共用同一设置：关闭时只监听 127.0.0.1，配合电脑执行 adb forward 使用 USB；开启后同一 Wi-Fi 可访问。切换会重启正在运行的 MCP/网页服务，请勿暴露到公网。",
                    checked = settings.mcpAllowLan,
                    onCheckedChange = { checked ->
                        container.settingsStore.update { it.copy(mcpAllowLan = checked) }
                        if (container.mcpServer.state.value.running) {
                            container.stopMcp()
                            container.startMcp()
                        }
                        if (container.webConsoleServer.state.value.running) {
                            container.stopWeb()
                            container.startWeb()
                        }
                    },
                )
                if (webRunning) {
                    DividerLine()
                    Spacer(Modifier.height(10.dp))
                    Text("电脑访问地址", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                    Spacer(Modifier.height(3.dp))
                    if (webConsoleState.lanAddresses.isNotEmpty()) {
                        webConsoleState.lanAddresses.forEach { ip ->
                            Text("https://$ip:$webPort/", fontFamily = MonoFamily, fontSize = 12.sp, color = DroidCueColors.inkSoft)
                        }
                    } else if (webConsoleState.allowLan) {
                        Text("连接 Wi-Fi 后显示局域网地址", fontSize = 11.sp, color = DroidCueColors.muted)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("USB（电脑先执行 adb forward）", fontSize = 11.sp, color = DroidCueColors.muted)
                    Text("adb forward tcp:$webPort tcp:$webPort", fontFamily = MonoFamily, fontSize = 11.sp, color = DroidCueColors.inkSoft)
                    Text("https://127.0.0.1:$webPort/", fontFamily = MonoFamily, fontSize = 11.sp, color = DroidCueColors.inkSoft)
                    Spacer(Modifier.height(10.dp))
                    Text("访问码", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                    Spacer(Modifier.height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            if (showWebPin) webPin else "••••••",
                            modifier = Modifier.weight(1f),
                            fontFamily = MonoFamily,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = DroidCueColors.inkSoft,
                        )
                        TextAction(if (showWebPin) "隐藏" else "显示", onClick = { showWebPin = !showWebPin })
                        TextAction(
                            "复制",
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("DroidCue 网页控制台访问码", webPin))
                                vm.showToast("访问码已复制")
                            },
                        )
                        TextAction(
                            "刷新访问码",
                            onClick = {
                                webPin = container.refreshWebPin()
                                vm.showToast("访问码已刷新，已配对的浏览器需重新输入")
                            },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "首次打开浏览器会提示「您的连接不是私密连接」→ 点「高级」→「继续前往」（自签名证书，仅局域网使用）；访问码输一次即记住；网页语音录音在手机离线识别，音频不落盘不上云；高风险操作确认在手机悬浮窗（不再跳转到 DroidCue 界面）点击/语音确认，网页端也可输入或语音回答「允许 / 拒绝」；MCP 不能代确认；网页支持文字指令、实时指令（文字与实时语音流）、语音听写与片段录制；请勿将本页面暴露到公网。",
                        fontSize = 11.sp,
                        lineHeight = 17.sp,
                        color = DroidCueColors.muted,
                    )
                } else {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "电脑浏览器打开 https://<手机 IP>:$webPort/（或 USB 执行 adb forward tcp:$webPort tcp:$webPort 后打开 https://127.0.0.1:$webPort/），输入 6 位访问码即可发送文字指令、录音听写、查看进度与最近 10 条任务。高风险确认在手机悬浮窗完成，网页端也可输入或语音确认；网页可按需查看手机当前一帧屏幕（不实时刷新，密码/验证码或安全页面自动隐藏）。",
                        fontSize = 11.sp,
                        lineHeight = 17.sp,
                        color = DroidCueColors.muted,
                    )
                }
                if (!accessibilityReady || !modelConfigured) {
                    Spacer(Modifier.height(8.dp))
                    val issues = buildList {
                        if (!accessibilityReady) {
                            add(
                                if (accessibilityOn) "无障碍已授权但服务未连接，请重新开关一次。"
                                else "无障碍未开启，请先在手机设置中开启 DroidCue 屏幕操作服务。"
                            )
                        }
                        if (!modelConfigured) add("AI 模型未配置，请先在下方填写 API Key。")
                    }
                    NoticeCard(text = issues.joinToString(" "), tone = PillTone.WARN)
                }
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("语言", "默认跟随系统语言；切换后立即生效")
            SectionCard {
                SegmentedControl(
                    options = listOf("跟随系统", "简体中文", "English"),
                    selectedIndex = when (settings.language) {
                        "zh" -> 1
                        "en" -> 2
                        else -> 0
                    },
                    onSelect = { index ->
                        val language = when (index) {
                            1 -> "zh"
                            2 -> "en"
                            else -> "system"
                        }
                        container.settingsStore.update { it.copy(language = language) }
                    },
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "语言设置保存在本机；默认跟随系统语言。切换后应用界面立即更新，无需重启。",
                    fontSize = 11.sp,
                    lineHeight = 17.sp,
                    color = DroidCueColors.muted,
                )
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("版本更新", "从 GitHub Releases 检查并安装新版本")
            SectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            "当前版本：v${container.updateManager.currentVersion}",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = DroidCueColors.ink,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "从 GitHub Releases 获取最新版本；下载后校验包名、版本与签名。",
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = DroidCueColors.muted,
                        )
                    }
                    SecondaryButton(
                        text = if (updateState is UpdateState.Checking) "正在检查…" else "检查更新",
                        onClick = { container.updateManager.checkForUpdates() },
                        enabled = updateState !is UpdateState.Checking && updateState !is UpdateState.Downloading,
                        height = 36.dp,
                    )
                }
                when (val current = updateState) {
                    UpdateState.Idle -> Unit
                    UpdateState.Checking -> {
                        Spacer(Modifier.height(8.dp))
                        Text("正在检查更新…", fontSize = 12.sp, color = DroidCueColors.inkSoft)
                    }
                    is UpdateState.UpToDate -> {
                        Spacer(Modifier.height(10.dp))
                        DividerLine()
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "已是最新版本（v${current.latestVersion}）",
                            fontSize = 12.sp,
                            color = DroidCueColors.inkSoft,
                        )
                    }
                    is UpdateState.Available -> {
                        Spacer(Modifier.height(10.dp))
                        DividerLine()
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "发现新版本 v${current.release.version}",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = DroidCueColors.ink,
                        )
                        val notes = current.release.notes.trim()
                        if (notes.isNotEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            Text("更新内容", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                            Spacer(Modifier.height(3.dp))
                            Text(
                                notes.take(1200),
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = DroidCueColors.inkSoft,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        val sizeText = current.release.asset.sizeBytes?.let { " · ${formatMb(it)}" }.orEmpty()
                        Text(
                            "安装包：${current.release.asset.name}$sizeText",
                            fontSize = 11.sp,
                            color = DroidCueColors.muted,
                        )
                        Spacer(Modifier.height(8.dp))
                        PrimaryButton(
                            text = "下载更新",
                            onClick = { container.updateManager.downloadUpdate() },
                            modifier = Modifier.fillMaxWidth(),
                            height = 40.dp,
                        )
                    }
                    is UpdateState.Downloading -> {
                        Spacer(Modifier.height(10.dp))
                        DividerLine()
                        Spacer(Modifier.height(10.dp))
                        if (current.bytesTotal > 0L) {
                            val fraction = (current.bytesDone.toFloat() / current.bytesTotal.toFloat()).coerceIn(0f, 1f)
                            val percent = (fraction * 100).toInt()
                            Text(
                                "下载中 $percent%（${formatMb(current.bytesDone)} / ${formatMb(current.bytesTotal)}）",
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = DroidCueColors.inkSoft,
                            )
                            Spacer(Modifier.height(6.dp))
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(DroidCueColors.line),
                            ) {
                                Box(
                                    Modifier
                                        .fillMaxWidth(fraction)
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(DroidCueColors.cue),
                                )
                            }
                        } else {
                            Text("正在下载更新…", fontSize = 12.sp, color = DroidCueColors.inkSoft)
                        }
                    }
                    is UpdateState.Downloaded -> {
                        Spacer(Modifier.height(10.dp))
                        DividerLine()
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "新版本 v${current.release.version} 已下载，点击安装打开系统安装器",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = DroidCueColors.inkSoft,
                        )
                        Spacer(Modifier.height(8.dp))
                        PrimaryButton(
                            text = "安装更新",
                            onClick = {
                                when (val outcome = container.updateManager.installDownloaded()) {
                                    UpdateInstallOutcome.Launched -> vm.showToast("已打开系统安装界面，请按提示确认")
                                    UpdateInstallOutcome.NeedsPermission -> vm.showToast("请允许「安装未知应用」，授权后返回会自动继续安装")
                                    is UpdateInstallOutcome.Failure -> vm.showToast(outcome.message)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            height = 40.dp,
                        )
                        Spacer(Modifier.height(4.dp))
                        SecondaryButton(
                            text = "重新下载",
                            onClick = { container.updateManager.downloadUpdate() },
                            modifier = Modifier.fillMaxWidth(),
                            height = 36.dp,
                        )
                    }
                    is UpdateState.Error -> {
                        Spacer(Modifier.height(10.dp))
                        DividerLine()
                        Spacer(Modifier.height(10.dp))
                        NoticeCard(text = current.message, tone = PillTone.WARN)
                        if (current.release != null) {
                            Spacer(Modifier.height(8.dp))
                            PrimaryButton(
                                text = "重新下载",
                                onClick = { container.updateManager.downloadUpdate() },
                                modifier = Modifier.fillMaxWidth(),
                                height = 40.dp,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                DividerLine()
                Spacer(Modifier.height(10.dp))
                val releaseUrl = when (val current = updateState) {
                    is UpdateState.Available -> current.release.htmlUrl
                    is UpdateState.Downloading -> current.release.htmlUrl
                    is UpdateState.Downloaded -> current.release.htmlUrl
                    is UpdateState.Error -> current.release?.htmlUrl ?: UpdateConfig.RELEASES_PAGE
                    else -> UpdateConfig.RELEASES_PAGE
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SecondaryButton(
                        text = "打开官网",
                        onClick = {
                            if (!openExternalUrl(context, UpdateConfig.WEBSITE_URL)) {
                                vm.showToast("无法打开浏览器")
                            }
                        },
                        modifier = Modifier.weight(1f),
                        height = 36.dp,
                    )
                    SecondaryButton(
                        text = "GitHub Releases",
                        onClick = {
                            if (!openExternalUrl(context, releaseUrl)) {
                                vm.showToast("无法打开浏览器")
                            }
                        },
                        modifier = Modifier.weight(1f),
                        height = 36.dp,
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            PanelTitle("数据与隐私", "无内置统计/遥测；关闭自动备份")
            SectionCard {
                Text("本地保存操作记录、自动化流程快照与脱敏审计；不保存原始音频与默认截图。API Key、MCP Token 与锁屏凭据用 Keystore AES-GCM 加密。", fontSize = 12.sp, lineHeight = 19.sp, color = DroidCueColors.inkSoft)
                Spacer(Modifier.height(10.dp))
                DangerButton(
                    text = "清除所有本地数据",
                    onClick = {
                        val active = container.taskEngine.isBusy || container.workflowRunner.isActive
                        if (active) vm.showToast("请先终止当前任务，再清除本地数据")
                        else showClearConfirm = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    height = 42.dp,
                )
            }
            Spacer(Modifier.height(28.dp))
        }
    }

    LockCredentialSheet(
        visible = showLockSheet,
        vm = vm,
        onDismiss = { showLockSheet = false },
        onSaved = {
            showLockSheet = false
            tick++
            vm.showToast("锁屏凭据已加密保存；请到具体流程中开启「锁屏时自动解锁」")
        },
    )

    fun clearLockCredentialOnly() {
        val busyReason = LockCredentialClearPolicy.busyReason(
            taskBusy = container.taskEngine.isBusy,
            runActive = container.workflowRunner.isActive,
            dataClearFrozen = container.taskEngine.isDataClearFrozen(),
        )
        if (busyReason != null) {
            vm.showToast(busyReason)
            return
        }
        val outcome = LockCredentialClearPolicy.clearCredentialOnlyDetailed(container.lockCredentialManager)
        tick++
        vm.showToast(
            when (outcome) {
                LockCredentialClearOutcome.Cleared -> "已清除锁屏凭据并关闭所有流程的锁屏执行"
                is LockCredentialClearOutcome.Failed -> outcome.message
            }
        )
    }
    val credentialVerifier = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            clearLockCredentialOnly()
        } else {
            vm.showToast("未通过设备凭据验证，未清除锁屏凭据")
        }
    }

    // M19-11: credential clear is separate from full data clear; only removes the lock credential
    // and disables locked workflow execution per FR-S11 (device credential verification + busy).
    DcBottomSheet(
        visible = showCredentialClearConfirm,
        onDismiss = { showCredentialClearConfirm = false },
        title = "清除锁屏凭据？",
    ) {
        NoticeCard(
            text = "仅清除已保存的锁屏凭据，并关闭所有流程的「锁屏时自动解锁」；不会删除任务、自动化流程、运行记录、令牌、证书、离线模型或其他设置。清除前需验证当前设备锁屏凭据。",
            tone = PillTone.WARN,
        )
        Spacer(Modifier.height(14.dp))
        SheetButtonsRow(
            left = { mod ->
                SecondaryButton("取消", onClick = { showCredentialClearConfirm = false }, modifier = mod)
            },
            right = { mod ->
                DangerButton(
                    text = "验证并清除",
                    onClick = {
                        showCredentialClearConfirm = false
                        val busyReason = LockCredentialClearPolicy.busyReason(
                            taskBusy = container.taskEngine.isBusy,
                            runActive = container.workflowRunner.isActive,
                            dataClearFrozen = container.taskEngine.isDataClearFrozen(),
                        )
                        if (busyReason != null) {
                            vm.showToast(busyReason)
                            return@DangerButton
                        }
                        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        val confirmIntent = if (km?.isDeviceSecure == true) {
                            km.createConfirmDeviceCredentialIntent(
                                "验证设备凭据",
                                "清除锁屏凭据前需验证当前设备锁屏",
                            )
                        } else {
                            null
                        }
                        if (confirmIntent != null) {
                            runCatching { credentialVerifier.launch(confirmIntent) }
                                .onFailure {
                                    vm.showToast("无法发起设备凭据验证：${it.message ?: "未知错误"}")
                                }
                        } else {
                            clearLockCredentialOnly()
                        }
                    },
                    modifier = mod,
                    filled = true,
                    height = 44.dp,
                )
            },
        )
    }

    DcBottomSheet(
        visible = showClearConfirm,
        onDismiss = { showClearConfirm = false },
        title = "清除所有本地数据？",
    ) {
        NoticeCard(
            text = "将删除全部操作记录、自动化流程、审计日志、API Key、MCP Token、锁屏凭据、网页控制台访问码/配对会话/证书与本机下载的离线语音模型、离线 OCR 模型，并关闭所有锁屏执行。此操作不可恢复。",
            tone = PillTone.DANGER,
        )
        Spacer(Modifier.height(14.dp))
        SheetButtonsRow(
            left = { mod -> SecondaryButton("取消", onClick = { showClearConfirm = false }, modifier = mod) },
            right = { mod ->
                DangerButton(
                    text = "确认清除",
                    onClick = {
                        // H19-02: re-check busy/clear state at final confirmation (a task/run may
                        // have started after the confirmation sheet opened).
                        if (container.taskEngine.isBusy || container.workflowRunner.isActive) {
                            showClearConfirm = false
                            vm.showToast("请先终止当前任务，再清除本地数据")
                            return@DangerButton
                        }
                        if (container.taskEngine.isDataClearFrozen()) {
                            vm.showToast("数据清除正在进行中，请稍候")
                            return@DangerButton
                        }
                        // M14-01: remote-service stops run inside unified failure handling and
                        // BEFORE the clear transaction; a critical stop failure aborts the clear
                        // (no epoch advance, no DB deletion) while all UI/test/recording cleanup
                        // below still executes.
                        var preflightError: String? = null
                        try {
                            preflightError = container.stopRemoteServicesForDataClear()
                        } catch (t: Throwable) {
                            preflightError = "停止远程服务失败：${t.message ?: t.javaClass.simpleName}"
                        }
                        var clearReceipt: DataClearReceipt? = null
                        var thrownClearError: String? = null
                        if (preflightError == null) {
                            try {
                                // H12-02 residual: explicit discard before the generation advances;
                                // TaskEngine also runs the registered pre-epoch hook under its
                                // write barrier and revokes queued tasks/pending instructions.
                                container.workflowRecorder.discard()
                                container.recordingController.cancel()
                                clearReceipt = container.taskEngine.resetAfterDataCleared()
                            } catch (t: Throwable) {
                                thrownClearError = "清除本地数据失败：${t.message ?: t.javaClass.simpleName}"
                                clearReceipt = DataClearReceipt(cleared = false, error = thrownClearError)
                            }
                        } else {
                            // Aborted clear still releases active segment recording ownership.
                            runCatching { container.recordingController.cancel() }
                        }
                        val receipt = clearReceipt
                        val cleared = receipt?.cleared == true
                        // H12-03/M14-01: all remaining cleanup still runs after any failure so the
                        // UI is not left half-closed; destructive stores are only cleared when the
                        // DB transaction committed (old state stays consistent on failure).
                        runCatching { container.realtimeSessionManager.resetAfterDataCleared() }
                        runCatching { container.voiceFileRecognizer.release() }
                        runCatching { container.recordingController.cancel() }
                        var clearError: String? = preflightError ?: thrownClearError ?: receipt?.error
                        if (cleared) {
                            val cleanupSteps: List<Pair<String, () -> Unit>> = listOf(
                                // H9: clear in-memory MCP idempotency state only after the DB clear
                                // committed so a failed clear keeps old identity/protection intact.
                                "清除 MCP 幂等状态" to { container.mcpServer.clearAllState() },
                                "清除网页证书" to { container.clearWebTls() },
                                "清除锁屏凭据" to { container.lockCredentialManager.clear() },
                                "清除安全存储" to { container.secureStore.clearAll() },
                                "删除离线语音模型" to { container.speechModelManager.delete() },
                                "释放 OCR" to { container.ocrEngine.release() },
                                "删除离线 OCR 模型" to { container.ocrModelManager.delete() },
                                "清除设置" to { container.settingsStore.clearAll() },
                            )
                            cleanupSteps.forEach { (label, action) ->
                                val outcome = runCatching { action() }
                                if (outcome.isFailure && clearError == null) {
                                    val t = outcome.exceptionOrNull()
                                    clearError = "$label 失败：${t?.message ?: t?.javaClass?.simpleName ?: "未知错误"}"
                                }
                            }
                        } else {
                            runCatching { container.ocrEngine.release() }
                        }
                        // M11: cancel any in-flight connection test and invalidate its generation so
                        // late results cannot re-write cleared settings. Runs even on clear failure.
                        runCatching {
                            configGeneration++
                            testJob?.cancel()
                            testJob = null
                        }
                        if (cleared) {
                            // M11: reset in-memory form state so old keys/model cannot be re-saved.
                            providerIndex = 0
                            baseUrl = "https://api.openai.com/v1"
                            model = "gpt-4o-mini"
                            thinkingMode = "off"
                            apiKey = ""
                            testing = false
                            testResult = null
                            realtimeKey = ""
                            realtimeModel = ""
                        } else {
                            testing = false
                            testResult = null
                        }
                        showClearConfirm = false
                        tick++
                        vm.refreshLists()
                        when {
                            preflightError != null -> vm.showToast(
                                "清除已取消：$preflightError".take(160),
                            )
                            receipt == null || !cleared -> vm.showToast(
                                (clearError ?: "清除本地数据失败，本地数据保持不变，可重试").take(160),
                            )
                            clearError != null -> vm.showToast(
                                "本地数据已清除，但部分清理未完成：$clearError".take(160),
                            )
                            else -> vm.showToast("已清除所有本地数据")
                        }
                    },
                    modifier = mod,
                    filled = true,
                    height = 44.dp,
                )
            },
        )
    }
}

@Composable
private fun keyResume(tick: Int) {
    // Reading tick forces recomposition; permission helpers are evaluated on each recomposition.
    @Suppress("UNUSED_VARIABLE") val touched = tick
}

@Composable
private fun PanelTitle(title: String, subtitle: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink, letterSpacing = 0.3.sp)
        Spacer(Modifier.height(3.dp))
        Text(subtitle, fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun DividerLine() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(DroidCueColors.line))
}

@Composable
private fun CheckRow(title: String, subtitle: String, ok: Boolean, action: (() -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                SmallDot(if (ok) DroidCueColors.moss else DroidCueColors.amber)
                Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
            }
            Spacer(Modifier.height(3.dp))
            Text(subtitle, fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
        }
        if (!ok && action != null) {
            SecondaryButton("去设置", onClick = action, height = 36.dp)
        } else if (action != null) {
            TextAction("查看", onClick = action)
        } else {
            Pill(if (ok) "可用" else "待处理", if (ok) PillTone.SUCCESS else PillTone.WARN)
        }
    }
}

private fun notificationSubtitle(
    notificationsOn: Boolean,
    micOn: Boolean,
    speechOn: Boolean,
    offlineVoiceSelected: Boolean,
): String = when {
    !notificationsOn -> "未允许通知，后台任务无法显示进度与「终止操作」"
    !micOn -> "未授予麦克风权限，单轮听写与实时指令不可用"
    !speechOn && offlineVoiceSelected -> "离线语音模型未安装（约 104 MB），点「去设置」定位到下方下载或切换为系统识别"
    !speechOn -> "设备未提供系统语音识别服务，可改用文字或切换离线模型"
    offlineVoiceSelected -> "通知与麦克风可用，离线语音模型已就绪"
    else -> "通知与麦克风可用，系统语音识别可用"
}

private fun openExternalUrl(context: Context, url: String): Boolean = runCatching {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}.isSuccess

private fun formatMb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 100.0) {
        String.format(java.util.Locale.US, "%.0f MB", mb)
    } else {
        String.format(java.util.Locale.US, "%.1f MB", mb)
    }
}

private fun providerToIndex(provider: String): Int = when (provider) {
    "anthropic" -> 1
    "gemini" -> 2
    else -> 0
}

private fun indexToProvider(index: Int): String = when (index) {
    1 -> "anthropic"
    2 -> "gemini"
    else -> "openai"
}

private fun defaultBaseAndModel(provider: String): Pair<String, String> = when (provider) {
    "anthropic" -> ProviderFactory.DEFAULT_ANTHROPIC to "claude-3-5-sonnet-latest"
    "gemini" -> ProviderFactory.DEFAULT_GEMINI to "gemini-2.0-flash"
    else -> ProviderFactory.DEFAULT_OPENAI to "gpt-4o-mini"
}

private fun openSettings(context: Context, intent: Intent) {
    runCatching {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/** M19-11: credential-only clear policy (no full data clear, FR-S11 busy verification guard). */
internal object LockCredentialClearPolicy {
    fun busyReason(taskBusy: Boolean, runActive: Boolean, dataClearFrozen: Boolean): String? = when {
        taskBusy || runActive -> "请先终止当前任务，再清除锁屏凭据"
        dataClearFrozen -> "数据清除正在进行中，请稍候"
        else -> null
    }

    /**
     * N-05: never throws out of a Compose callback. A failed workflow disable keeps the
     * credential and returns a retryable failure instead of claiming all locked runs are off.
     */
    fun clearCredentialOnlyDetailed(manager: LockCredentialManager): LockCredentialClearOutcome =
        runCatching { manager.clear() }.getOrElse { t ->
            val credentialGone = runCatching { !manager.hasCredential() }.getOrDefault(false)
            if (credentialGone) {
                LockCredentialClearOutcome.Failed(
                    code = "locked_runs_disable_unconfirmed",
                    credentialCleared = true,
                    lockedRunsDisabled = false,
                    retryable = true,
                    message = "凭据已清但流程锁屏执行关闭未确认（${t.message ?: "未知错误"}），可重试",
                )
            } else {
                LockCredentialClearOutcome.Failed(
                    code = "credential_clear_failed",
                    credentialCleared = false,
                    lockedRunsDisabled = false,
                    retryable = true,
                    message = "锁屏凭据清除失败（${t.message ?: "未知错误"}），请重试",
                )
            }
        }

    /** Clears only the lock credential and disables every workflow's locked execution. */
    fun clearCredentialOnly(manager: LockCredentialManager): Boolean =
        clearCredentialOnlyDetailed(manager) is LockCredentialClearOutcome.Cleared
}
