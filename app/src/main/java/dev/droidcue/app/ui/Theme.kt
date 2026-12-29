package dev.droidcue.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object DroidCueColors {
    val ink = Color(0xFF22201E)
    val inkSoft = Color(0xFF44403C)
    val paper = Color(0xFFEFEEEB)
    val surface = Color(0xFFF7F6F3)
    val card = Color(0xFFFFFFFF)
    val line = Color(0xFFE0DEDA)
    val lineStrong = Color(0xFFC9C6C0)
    val muted = Color(0xFF77716A)
    val cue = Color(0xFFE4532B)
    val cueStrong = Color(0xFFB93A16)
    val cueSoft = Color(0xFFFBE5DB)
    val marker = Color(0xFFF2CE46)
    val markerSoft = Color(0xFFFBF0C8)
    val moss = Color(0xFF2C7457)
    val mossSoft = Color(0xFFDDEFE5)
    val amber = Color(0xFF96610D)
    val amberSoft = Color(0xFFF8EDD4)
    val danger = Color(0xFFB53831)
    val dangerSoft = Color(0xFFF9E3DF)
    val white = Color(0xFFFFFFFF)
    val black = Color(0xFF0B1618)
    val greyTrack = Color(0xFFCEC9C2)
}

val SerifFamily = FontFamily.Serif
val SansFamily = FontFamily.SansSerif
val MonoFamily = FontFamily.Monospace

val DroidCueTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = SerifFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 40.sp,
        color = DroidCueColors.ink,
    ),
    headlineMedium = TextStyle(
        fontFamily = SerifFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 25.sp,
        lineHeight = 32.sp,
        color = DroidCueColors.ink,
    ),
    titleLarge = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        color = DroidCueColors.ink,
    ),
    titleMedium = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        color = DroidCueColors.ink,
    ),
    bodyLarge = TextStyle(
        fontFamily = SansFamily,
        fontSize = 15.sp,
        lineHeight = 23.sp,
        color = DroidCueColors.ink,
    ),
    bodyMedium = TextStyle(
        fontFamily = SansFamily,
        fontSize = 13.sp,
        lineHeight = 20.sp,
        color = DroidCueColors.ink,
    ),
    bodySmall = TextStyle(
        fontFamily = SansFamily,
        fontSize = 12.sp,
        lineHeight = 18.sp,
        color = DroidCueColors.muted,
    ),
    labelLarge = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
)

@Composable
fun DroidCueTheme(content: @Composable () -> Unit) {
    // The field-console visual system is intentionally light-only.
    @Suppress("UNUSED_VARIABLE")
    val dark = isSystemInDarkTheme()
    val colors = lightColorScheme(
        primary = DroidCueColors.ink,
        onPrimary = DroidCueColors.white,
        primaryContainer = DroidCueColors.paper,
        onPrimaryContainer = DroidCueColors.ink,
        secondary = DroidCueColors.moss,
        onSecondary = DroidCueColors.white,
        secondaryContainer = DroidCueColors.mossSoft,
        onSecondaryContainer = DroidCueColors.moss,
        tertiary = DroidCueColors.cue,
        onTertiary = DroidCueColors.white,
        tertiaryContainer = DroidCueColors.cueSoft,
        onTertiaryContainer = DroidCueColors.cueStrong,
        background = DroidCueColors.surface,
        onBackground = DroidCueColors.ink,
        surface = DroidCueColors.surface,
        onSurface = DroidCueColors.ink,
        surfaceVariant = DroidCueColors.paper,
        onSurfaceVariant = DroidCueColors.inkSoft,
        outline = DroidCueColors.lineStrong,
        outlineVariant = DroidCueColors.line,
        error = DroidCueColors.danger,
        onError = DroidCueColors.white,
        errorContainer = DroidCueColors.dangerSoft,
        onErrorContainer = DroidCueColors.danger,
    )
    MaterialTheme(
        colorScheme = colors,
        typography = DroidCueTypography,
        shapes = androidx.compose.material3.Shapes(
            extraSmall = RoundedCornerShape(8.dp),
            small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(22.dp),
            extraLarge = RoundedCornerShape(28.dp),
        ),
        content = content,
    )
}
