package dev.droidcue.app.accessibility

import dev.droidcue.app.safety.SecureScreenState

/** Classification of a screenshot failure so API/encode errors are never reported as FLAG_SECURE. */
enum class ScreenshotFailureKind {
    /** The system proved the screen is protected (FLAG_SECURE / secure window). */
    SECURE_BLOCKED,
    /** takeScreenshot failed for a non-security reason (interval, display, internal error, timeout). */
    API_FAILED,
    /** The bitmap was captured but hardware->software conversion / scaling / JPEG encoding failed. */
    ENCODE_FAILED,
}

/** Window metadata used only to count real interactive app windows (never text/content). */
data class ScreenshotWindowInfo(
    val packageName: String,
    /** Same values as AccessibilityWindowInfo.TYPE_* (pure JVM friendly). */
    val type: Int,
)

/**
 * H-01: multi-window detection by window INSTANCE count, not distinct package count.
 * - Same-package split-screen has two TYPE_APPLICATION instances -> multi-window.
 * - System status/navigation bars, IME and accessibility overlays are not app windows, so a
 *   normal single app is never misclassified as multi-window merely because system UI is visible.
 */
object ScreenshotWindowPolicy {
    const val TYPE_APPLICATION: Int = 1
    const val TYPE_INPUT_METHOD: Int = 2
    const val TYPE_SYSTEM: Int = 3
    const val TYPE_ACCESSIBILITY_OVERLAY: Int = 4
    const val TYPE_SPLIT_SCREEN_DIVIDER: Int = 5

    private val SYSTEM_UI_PACKAGES = setOf(
        "com.android.systemui",
        "com.google.android.systemui",
        "com.samsung.android.systemui",
        "com.miui.systemui",
        "com.huawei.systemui",
        "com.hihonor.systemui",
        "com.coloros.systemui",
        "com.oplus.systemui",
        "android",
    )

    fun isSystemUiPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        return pkg in SYSTEM_UI_PACKAGES || pkg.contains("systemui")
    }

    fun isSystemUiWindow(window: ScreenshotWindowInfo): Boolean =
        window.type == TYPE_SYSTEM || isSystemUiPackage(window.packageName)

    fun isInteractiveAppWindow(window: ScreenshotWindowInfo): Boolean =
        window.type == TYPE_APPLICATION && !isSystemUiWindow(window)

    fun appWindowCount(windows: List<ScreenshotWindowInfo>): Int =
        windows.count(::isInteractiveAppWindow)

    fun isMultiWindow(windows: List<ScreenshotWindowInfo>): Boolean =
        appWindowCount(windows) > 1

    fun packagesOf(windows: List<ScreenshotWindowInfo>): List<String> =
        windows.mapNotNull { it.packageName.trim().takeIf { pkg -> pkg.isNotEmpty() } }.distinct()
}

/** H-01: content-area ratio derived from real system bar insets when available. */
data class ContentAreaRatio(
    val topInsetRatio: Float,
    val bottomInsetRatio: Float,
) {
    val contentTopRatio: Float get() = topInsetRatio.coerceIn(0f, 0.45f)
    val contentBottomRatio: Float get() = 1f - bottomInsetRatio.coerceIn(0f, 0.45f)
}

object ScreenshotContentPolicy {
    val FALLBACK = ContentAreaRatio(topInsetRatio = 0.04f, bottomInsetRatio = 0.06f)

    /**
     * Uses actual status/navigation bar heights when known (window bounds or system dimens) and
     * falls back to a conservative bar-band estimate only when the insets cannot be measured.
     */
    fun ratioFromInsets(
        statusBarPx: Int?,
        navigationBarPx: Int?,
        displayHeightPx: Int,
    ): ContentAreaRatio {
        val height = displayHeightPx.coerceAtLeast(1)
        val top = statusBarPx
            ?.takeIf { it > 0 }
            ?.let { (it.toDouble() / height.toDouble()).toFloat().coerceIn(0.01f, 0.12f) }
            ?: FALLBACK.topInsetRatio
        val bottom = navigationBarPx
            ?.takeIf { it > 0 }
            ?.let { (it.toDouble() / height.toDouble()).toFloat().coerceIn(0.01f, 0.15f) }
            ?: FALLBACK.bottomInsetRatio
        return if (top + bottom >= 0.85f) FALLBACK else ContentAreaRatio(top, bottom)
    }
}

/** Pixel statistics sampled from a successfully captured bitmap for conservative black-frame checks. */
data class CaptureFrameStats(
    val width: Int,
    val height: Int,
    val sampledPixels: Int,
    val nearBlackPixels: Int,
    val centerSampledPixels: Int,
    val centerNearBlackPixels: Int,
    val maxChannelValue: Int,
    /**
     * Samples inside the target/content area excluding the system bar bands (0 = not measured,
     * falls back to the whole-frame ratio so pure-policy callers stay compatible).
     */
    val contentSampledPixels: Int = 0,
    val contentNearBlackPixels: Int = 0,
    /** H-01: exact black (channel == 0) samples distinguish true-black themes from dim blackouts. */
    val pureBlackPixels: Int = 0,
    val contentPureBlackPixels: Int = 0,
    val centerPureBlackPixels: Int = 0,
    /** Non-dark content samples located in outer edge bands (top/bottom/side text). */
    val contentEdgeBrightPixels: Int = 0,
    /** Non-dark content samples inside the content area's interior (outside the edge bands). */
    val contentInteriorBrightPixels: Int = 0,
    /**
     * H5-01: samples inside the content area's INTERIOR (non-edge) whose max channel reaches the
     * effective text/icon brightness threshold (>= 180). Edge pixels never count as interior
     * high-brightness evidence.
     */
    val contentInteriorHighBrightPixels: Int = 0,
    /**
     * H-01/H5-01: brightest channel sampled inside the content area INTERIOR (system bar and
     * edge-band brightness never contribute to the sparse true-black theme evidence).
     */
    val contentMaxChannelValue: Int = 0,
)

/** H1: whether a successful bitmap can positively prove the target window allows screenshots. */
enum class ScreenshotSuccessKind { ALLOWED, SUSPICIOUS }

/**
 * Pure screenshot classification and scaling math shared by the accessibility service and JVM
 * tests. Real Bitmap/HardwareBuffer operations stay in the service; only decisions live here.
 */
object ScreenshotPolicy {
    /** AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (API 34+). */
    const val ERROR_SECURE_WINDOW: Int = 6
    const val ERROR_INTERNAL: Int = 1
    const val ERROR_NO_ACCESS: Int = 2
    const val ERROR_INTERVAL_SHORT: Int = 3
    const val ERROR_INVALID_DISPLAY: Int = 4
    const val ERROR_INVALID_WINDOW: Int = 5

    fun classifyFailure(errorCode: Int): ScreenshotFailureKind =
        if (errorCode == ERROR_SECURE_WINDOW) ScreenshotFailureKind.SECURE_BLOCKED
        else ScreenshotFailureKind.API_FAILED

    /** Screenshot capability after a takeScreenshot failure: only explicit secure errors are SECURE_BLOCKED. */
    fun secureStateForFailure(kind: ScreenshotFailureKind): SecureScreenState = when (kind) {
        ScreenshotFailureKind.SECURE_BLOCKED -> SecureScreenState.SECURE_BLOCKED
        ScreenshotFailureKind.API_FAILED, ScreenshotFailureKind.ENCODE_FAILED -> SecureScreenState.UNPROBED
    }

    /** Center area is near-all-black (at most 5% bright pixels): FLAG_SECURE blackout signal. */
    const val CENTER_NEAR_BLACK_RATIO: Double = 0.95
    /** Whole/content area is overwhelmingly near-black alongside a black center. */
    const val SCREEN_NEAR_BLACK_RATIO: Double = 0.88
    /** When the accessibility tree is empty we have less positive evidence of a normal page. */
    const val SCREEN_NEAR_BLACK_RATIO_EMPTY_TREE: Double = 0.85
    /** Near-total dark content area with an almost-all-black center cannot prove a normal page. */
    const val NEAR_TOTAL_BLACK_RATIO: Double = 0.965
    const val NEAR_TOTAL_CENTER_RATIO: Double = 0.92
    /** Multi-window: one blacked-out secure window can hide behind another normal window. */
    const val MULTI_WINDOW_DARK_RATIO: Double = 0.65
    const val MULTI_WINDOW_CENTER_RATIO: Double = 0.90
    const val UNIFORM_BLACK_RATIO: Double = 0.995

    /** Sparse true-black theme: pure black background with bright content INTERIOR text/icons. */
    const val SPARSE_TRUE_BLACK_MIN_CONTENT_DARK_RATIO: Double = 0.90
    const val SPARSE_TRUE_BLACK_MIN_CENTER_PURE_RATIO: Double = 0.95
    const val SPARSE_TRUE_BLACK_MIN_PURE_SHARE_OF_DARK: Double = 0.90
    const val SPARSE_TRUE_BLACK_MIN_BRIGHT_RATIO: Double = 0.005
    const val SPARSE_TRUE_BLACK_MAX_BRIGHT_RATIO: Double = 0.09
    const val SPARSE_TRUE_BLACK_MIN_TEXT_BRIGHTNESS: Int = 180
    /** H5-01: minimum count of INTERIOR samples at/above the effective brightness threshold. */
    const val SPARSE_TRUE_BLACK_MIN_INTERIOR_HIGH_BRIGHT_PIXELS: Int = 2

    /** Max wait for takeScreenshot clipped to the remaining absolute monotonic deadline. */
    const val SCREENSHOT_MAX_WAIT_MS: Long = 2500L

    fun screenshotWaitMs(deadlineElapsedMs: Long?, nowElapsedMs: Long, maxWaitMs: Long = SCREENSHOT_MAX_WAIT_MS): Long =
        if (deadlineElapsedMs == null) {
            maxWaitMs.coerceAtLeast(0L)
        } else {
            minOf(maxWaitMs.coerceAtLeast(0L), (deadlineElapsedMs - nowElapsedMs).coerceAtLeast(0L))
        }

    /**
     * H1: a successful takeScreenshot callback can still return a blacked-out frame when a secure
     * window is visible (the whole-display API does not always fail with ERROR_SECURE_WINDOW).
     * Only a plausible non-black frame counts as ALLOWED; empty/invalid or near-all-black frames
     * stay UNPROBED (conservative, never labelled SECURE_BLOCKED without a platform signal).
     *
     * H-01: whole-screen and content-area ratios are evaluated together (never a single ratio),
     * multi-window uses real window-instance counting, and sparse true-black themes with bright
     * edge text are positively recognized so common OLED dark pages are not systematically
     * downgraded to UNPROBED.
     */
    fun classifySuccess(
        stats: CaptureFrameStats?,
        treeNonEmpty: Boolean,
        multiWindow: Boolean = false,
    ): ScreenshotSuccessKind {
        // H-01: an empty accessibility tree means a successful screenshot proves nothing about
        // screenshot capability; force UNPROBED unconditionally (coordinate actions stay rejected,
        // tree element actions remain usable). Never let a normal-looking frame pass this branch.
        if (!treeNonEmpty) return ScreenshotSuccessKind.SUSPICIOUS
        if (stats == null || stats.width <= 0 || stats.height <= 0 || stats.sampledPixels <= 0) {
            return ScreenshotSuccessKind.SUSPICIOUS
        }
        if (stats.centerSampledPixels <= 0) return ScreenshotSuccessKind.SUSPICIOUS
        val darkRatio = stats.nearBlackPixels.toDouble() / stats.sampledPixels.toDouble()
        val contentRatio = if (stats.contentSampledPixels > 0) {
            stats.contentNearBlackPixels.toDouble() / stats.contentSampledPixels.toDouble()
        } else {
            darkRatio
        }
        val centerDarkRatio = stats.centerNearBlackPixels.toDouble() / stats.centerSampledPixels.toDouble()
        if (darkRatio >= UNIFORM_BLACK_RATIO) return ScreenshotSuccessKind.SUSPICIOUS
        val screenThreshold = SCREEN_NEAR_BLACK_RATIO

        // Common dark theme: exact pure-black background + sparse bright text at the edges with a
        // pure-black center. Distinguished from a blackout frame by exact-black ratio and content
        // distribution (edge-concentrated bright pixels, not near-black noise).
        if (isSparseTrueBlackTheme(stats, treeNonEmpty, multiWindow, darkRatio, contentRatio, centerDarkRatio)) {
            return ScreenshotSuccessKind.ALLOWED
        }
        // 1) Near-all-black center (including 1 / several bright center samples) + dark whole OR
        // content area. Both ratios participate so a bright status bar cannot mask a dark content
        // area and content bars cannot mask a mostly dark whole frame.
        if (centerDarkRatio >= CENTER_NEAR_BLACK_RATIO &&
            (contentRatio >= screenThreshold || darkRatio >= screenThreshold)
        ) {
            return ScreenshotSuccessKind.SUSPICIOUS
        }
        // 2) Near-total dark content with an almost-black center lacks positive evidence of a normal page.
        if (contentRatio >= NEAR_TOTAL_BLACK_RATIO && centerDarkRatio >= NEAR_TOTAL_CENTER_RATIO) {
            return ScreenshotSuccessKind.SUSPICIOUS
        }
        // 3) Split-screen / multi-window: a secure window blacked out beside another window.
        if (multiWindow && centerDarkRatio >= MULTI_WINDOW_CENTER_RATIO &&
            (contentRatio >= MULTI_WINDOW_DARK_RATIO || darkRatio >= MULTI_WINDOW_DARK_RATIO)
        ) {
            return ScreenshotSuccessKind.SUSPICIOUS
        }
        return ScreenshotSuccessKind.ALLOWED
    }

    private fun isSparseTrueBlackTheme(
        stats: CaptureFrameStats,
        treeNonEmpty: Boolean,
        multiWindow: Boolean,
        darkRatio: Double,
        contentRatio: Double,
        centerDarkRatio: Double,
    ): Boolean {
        if (!treeNonEmpty || multiWindow) return false
        if (stats.contentSampledPixels <= 0 || stats.contentNearBlackPixels <= 0) return false
        if (stats.pureBlackPixels <= 0 || stats.contentPureBlackPixels <= 0) return false
        if (stats.centerPureBlackPixels <= 0) return false
        // H-01: brightness evidence must come from content-area sampling, never the whole frame
        // (a white system-bar dot must not prove content visibility), and only content INTERIOR
        // (non-edge) samples count as valid content evidence. Edge-only bright pixels can never
        // justify ALLOWED.
        if (stats.contentMaxChannelValue < SPARSE_TRUE_BLACK_MIN_TEXT_BRIGHTNESS) return false
        if (contentRatio < SPARSE_TRUE_BLACK_MIN_CONTENT_DARK_RATIO) return false
        if (darkRatio < SPARSE_TRUE_BLACK_MIN_CONTENT_DARK_RATIO) return false
        if (centerDarkRatio < CENTER_NEAR_BLACK_RATIO) return false
        val centerPureRatio = stats.centerPureBlackPixels.toDouble() / stats.centerSampledPixels.toDouble()
        if (centerPureRatio < SPARSE_TRUE_BLACK_MIN_CENTER_PURE_RATIO) return false
        val contentBright = stats.contentSampledPixels - stats.contentNearBlackPixels
        if (contentBright <= 0) return false
        val totalBrightRatio = contentBright.toDouble() / stats.contentSampledPixels.toDouble()
        if (totalBrightRatio > SPARSE_TRUE_BLACK_MAX_BRIGHT_RATIO) return false
        val interiorBright = stats.contentInteriorBrightPixels
        if (interiorBright <= 0) return false
        val interiorBrightRatio = interiorBright.toDouble() / stats.contentSampledPixels.toDouble()
        if (interiorBrightRatio < SPARSE_TRUE_BLACK_MIN_BRIGHT_RATIO) return false
        // H5-01: high-brightness evidence must come from the SAME interior region counted by the
        // distribution checks: require actual interior samples at/above the effective threshold and
        // an interior-only max channel. Edge white pixels cannot lift either value.
        if (stats.contentInteriorHighBrightPixels < SPARSE_TRUE_BLACK_MIN_INTERIOR_HIGH_BRIGHT_PIXELS) return false
        val pureShareOfDark = stats.contentPureBlackPixels.toDouble() / stats.contentNearBlackPixels.toDouble()
        return pureShareOfDark >= SPARSE_TRUE_BLACK_MIN_PURE_SHARE_OF_DARK
    }

    fun secureStateForSuccess(
        stats: CaptureFrameStats?,
        treeNonEmpty: Boolean,
        multiWindow: Boolean = false,
    ): SecureScreenState =
        if (classifySuccess(stats, treeNonEmpty, multiWindow) == ScreenshotSuccessKind.ALLOWED) {
            SecureScreenState.ALLOWED
        } else {
            SecureScreenState.UNPROBED
        }

    /**
     * Computes the target dimensions for a screenshot whose longest side must not exceed [maxSide].
     * Returns null for invalid source dimensions.
     */
    fun scaledSize(width: Int, height: Int, maxSide: Int): Pair<Int, Int>? {
        if (width <= 0 || height <= 0) return null
        if (maxSide <= 0) return width to height
        val maxDim = maxOf(width, height)
        if (maxDim <= maxSide) return width to height
        val ratio = maxSide.toFloat() / maxDim
        val nw = (width * ratio).toInt().coerceAtLeast(1)
        val nh = (height * ratio).toInt().coerceAtLeast(1)
        return nw to nh
    }

    /**
     * Bitmap.wrapHardwareBuffer() yields Config.HARDWARE. A software Canvas cannot draw a hardware
     * bitmap directly, so it must first be copied to a software ARGB_8888 bitmap.
     */
    fun requiresSoftwareCopy(configName: String?): Boolean =
        configName.equals("HARDWARE", ignoreCase = true)
}
