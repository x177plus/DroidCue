package dev.droidcue.app.ui

import android.app.Activity
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.i18n.UiText

@Composable
fun LockCredentialSheet(
    visible: Boolean,
    vm: AppViewModel,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val view = LocalView.current
    DisposableEffect(visible) {
        val window = (view.context as? Activity)?.window
        if (visible) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    if (!visible) return

    var modeIndex by remember { mutableIntStateOf(0) }
    var stage by remember { mutableIntStateOf(0) } // 0 input, 1 confirm
    var pin by remember { mutableStateOf("") }
    var firstPin by remember { mutableStateOf("") }
    val patternState = remember { PatternInputState() }
    var firstPattern by remember { mutableStateOf<List<Int>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }

    fun resetAll() {
        stage = 0
        pin = ""
        firstPin = ""
        patternState.clear()
        firstPattern = emptyList()
        error = null
    }

    fun submitStage() {
        error = null
        val manager = vm.container.lockCredentialManager
        if (modeIndex == 0) {
            val value = pin
            if (value.length !in 4..12) {
                error = "PIN 需为 4–12 位数字"
                return
            }
            if (stage == 0) {
                firstPin = value
                pin = ""
                stage = 1
            } else {
                if (pin != firstPin) {
                    error = "两次输入不一致，已重置，请重新录入"
                    resetAll()
                    return
                }
                val err = manager.save("pin", firstPin)
                if (err != null) error = err else onSaved()
            }
        } else {
            val selected = patternState.selected
            if (selected.size < 4) {
                error = "图案至少连接 4 个点"
                return
            }
            if (stage == 0) {
                firstPattern = selected.toList()
                patternState.clear()
                stage = 1
            } else {
                if (selected.toList() != firstPattern) {
                    error = "两次图案不一致，已重置，请重新录入"
                    resetAll()
                    return
                }
                val err = manager.save("pattern", firstPattern.joinToString(","))
                if (err != null) error = err else onSaved()
            }
        }
    }

    DcBottomSheet(
        visible = visible,
        onDismiss = onDismiss,
        kicker = "锁屏与自动解锁",
        title = if (stage == 0) "录入锁屏凭据" else "再输入一次确认",
        secure = true,
    ) {
        NoticeCard(
            text = "凭据仅在本机用 Android Keystore AES-GCM 加密保存，不发送给模型、电脑或日志；需与当前设备锁屏一致。仅用于你显式开启「锁屏时自动解锁」的本地定时流程。",
            tone = PillTone.WARN,
        )
        Spacer(Modifier.height(12.dp))
        SegmentedControl(
            options = listOf("数字 PIN", "图案手势"),
            selectedIndex = modeIndex,
            onSelect = {
                if (it != modeIndex) {
                    modeIndex = it
                    resetAll()
                }
            },
        )
        Spacer(Modifier.height(14.dp))
        Text(
            if (modeIndex == 0) {
                if (stage == 0) "输入 4–12 位锁屏 PIN" else "再次输入 PIN 确认"
            } else {
                if (stage == 0) "按顺序连接至少 4 个点" else "再次绘制相同图案确认"
            },
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = DroidCueColors.ink,
        )
        Spacer(Modifier.height(12.dp))

        if (modeIndex == 0) {
            Row(
                modifier = Modifier.fillMaxWidth().height(44.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val length = pin.length.coerceAtLeast(4)
                repeat(length) { index ->
                    val filled = index < pin.length
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 5.dp)
                            .size(if (filled) 12.dp else 10.dp)
                            .clip(CircleShape)
                            .then(
                                if (filled) Modifier.background(DroidCueColors.ink)
                                else Modifier.border(1.dp, DroidCueColors.lineStrong, CircleShape)
                            )
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("重输", "0", "⌫"))
                rows.forEach { row ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { key ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(50.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (key.length == 1) DroidCueColors.paper else DroidCueColors.card)
                                    .then(if (key.length > 1) Modifier.border(1.dp, DroidCueColors.line, RoundedCornerShape(14.dp)) else Modifier)
                                    .clickable(role = Role.Button) {
                                        error = null
                                        when (key) {
                                            "重输" -> pin = ""
                                            "⌫" -> if (pin.isNotEmpty()) pin = pin.dropLast(1)
                                            else -> if (pin.length < 12) pin += key
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    key,
                                    fontSize = if (key.length == 1) 20.sp else 13.sp,
                                    fontWeight = if (key.length == 1) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (key.length == 1) DroidCueColors.ink else DroidCueColors.inkSoft,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            PrimaryButton(
                text = if (stage == 0) "下一步" else "确认录入",
                onClick = { submitStage() },
                enabled = pin.length in 4..12,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            PatternInput(state = patternState)
            Spacer(Modifier.height(6.dp))
            Text(
                "已连接 ${patternState.selected.size} 个点 · 按住滑动连接节点",
                modifier = Modifier.fillMaxWidth(),
                fontSize = 12.sp,
                color = DroidCueColors.muted,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton("重输", onClick = { patternState.clear(); error = null }, modifier = Modifier.weight(1f))
                PrimaryButton(
                    text = if (stage == 0) "下一步" else "确认录入",
                    onClick = { submitStage() },
                    enabled = patternState.selected.size >= 4,
                    modifier = Modifier.weight(1.6f),
                )
            }
        }

        if (error != null) {
            Spacer(Modifier.height(10.dp))
            NoticeCard(text = error!!, tone = PillTone.DANGER)
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "录入/更改/清除前建议先确认本机锁屏方式；解锁能力依赖机型，不支持的机型会在执行时明确提示 unlock_unsupported，不会重试。",
            fontSize = 11.sp,
            lineHeight = 17.sp,
            color = DroidCueColors.muted,
        )
        Spacer(Modifier.height(8.dp))
        TextAction("取消", onClick = onDismiss)
    }
}

private class PatternInputState {
    val selected = mutableStateListOf<Int>()
    var dragging by mutableStateOf(false)
    var dragPosition by mutableStateOf<Offset?>(null)

    fun clear() {
        selected.clear()
        dragging = false
        dragPosition = null
    }
}

@Composable
private fun PatternInput(state: PatternInputState) {
    val gridSize = 248.dp
    val textMeasurer = rememberTextMeasurer()
    val labelStyle = remember {
        TextStyle(color = DroidCueColors.white, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
    val selectedCount = state.selected.size
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(gridSize)
                .clip(RoundedCornerShape(22.dp))
                .background(DroidCueColors.paper)
                .semantics { contentDescription = UiText.translate("图案输入网格，已连接 $selectedCount 个点") }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val gridPx = minOf(this@pointerInput.size.width, this@pointerInput.size.height).toFloat()
                        if (gridPx <= 0f) return@awaitEachGesture
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        // A new drag replaces the previous attempt, like the system pattern view.
                        state.selected.clear()
                        state.dragging = true
                        state.dragPosition = down.position
                        PatternGridPolicy.hitNode(down.position.x, down.position.y, gridPx)?.let { start ->
                            PatternGridPolicy.appendNode(state.selected, start)
                        }
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            val position = change.position
                            state.dragPosition = position
                            PatternGridPolicy.hitNode(position.x, position.y, gridPx)?.let { hit ->
                                PatternGridPolicy.appendNode(state.selected, hit)
                            }
                            if (!change.pressed) break
                        }
                        state.dragging = false
                        state.dragPosition = null
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val gridPx = minOf(size.width, size.height)
                val centers = (0..8).map { index ->
                    val point = PatternGridPolicy.nodePoint(index, gridPx)
                    Offset(point.x, point.y)
                }
                val selected = state.selected.toList()
                val strokeWidth = 4.dp.toPx()
                selected.zipWithNext().forEach { (from, to) ->
                    drawLine(
                        color = DroidCueColors.ink,
                        start = centers[from],
                        end = centers[to],
                        strokeWidth = strokeWidth,
                        cap = StrokeCap.Round,
                    )
                }
                if (state.dragging && selected.isNotEmpty()) {
                    val last = centers[selected.last()]
                    drawLine(
                        color = DroidCueColors.ink,
                        start = last,
                        end = state.dragPosition ?: last,
                        strokeWidth = strokeWidth,
                        cap = StrokeCap.Round,
                    )
                }
                val dotRadius = 21.dp.toPx()
                val ringWidth = 1.5.dp.toPx()
                for (index in 0..8) {
                    val center = centers[index]
                    val order = selected.indexOf(index)
                    if (order >= 0) {
                        drawCircle(color = DroidCueColors.ink, radius = dotRadius, center = center)
                        val layout = textMeasurer.measure(AnnotatedString("${order + 1}"), labelStyle)
                        drawText(
                            textLayoutResult = layout,
                            topLeft = Offset(
                                center.x - layout.size.width / 2f,
                                center.y - layout.size.height / 2f,
                            ),
                        )
                    } else {
                        drawCircle(color = DroidCueColors.card, radius = dotRadius, center = center)
                        drawCircle(
                            color = DroidCueColors.lineStrong,
                            radius = dotRadius,
                            center = center,
                            style = Stroke(width = ringWidth),
                        )
                    }
                }
            }
        }
    }
}
