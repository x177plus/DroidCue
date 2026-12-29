package dev.droidcue.app.ui

import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import dev.droidcue.app.R
import dev.droidcue.app.data.TaskStatus
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

enum class PillTone { SUCCESS, WARN, DANGER, NEUTRAL, CUE, INK }

@Composable
fun Pill(text: String, tone: PillTone = PillTone.NEUTRAL, modifier: Modifier = Modifier) {
    val bg = when (tone) {
        PillTone.SUCCESS -> DroidCueColors.mossSoft
        PillTone.WARN -> DroidCueColors.amberSoft
        PillTone.DANGER -> DroidCueColors.dangerSoft
        PillTone.NEUTRAL -> DroidCueColors.paper
        PillTone.CUE -> DroidCueColors.cueSoft
        PillTone.INK -> DroidCueColors.ink
    }
    val fg = when (tone) {
        PillTone.SUCCESS -> DroidCueColors.moss
        PillTone.WARN -> DroidCueColors.amber
        PillTone.DANGER -> DroidCueColors.danger
        PillTone.NEUTRAL -> DroidCueColors.muted
        PillTone.CUE -> DroidCueColors.cueStrong
        PillTone.INK -> DroidCueColors.white
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(fg)
        )
        Text(
            text = text,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
    )
    }
}

@Composable
fun BrandMark(size: Dp = 30.dp) {
    Image(
        painter = painterResource(R.drawable.ic_brand_logo),
        contentDescription = "DroidCue",
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.24f)),
    )
}

@Composable
fun BrandRow(modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        BrandMark(30.dp)
        Text("DroidCue", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink, letterSpacing = (-0.3).sp)
    }
}

@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 44.dp,
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(13.dp))
            .background(if (enabled) DroidCueColors.ink else DroidCueColors.lineStrong)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = DroidCueColors.white, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 44.dp,
    textColor: Color = DroidCueColors.ink,
    borderColor: Color = DroidCueColors.lineStrong,
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(13.dp))
            .border(1.dp, borderColor, RoundedCornerShape(13.dp))
            .background(DroidCueColors.card)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (enabled) textColor else DroidCueColors.muted.copy(alpha = 0.6f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
fun DangerButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    filled: Boolean = false,
    height: Dp = 48.dp,
) {
    val shape = RoundedCornerShape(13.dp)
    Box(
        modifier = modifier
            .height(height)
            .clip(shape)
            .then(if (filled) Modifier.background(DroidCueColors.danger) else Modifier.border(1.dp, DroidCueColors.danger, shape).background(DroidCueColors.card))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (filled) DroidCueColors.white else DroidCueColors.danger,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
fun TextAction(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, color: Color = DroidCueColors.inkSoft, enabled: Boolean = true) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (enabled) color else DroidCueColors.muted.copy(alpha = 0.5f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun DcSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = modifier.scale(0.88f),
        colors = SwitchDefaults.colors(
            checkedThumbColor = DroidCueColors.white,
            checkedTrackColor = DroidCueColors.moss,
            checkedBorderColor = DroidCueColors.moss,
            uncheckedThumbColor = DroidCueColors.white,
            uncheckedTrackColor = DroidCueColors.greyTrack,
            uncheckedBorderColor = DroidCueColors.greyTrack,
            disabledCheckedTrackColor = DroidCueColors.line,
            disabledUncheckedTrackColor = DroidCueColors.line,
        ),
    )
}

@Composable
fun DcTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    label: String? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 4,
    password: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
    suffix: String? = null,
    imeAction: ImeAction = ImeAction.Default,
    onImeAction: (() -> Unit)? = null,
) {
    var reveal by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        placeholder = { if (placeholder.isNotBlank()) Text(placeholder, color = DroidCueColors.muted.copy(alpha = 0.75f), fontSize = 14.sp) },
        label = label?.let { { Text(it, fontSize = 12.sp) } },
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        shape = RoundedCornerShape(13.dp),
        visualTransformation = if (password && !reveal) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        keyboardActions = if (onImeAction != null) {
            KeyboardActions(
                onDone = { onImeAction?.invoke() },
                onSend = { onImeAction?.invoke() },
                onGo = { onImeAction?.invoke() },
            )
        } else {
            KeyboardActions.Default
        },
        suffix = suffix?.let { { Text(it, color = DroidCueColors.muted, fontSize = 12.sp) } },
        trailingIcon = if (password) {
            {
                TextAction(if (reveal) "隐藏" else "显示", onClick = { reveal = !reveal }, modifier = Modifier.padding(end = 4.dp))
            }
        } else null,
        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp, color = DroidCueColors.ink, lineHeight = 20.sp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = DroidCueColors.ink,
            unfocusedBorderColor = DroidCueColors.lineStrong,
            disabledBorderColor = DroidCueColors.line,
            focusedContainerColor = DroidCueColors.card,
            unfocusedContainerColor = DroidCueColors.card,
            disabledContainerColor = DroidCueColors.paper,
            cursorColor = DroidCueColors.cue,
            focusedTextColor = DroidCueColors.ink,
            unfocusedTextColor = DroidCueColors.ink,
            focusedLabelColor = DroidCueColors.ink,
            unfocusedLabelColor = DroidCueColors.muted,
        ),
    )
}

@Composable
fun SegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(13.dp))
            .background(DroidCueColors.paper)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEachIndexed { index, option ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) DroidCueColors.ink else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(index) }
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    option,
                    color = if (selected) DroidCueColors.white else DroidCueColors.inkSoft,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun Stepper(
    value: Int,
    onValueChange: (Int) -> Unit,
    min: Int,
    max: Int,
    suffix: String = "",
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StepButton("−", enabled = value > min) { onValueChange((value - 1).coerceAtLeast(min)) }
        Text(
            "$value$suffix",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = DroidCueColors.ink,
            modifier = Modifier.width(64.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        StepButton("+", enabled = value < max) { onValueChange((value + 1).coerceAtMost(max)) }
    }
}

@Composable
private fun StepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(11.dp))
            .border(1.dp, DroidCueColors.lineStrong, RoundedCornerShape(11.dp))
            .background(DroidCueColors.card)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 20.sp, color = if (enabled) DroidCueColors.ink else DroidCueColors.lineStrong, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier = modifier, fontSize = 12.sp, color = DroidCueColors.muted, fontWeight = FontWeight.Medium)
}

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    background: Color = DroidCueColors.card,
    border: Color = DroidCueColors.line,
    padding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(background)
            .border(1.dp, border, RoundedCornerShape(18.dp))
            .padding(padding),
        content = content,
    )
}

@Composable
fun ToggleRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .then(
                if (onClick != null) Modifier.clickable(enabled = enabled) { onClick() }
                else Modifier.clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) }
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (enabled) DroidCueColors.ink else DroidCueColors.muted)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, fontSize = 12.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
            }
        }
        DcSwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
fun TopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(54.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = "返回", tint = DroidCueColors.ink)
            }
        } else {
            Spacer(Modifier.width(12.dp))
        }
        Text(
            title,
            modifier = Modifier.weight(1f),
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            color = DroidCueColors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing != null) {
            Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
            Spacer(Modifier.width(8.dp))
        }
    }
}

@Composable
fun DcBottomSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    title: String? = null,
    kicker: String? = null,
    showClose: Boolean = true,
    secure: Boolean = false,
    header: (@Composable RowScope.() -> Unit)? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!visible) return
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
        ),
    ) {
        // Compose measures dialog windows as WRAP_CONTENT. Some ROMs hand back a frame offset
        // below the status bar or taller than the display, which pushes a bottom-aligned sheet
        // half off-screen. Pin the window to the full display and position the sheet inside the
        // window's safe-drawing insets instead of trusting the dialog window bounds.
        PinDialogWindowFullscreen()
        Box(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0x99101C1E))
                    .clickable(onClick = onDismiss)
            )
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
            ) {
                val maxSheetHeight = maxHeight * 0.9f
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .heightIn(max = maxSheetHeight)
                        .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                        .background(DroidCueColors.card),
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
                    if (kicker != null) {
                        Text(kicker, fontSize = 12.sp, color = DroidCueColors.muted, fontWeight = FontWeight.SemiBold, letterSpacing = 0.4.sp)
                        Spacer(Modifier.height(4.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (title != null) {
                            Text(
                                title,
                                modifier = Modifier.weight(1f),
                                fontFamily = SerifFamily,
                                fontSize = 23.sp,
                                lineHeight = 29.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = DroidCueColors.ink,
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        if (header != null) header()
                        if (showClose) {
                            IconButton(onClick = onDismiss) {
                                Icon(Icons.Default.Close, contentDescription = "关闭", tint = DroidCueColors.ink)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(start = 20.dp, end = 20.dp, bottom = if (footer != null) 12.dp else 24.dp),
                ) {
                    content()
                }
                if (footer != null) {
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
                        footer()
                    }
                }
                }
            }
        }
    }
}

/**
 * Pins the host dialog window to the full display (top-start anchored). Compose sizes dialog
 * windows as WRAP_CONTENT, and some ROMs place that frame below the status bar or taller than
 * the display, pushing bottom-aligned dialogs partly off-screen. Full-screen dialog content
 * should call this and position itself against the window's own inset bounds.
 */
@Composable
fun PinDialogWindowFullscreen() {
    val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
    SideEffect {
        dialogWindow?.let { window ->
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            window.attributes = window.attributes.apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }
}

@Composable
fun NoticeCard(
    text: String,
    modifier: Modifier = Modifier,
    tone: PillTone = PillTone.NEUTRAL,
    title: String? = null,
) {
    val bg = when (tone) {
        PillTone.WARN -> DroidCueColors.amberSoft
        PillTone.DANGER -> DroidCueColors.dangerSoft
        PillTone.SUCCESS -> DroidCueColors.mossSoft
        PillTone.CUE -> DroidCueColors.cueSoft
        else -> DroidCueColors.paper
    }
    val fg = when (tone) {
        PillTone.WARN -> DroidCueColors.amber
        PillTone.DANGER -> DroidCueColors.danger
        PillTone.SUCCESS -> DroidCueColors.moss
        PillTone.CUE -> DroidCueColors.cueStrong
        else -> DroidCueColors.inkSoft
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(13.dp))
            .background(bg)
            .padding(horizontal = 13.dp, vertical = 11.dp),
    ) {
        if (title != null) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = fg)
            Spacer(Modifier.height(2.dp))
        }
        Text(text, fontSize = 12.sp, lineHeight = 18.sp, color = fg)
    }
}

@Composable
fun EmptyState(title: String, body: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 40.dp, horizontal = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, fontFamily = SerifFamily, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
        Spacer(Modifier.height(8.dp))
        Text(body, fontSize = 13.sp, lineHeight = 20.sp, color = DroidCueColors.muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@Composable
fun MicGlyph(modifier: Modifier = Modifier, color: Color = DroidCueColors.ink) {
    androidx.compose.foundation.Canvas(modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.35f, h * 0.12f),
            size = Size(w * 0.30f, h * 0.48f),
            cornerRadius = CornerRadius(w * 0.15f, w * 0.15f),
            style = Stroke(width = stroke),
        )
        drawArc(
            color = color,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.22f, h * 0.30f),
            size = Size(w * 0.56f, h * 0.44f),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
        drawLine(color, Offset(w * 0.5f, h * 0.74f), Offset(w * 0.5f, h * 0.9f), stroke, StrokeCap.Round)
        drawLine(color, Offset(w * 0.32f, h * 0.9f), Offset(w * 0.68f, h * 0.9f), stroke, StrokeCap.Round)
    }
}

@Composable
fun WaveGlyph(modifier: Modifier = Modifier, color: Color = DroidCueColors.cue, barCount: Int = 7, barHeightScale: Float = 1f) {
    val heights = listOf(0.34f, 0.66f, 1f, 0.52f, 0.86f, 0.44f, 0.28f)
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        repeat(barCount) { index ->
            val ratio = heights[index % heights.size] * barHeightScale
            Box(
                Modifier
                    .width(3.dp)
                    .height((20.dp * ratio).coerceAtLeast(3.dp))
                    .clip(RoundedCornerShape(999.dp))
                    .background(color)
            )
        }
    }
}

@Composable
fun SmallDot(color: Color, size: Dp = 7.dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(CircleShape).background(color))
}

fun formatClock(millis: Long): String = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(millis))

fun formatDateTime(millis: Long): String = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(millis))

fun formatDuration(ms: Long): String {
    if (ms <= 0) return "0s"
    if (ms < 10_000) {
        val tenths = ((ms + 50) / 100).coerceAtLeast(1)
        return if (tenths % 10L == 0L) "${tenths / 10}s" else "${tenths / 10}.${tenths % 10}s"
    }
    val totalSec = (ms / 1000.0).roundToInt().coerceAtLeast(1)
    val min = totalSec / 60
    val sec = totalSec % 60
    return if (min > 0) "${min}m ${sec}s" else "${sec}s"
}

fun statusDisplay(status: TaskStatus): Pair<String, PillTone> = when (status) {
    TaskStatus.QUEUED -> "排队中" to PillTone.NEUTRAL
    TaskStatus.RUNNING -> "运行中" to PillTone.CUE
    TaskStatus.NEEDS_USER -> "需确认" to PillTone.WARN
    TaskStatus.SUCCEEDED -> "已完成" to PillTone.SUCCESS
    TaskStatus.DONE_UNVERIFIED -> "已执行" to PillTone.SUCCESS
    TaskStatus.FAILED -> "失败" to PillTone.DANGER
    TaskStatus.CANCELLED -> "已终止" to PillTone.NEUTRAL
}

fun dateGroupLabel(millis: Long): String {
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = millis }
    val sameYear = now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
    val sameDay = sameYear && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    if (sameDay) return "今天"
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    if (sameYear && yesterday.get(Calendar.YEAR) == then.get(Calendar.YEAR) && yesterday.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) return "昨天"
    return if (sameYear) SimpleDateFormat("M月d日", Locale.CHINA).format(Date(millis))
    else SimpleDateFormat("yyyy年M月d日", Locale.CHINA).format(Date(millis))
}

@Composable
fun SheetButtonsRow(
    modifier: Modifier = Modifier,
    left: @Composable (Modifier) -> Unit,
    right: @Composable (Modifier) -> Unit,
) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        left(Modifier.weight(1f))
        right(Modifier.weight(1f))
    }
}

@Composable
fun HorizontalChipRow(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
fun ChipButton(text: String, selected: Boolean = false, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(999.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .then(
                if (selected) Modifier.background(DroidCueColors.ink)
                else Modifier.border(1.dp, DroidCueColors.lineStrong, shape).background(DroidCueColors.card)
            )
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(text, color = if (selected) DroidCueColors.white else DroidCueColors.inkSoft, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
