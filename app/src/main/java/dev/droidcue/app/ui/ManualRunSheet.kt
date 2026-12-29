package dev.droidcue.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.WorkflowDefinition

@Composable
fun ManualRunSheet(
    visible: Boolean,
    workflow: WorkflowDefinition?,
    defaultMode: String = "once",
    defaultCount: Int = 3,
    sourceNote: String,
    onDismiss: () -> Unit,
    onStart: (ManualRepeatSpec) -> Unit,
) {
    if (workflow == null) return
    val initialIndex = when (defaultMode) {
        "count" -> 1
        "until" -> 2
        else -> 0
    }
    var modeIndex by remember(workflow.id, visible) { mutableIntStateOf(initialIndex) }
    var count by remember(workflow.id, visible) { mutableIntStateOf(defaultCount.coerceIn(1, 50)) }
    var featureType by remember(workflow.id, visible) { mutableIntStateOf(0) }
    var featureText by remember(workflow.id, visible) { mutableStateOf("") }
    var maxIterations by remember(workflow.id, visible) { mutableIntStateOf(10) }
    var timeoutSec by remember(workflow.id, visible) { mutableIntStateOf(30) }
    var intervalMs by remember(workflow.id, visible) { mutableIntStateOf(500) }
    var error by remember(workflow.id, visible) { mutableStateOf<String?>(null) }

    DcBottomSheet(
        visible = visible,
        onDismiss = onDismiss,
        kicker = "手动执行 · 非自动化",
        title = "执行「${workflow.name}」",
    ) {
        Text(
            sourceNote,
            fontSize = 12.sp,
            lineHeight = 19.sp,
            color = DroidCueColors.muted,
        )
        Spacer(Modifier.height(14.dp))
        SegmentedControl(
            options = listOf("执行一次", "固定次数", "直到特征出现"),
            selectedIndex = modeIndex,
            onSelect = { modeIndex = it; error = null },
        )
        Spacer(Modifier.height(14.dp))
        when (modeIndex) {
            0 -> NoticeCard(
                text = "按当前保存的流程立即重放 1 次，完成后生成 1 条运行记录；流程保持原有启用状态。",
                tone = PillTone.NEUTRAL,
            )
            1 -> {
                FieldLabel("总执行次数")
                Spacer(Modifier.height(6.dp))
                Stepper(value = count, onValueChange = { count = it }, min = 1, max = 50, suffix = " 次")
                Spacer(Modifier.height(8.dp))
                Text(
                    "连续执行完整流程 $count 轮；每轮迭代写入同一条手动运行记录，全部完成后结束。",
                    fontSize = 12.sp,
                    lineHeight = 19.sp,
                    color = DroidCueColors.muted,
                )
            }
            else -> {
                FieldLabel("特征类型")
                Spacer(Modifier.height(6.dp))
                SegmentedControl(
                    options = listOf("可见文本", "元素存在", "元素已选中"),
                    selectedIndex = featureType,
                    onSelect = { featureType = it },
                )
                Spacer(Modifier.height(12.dp))
                FieldLabel("特征文本 / 选择器文本")
                Spacer(Modifier.height(6.dp))
                DcTextField(
                    value = featureText,
                    onValueChange = { featureText = it; error = null },
                    placeholder = "例如：已开启",
                )
                Spacer(Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f)) {
                        FieldLabel("最多尝试")
                        Spacer(Modifier.height(6.dp))
                        Stepper(value = maxIterations, onValueChange = { maxIterations = it }, min = 1, max = 50)
                    }
                    Column(Modifier.weight(1f)) {
                        FieldLabel("间隔 ms")
                        Spacer(Modifier.height(6.dp))
                        Stepper(value = intervalMs, onValueChange = { intervalMs = it }, min = 100, max = 10_000)
                    }
                }
                Spacer(Modifier.height(12.dp))
                FieldLabel("超时（秒）")
                Spacer(Modifier.height(6.dp))
                Stepper(value = timeoutSec, onValueChange = { timeoutSec = it }, min = 1, max = 300, suffix = " 秒")
                Spacer(Modifier.height(8.dp))
                Text(
                    "先检查特征，未出现才执行一轮；每轮结束后复查，出现即停止并继续后续步骤；超时或达上限按失败结束。",
                    fontSize = 12.sp,
                    lineHeight = 19.sp,
                    color = DroidCueColors.muted,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        NoticeCard(
            text = "手动执行只使用当前已解锁屏幕；若设备已锁屏会提示你先解锁，不会调用锁屏自动解锁。每次/每轮高风险动作仍需手动确认；通知栏、页内按钮或返回本应用可随时停止。",
            tone = PillTone.WARN,
        )
        if (error != null) {
            Spacer(Modifier.height(10.dp))
            NoticeCard(text = error!!, tone = PillTone.DANGER)
        }
        Spacer(Modifier.height(16.dp))
        SheetButtonsRow(
            left = { mod ->
                SecondaryButton("取消", onClick = onDismiss, modifier = mod)
            },
            right = { mod ->
                PrimaryButton(
                    text = "开始执行",
                    onClick = {
                        if (modeIndex == 2 && featureText.trim().isBlank()) {
                            error = "「直到特征出现」必须填写特征文本或选择器文本"
                            return@PrimaryButton
                        }
                        val mode = when (modeIndex) {
                            0 -> "once"
                            1 -> "count"
                            else -> "until"
                        }
                        val feature = if (mode == "until") {
                            Feature(
                                type = when (featureType) {
                                    0 -> "visible_text"
                                    1 -> "element_exists"
                                    else -> "checked"
                                },
                                text = featureText.trim(),
                            )
                        } else null
                        onStart(
                            ManualRepeatSpec(
                                mode = mode,
                                count = count,
                                until = feature,
                                maxIterations = maxIterations,
                                timeoutMs = timeoutSec * 1000L,
                                intervalMs = intervalMs.toLong(),
                            )
                        )
                    },
                    modifier = mod,
                )
            },
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "本次运行不创建、不启用定时自动化，也不修改流程模板。",
            modifier = Modifier.fillMaxWidth(),
            fontSize = 11.sp,
            color = DroidCueColors.muted,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}
