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
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.voice.VoiceMode
import kotlinx.coroutines.delay

@Composable
fun LiveVoiceScreen(
    vm: AppViewModel,
    onOpenRecord: (String) -> Unit,
    onExit: () -> Unit,
) {
    val container = vm.container
    val voice = container.voiceManager.state.collectAsStateWithLifecycle().value
    val task = container.taskEngine.current.collectAsStateWithLifecycle().value
    val recording = container.recordingController.state.collectAsStateWithLifecycle().value
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(task?.status, voice.cancelState) {
        container.voiceManager.updateTaskBackedStatus()
    }
    LaunchedEffect(recording.active, recording.startedAt) {
        if (!recording.active) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(500)
        }
    }
    val recordedMs = if (recording.active) (nowMs - recording.startedAt).coerceAtLeast(0) else 0L
    val stopLiveAndExit: () -> Unit = {
        val saved = container.voiceManager.stopLiveByUser()
        val voiceState = container.voiceManager.state.value
        if (voiceState.cancelState == "persistence_pending") {
            vm.showToast(voiceState.cancelMessage?.takeIf { it.isNotBlank() } ?: "终止任务未持久化，可重试")
        } else if (saved != null) {
            vm.showToast("已保存片段：${saved.title}（${saved.actions.size} 步）")
        }
        onExit()
    }

    BackHandler {
        stopLiveAndExit()
    }

    val activeTask = task?.takeIf { it.isActive }
    val statusPill: Pair<String, PillTone> = when {
        voice.cancelState == "persistence_pending" -> "取消待重试" to PillTone.DANGER
        voice.cancelState == "requested_timeout" -> "取消待确认" to PillTone.WARN
        voice.cancelState == "requested" -> "正在终止" to PillTone.INK
        voice.mode != VoiceMode.LIVE && !voice.ended -> "已结束" to PillTone.NEUTRAL
        voice.error != null -> "已暂停" to PillTone.WARN
        voice.ended -> "已终止" to PillTone.NEUTRAL
        voice.typingPaused -> "输入中" to PillTone.INK
        activeTask?.paused == true -> "已暂停" to PillTone.WARN
        activeTask != null -> "正在执行" to PillTone.INK
        voice.listening -> "正在聆听" to PillTone.CUE
        else -> "正在聆听" to PillTone.CUE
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
            IconButton(onClick = { stopLiveAndExit() }) {
                Icon(Icons.Default.Close, contentDescription = "结束实时指令", tint = DroidCueColors.ink)
            }
            Text(
                "实时指令",
                modifier = Modifier.weight(1f),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = DroidCueColors.ink,
            )
            Pill(statusPill.first, statusPill.second)
            IconButton(onClick = onExit) {
                Icon(
                    Icons.Default.KeyboardArrowDown,
                    contentDescription = "最小化实时指令，继续聆听",
                    tint = DroidCueColors.ink,
                )
            }
            Spacer(Modifier.size(4.dp))
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val typingPaused = voice.typingPaused
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                voice.error != null -> DroidCueColors.amber
                                typingPaused -> DroidCueColors.muted
                                else -> DroidCueColors.cue
                            }
                        )
                )
                Text(
                    when {
                        voice.error != null -> "麦克风已释放 · ${voice.error}"
                        typingPaused -> "语音输入已暂停 · 正在手动输入指令"
                        else -> "麦克风使用中 · 音频不保存 · 设备端识别优先"
                    },
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = if (voice.error != null) DroidCueColors.amber else DroidCueColors.muted,
                )
            }
            Spacer(Modifier.height(20.dp))

            // Streaming transcript area
            if (voice.partial.isNotBlank()) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        voice.partial,
                        fontFamily = SerifFamily,
                        fontSize = 25.sp,
                        lineHeight = 34.sp,
                        fontWeight = FontWeight.Medium,
                        color = DroidCueColors.muted,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Box(
                        Modifier
                            .padding(start = 3.dp, bottom = 5.dp)
                            .size(width = 2.dp, height = 22.dp)
                            .background(DroidCueColors.cue)
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
            if (voice.lines.isEmpty() && voice.partial.isBlank()) {
                Text(
                    "点一下开始，说你想让手机做什么。",
                    fontFamily = SerifFamily,
                    fontSize = 25.sp,
                    lineHeight = 34.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DroidCueColors.ink.copy(alpha = 0.34f),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "例如：打开设置，把亮度调到最高。\n运行中继续说会作为追加指令并入同一条记录。",
                    fontSize = 13.sp,
                    lineHeight = 21.sp,
                    color = DroidCueColors.muted,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    voice.lines.forEach { line -> VoiceLineRow(line) }
                }
            }

            Spacer(Modifier.height(24.dp))
            Text("正在为你操作", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.muted, letterSpacing = 0.4.sp)
            Spacer(Modifier.height(8.dp))
            if (activeTask != null) {
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(DroidCueColors.cue))
                        Text(
                            activeTask.instruction.take(50),
                            modifier = Modifier.weight(1f),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = DroidCueColors.ink,
                            maxLines = 2,
                        )
                        Text("${activeTask.steps.size} 步", fontFamily = MonoFamily, fontSize = 11.sp, color = DroidCueColors.muted)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(activeTask.progress, fontSize = 13.sp, lineHeight = 19.sp, color = DroidCueColors.inkSoft)
                    activeTask.steps.takeLast(3).forEach { step ->
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (step.result == "success") DroidCueColors.moss else DroidCueColors.danger)
                            )
                            Text(
                                step.actionSummary,
                                modifier = Modifier.weight(1f),
                                fontSize = 12.sp,
                                color = DroidCueColors.inkSoft,
                                maxLines = 1,
                            )
                            Text(step.postcheck.take(18), fontFamily = MonoFamily, fontSize = 10.sp, color = DroidCueColors.muted, maxLines = 1)
                        }
                    }
                }
            } else if (voice.cancelState == "persistence_pending") {
                NoticeCard(
                    title = "取消失败 · 尚未持久化",
                    text = (voice.cancelMessage?.takeIf { it.isNotBlank() } ?: "取消尚未持久化，可重试") +
                        "。持久化恢复前不会把任务报告为已终止；可点「终止操作」或下方「重试终止」。",
                    tone = PillTone.DANGER,
                )
                Spacer(Modifier.height(10.dp))
                SecondaryButton(
                    text = "重试终止",
                    onClick = { container.voiceManager.stopTaskFromUi("app_stop") },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (task != null && task.source.wire == "voice") {
                val (label, tone) = statusDisplay(task.status)
                NoticeCard(
                    title = when (task.status) {
                        TaskStatus.SUCCEEDED -> "已完成并回读验证"
                        TaskStatus.DONE_UNVERIFIED -> "已执行"
                        TaskStatus.CANCELLED -> "已终止 · 未执行的后续步骤已跳过"
                        TaskStatus.NEEDS_USER -> "需要你处理"
                        TaskStatus.FAILED -> "执行失败"
                        else -> label
                    },
                    text = when (task.status) {
                        TaskStatus.CANCELLED -> (task.cancelReason?.let { TaskEngine.cancelReasonLabel(it) } ?: "已终止") + "。本次操作已保存为 1 条记录；可以继续说新指令。"
                        TaskStatus.FAILED -> (task.error ?: "执行失败") + "\n可以继续说新指令，或改用语文字任务。"
                        else -> (task.resultSummary ?: task.error ?: "任务已结束") + "\n本次操作已保存为 1 条记录；可以继续说新指令。"
                    },
                    tone = tone,
                )
                Spacer(Modifier.height(10.dp))
                SecondaryButton(
                    text = "查看本次记录",
                    onClick = { onOpenRecord(task.id) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                SectionCard {
                    Text(
                        "等待你的指令。",
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        color = DroidCueColors.muted,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "系统通知栏显示麦克风使用状态与「终止操作」按钮；离开此页不会自动关闭实时指令，点左上角 × 或通知栏结束实时指令才会释放麦克风；关闭时若有录制会自动保存片段。",
                fontSize = 11.sp,
                lineHeight = 17.sp,
                color = DroidCueColors.muted,
            )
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (recording.active) {
                    DangerButton(
                        text = "■ 停止录制",
                        onClick = {
                            val saved = container.recordingController.stop()
                            if (saved != null) {
                                vm.showToast("已保存片段：${saved.title}（${saved.actions.size} 步）")
                            } else {
                                vm.showToast("未录到可转换的步骤")
                            }
                        },
                        modifier = Modifier.weight(1f),
                        filled = true,
                        height = 44.dp,
                    )
                } else {
                    SecondaryButton(
                        text = "● 录制",
                        onClick = {
                            if (!container.recordingController.start("phone")) {
                                vm.showToast("已经在录制中")
                            }
                        },
                        modifier = Modifier.weight(1f),
                        height = 44.dp,
                        textColor = DroidCueColors.cueStrong,
                        borderColor = DroidCueColors.cue,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    if (recording.active) {
                        Text(
                            "${formatMmSs(recordedMs)} · 已录 ${recording.stepCount} 步",
                            fontFamily = MonoFamily,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = DroidCueColors.ink,
                        )
                        Text("录制成功执行的操作，不打断任务", fontSize = 10.sp, color = DroidCueColors.muted)
                    } else {
                        Text("记录执行步骤", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.inkSoft)
                        Text("停止后生成片段，可转为自动化", fontSize = 10.sp, color = DroidCueColors.muted)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            DangerButton(
                text = "终止操作",
                onClick = {
                    if (activeTask != null || voice.cancelState == "persistence_pending") {
                        container.voiceManager.stopTaskFromUi("app_stop")
                    } else {
                        vm.showToast("当前没有正在执行的任务；说「终止操作」只会终止任务，点左上角可退出实时指令")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                filled = true,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "说「终止操作」、点通知栏「终止操作」或返回 DroidCue 都会立即停止",
                modifier = Modifier.fillMaxWidth(),
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = DroidCueColors.muted,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Text(
                "确认卡片也可直接说或输入「允许 / 拒绝」；停止后不再派发动作；原始音频不保存",
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = DroidCueColors.muted,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

private fun formatMmSs(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val minutes = totalSec / 60
    val seconds = totalSec % 60
    return "%02d:%02d".format(minutes, seconds)
}

@Composable
private fun VoiceLineRow(line: VoiceLine) {
    val (label, tone) = when (line.kind) {
        "stop" -> "终止指令" to PillTone.DANGER
        "append" -> "追加指令" to PillTone.INK
        "pause" -> "暂停指令" to PillTone.WARN
        "resume" -> "继续指令" to PillTone.CUE
        "confirm" -> "确认回答" to PillTone.CUE
        else -> "指令" to PillTone.NEUTRAL
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(label, tone)
            if (line.kind == "stop") {
                Text("本地规则命中，不经过模型", fontSize = 11.sp, color = DroidCueColors.muted)
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            line.text,
            fontFamily = SerifFamily,
            fontSize = 23.sp,
            lineHeight = 31.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (line.kind == "stop") DroidCueColors.cueStrong else DroidCueColors.ink,
        )
    }
}
