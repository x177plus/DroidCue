package dev.droidcue.app.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidcue.app.realtime.LiveReceiptPolicy
import dev.droidcue.app.realtime.LiveSessionStatus
import dev.droidcue.app.realtime.RealtimeLine
import dev.droidcue.app.realtime.RealtimeLineRole

@Composable
fun RealtimeLiveScreen(
    vm: AppViewModel,
    onExit: () -> Unit,
    onRestart: () -> Unit,
) {
    val container = vm.container
    val manager = container.realtimeSessionManager
    val state = manager.state.collectAsStateWithLifecycle().value
    // L6: elapsed time comes from the manager's monotonic clock (updated every 500 ms), so system
    // wall-clock changes never distort the Live session timer.
    val elapsedMs = state.elapsedMs

    val stopAndExit: () -> Unit = {
        if (state.isActive) manager.stopByUser()
        onExit()
    }
    BackHandler { stopAndExit() }

    val statusPill: Pair<String, PillTone> = when {
        state.inputPaused && state.status.isActive -> "输入中" to PillTone.INK
        else -> when (state.status) {
            LiveSessionStatus.CONNECTING -> "连接中" to PillTone.CUE
            LiveSessionStatus.ACTIVE -> "进行中" to PillTone.SUCCESS
            LiveSessionStatus.RECONNECTING -> "重连中" to PillTone.WARN
            LiveSessionStatus.ENDED -> "已结束" to PillTone.NEUTRAL
            LiveSessionStatus.FAILED -> "连接失败" to PillTone.DANGER
            LiveSessionStatus.IDLE -> "未开始" to PillTone.NEUTRAL
        }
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
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = stopAndExit) {
                Icon(Icons.Default.Close, contentDescription = "停止并退出实时会话", tint = DroidCueColors.ink)
            }
            Text(
                "实时会话 Live · Beta",
                modifier = Modifier.weight(1f),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = DroidCueColors.ink,
            )
            Pill(statusPill.first, statusPill.second)
            Spacer(Modifier.size(10.dp))
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallDot(
                    when {
                        state.inputPaused -> DroidCueColors.muted
                        state.isActive -> DroidCueColors.cue
                        else -> DroidCueColors.muted
                    },
                    size = 8.dp,
                )
                Text(
                    when {
                        state.inputPaused -> "麦克风已暂停 · 正在手动输入指令"
                        state.isActive -> "麦克风使用中 · 音频不保存 · 画面仅内存上送"
                        state.status == LiveSessionStatus.IDLE -> "未开启"
                        else -> "麦克风已释放 · 会话已断开"
                    },
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = DroidCueColors.muted,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "模型 ${state.model.ifBlank { "—" }} · ${if (state.outputAudio) "语音 AUDIO" else "文本 TEXT"} · 已进行 ${formatLiveElapsed(elapsedMs)}",
                fontFamily = MonoFamily,
                fontSize = 11.sp,
                color = DroidCueColors.muted,
            )
            state.notice?.let { notice ->
                Spacer(Modifier.height(10.dp))
                NoticeCard(text = notice, tone = PillTone.WARN)
            }
            if (state.toolResultUncertain) {
                Spacer(Modifier.height(10.dp))
                NoticeCard(
                    title = "动作结果不确定",
                    text = LiveReceiptPolicy.uncertainNotice(),
                    tone = PillTone.DANGER,
                )
            }
            Spacer(Modifier.height(16.dp))

            if (state.lines.isEmpty() && state.partialUser.isBlank() && state.partialModel.isBlank()) {
                Text(
                    "对着手机说话，Gemini Live 会结合实时屏幕画面回答或操作。",
                    fontFamily = SerifFamily,
                    fontSize = 23.sp,
                    lineHeight = 32.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DroidCueColors.ink.copy(alpha = 0.34f),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "例如：「帮我把 WLAN 打开」「看看当前页面写了什么」。\n操作前的确认会出现在系统悬浮窗/弹窗，60 秒未确认自动拒绝；等待确认时会话保持连接。",
                    fontSize = 13.sp,
                    lineHeight = 21.sp,
                    color = DroidCueColors.muted,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    state.lines.forEach { line -> RealtimeLineRow(line) }
                    if (state.partialUser.isNotBlank()) {
                        PartialRealtimeLine("你 · 识别中", state.partialUser, DroidCueColors.cueStrong)
                    }
                    if (state.partialModel.isNotBlank()) {
                        PartialRealtimeLine("模型 · 生成中", state.partialModel, DroidCueColors.muted)
                    }
                }
            }

            state.toolStatus?.let { toolStatus ->
                Spacer(Modifier.height(14.dp))
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(DroidCueColors.cue))
                        Text(toolStatus, fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.inkSoft)
                    }
                }
            }
            if (state.isActive && state.screenStatus.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(state.screenStatus, fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
            }
            if (!state.isActive && state.status != LiveSessionStatus.CONNECTING) {
                Spacer(Modifier.height(16.dp))
                NoticeCard(
                    title = when (state.status) {
                        LiveSessionStatus.FAILED -> "实时会话失败"
                        LiveSessionStatus.IDLE -> "实时会话未开始"
                        else -> "实时会话已结束"
                    },
                    text = buildString {
                        append(
                            state.endReason?.label
                                ?: when (state.status) {
                                    LiveSessionStatus.FAILED -> "连接失败"
                                    LiveSessionStatus.IDLE -> "会话尚未开始或已退出"
                                    else -> "已结束"
                                }
                        )
                        state.error?.takeIf { it.isNotBlank() }?.let { append("\n").append(it) }
                    },
                    tone = if (state.status == LiveSessionStatus.FAILED) PillTone.DANGER else PillTone.NEUTRAL,
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SecondaryButton("返回首页", onClick = onExit, modifier = Modifier.weight(1f))
                    PrimaryButton("重新开始", onClick = onRestart, modifier = Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(18.dp))
            Text(
                "音频仅内存采集并发送给 Gemini Live，不落盘；截图按节流（约 1 fps 或界面变化时，长边 ≤768）仅在内存上送；微信硬保护、敏感 App、密码/验证码页、FLAG_SECURE 页不发送画面；高风险动作走现有确认流程（悬浮窗/弹窗，60 秒超时拒绝）；悬浮条与通知栏可一键停止；返回 DroidCue 或超过 10 分钟自动结束并断开。",
                fontSize = 11.sp,
                lineHeight = 17.sp,
                color = DroidCueColors.muted,
            )
            Spacer(Modifier.height(20.dp))
        }

        if (state.isActive) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(DroidCueColors.card)
                    .border(1.dp, DroidCueColors.line, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                DangerButton(
                    text = "停止会话",
                    onClick = { manager.stopByUser() },
                    modifier = Modifier.fillMaxWidth(),
                    filled = true,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "悬浮条 / 通知栏「结束会话」与返回 DroidCue 也会立即结束会话并释放麦克风",
                    modifier = Modifier.fillMaxWidth(),
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = DroidCueColors.muted,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

private fun formatLiveElapsed(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val minutes = totalSec / 60
    val seconds = totalSec % 60
    return "%02d:%02d".format(minutes, seconds)
}

@Composable
private fun RealtimeLineRow(line: RealtimeLine) {
    val (label, tone) = when (line.role) {
        RealtimeLineRole.USER -> "你" to PillTone.CUE
        RealtimeLineRole.MODEL -> "模型" to PillTone.INK
        RealtimeLineRole.TOOL -> "工具" to PillTone.NEUTRAL
        RealtimeLineRole.SYSTEM -> "系统" to PillTone.WARN
    }
    Column {
        Pill(label, tone)
        Spacer(Modifier.height(5.dp))
        Text(
            line.text,
            fontFamily = if (line.role == RealtimeLineRole.USER || line.role == RealtimeLineRole.MODEL) SerifFamily else SansFamily,
            fontSize = if (line.role == RealtimeLineRole.TOOL) 12.sp else 20.sp,
            lineHeight = if (line.role == RealtimeLineRole.TOOL) 18.sp else 28.sp,
            fontWeight = if (line.role == RealtimeLineRole.TOOL) FontWeight.Normal else FontWeight.SemiBold,
            color = if (line.role == RealtimeLineRole.TOOL) DroidCueColors.inkSoft else DroidCueColors.ink,
        )
    }
}

@Composable
private fun PartialRealtimeLine(label: String, text: String, color: androidx.compose.ui.graphics.Color) {
    Column {
        Text(label, fontSize = 11.sp, color = DroidCueColors.muted)
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text,
                fontFamily = SerifFamily,
                fontSize = 20.sp,
                lineHeight = 28.sp,
                fontWeight = FontWeight.Medium,
                color = color,
                modifier = Modifier.weight(1f, fill = false),
            )
            Box(
                Modifier
                    .padding(start = 3.dp, bottom = 5.dp)
                    .size(width = 2.dp, height = 18.dp)
                    .background(DroidCueColors.cue),
            )
        }
    }
}
