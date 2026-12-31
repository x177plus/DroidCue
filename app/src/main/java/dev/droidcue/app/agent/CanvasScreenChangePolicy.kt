package dev.droidcue.app.agent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Verifies a single canvas/game action where the accessibility tree never changes when a popup
 * closes. Pre/post screenshots are downscaled to a grayscale grid and compared with three
 * signals instead of a coarse global ratio:
 *
 * 1. localized change around the tapped point (closing a small X icon/popup changes the pixels
 *    right around the tap even when the popup covers < 1% of the screen);
 * 2. compact connected-component area (a dismissed popup is one contiguous blob, not scattered
 *    noise);
 * 3. two-frame confirmation: when the screen keeps changing between the post-action frame and a
 *    short later confirmation frame, a continuously animated/video canvas is reported as
 *    [CanvasVisualChange.ANIMATED_AMBIGUOUS] instead of claiming the tap worked. A change that
 *    appears only in the later frame is a delayed hit, not a miss to retry.
 */
enum class CanvasVisualChange {
    NOT_CHANGED,
    CHANGED,
    ANIMATED_AMBIGUOUS,
}

data class CanvasVisualChangeResult(
    val change: CanvasVisualChange,
    val reason: String,
    val changedRatio: Float,
    val meanDelta: Float,
    val localChangedRatio: Float? = null,
    val localMeanDelta: Float? = null,
    val largestComponentRatio: Float = 0f,
)

object CanvasScreenChangePolicy {
    internal const val GRID_WIDTH = 128
    internal const val GRID_HEIGHT = 72
    internal const val CELL_COUNT = GRID_WIDTH * GRID_HEIGHT
    const val CELL_DELTA = 24

    /** Minimum connected changed blob (fraction of all cells) to count as an object change. */
    const val MIN_COMPONENT_AREA_RATIO = 0.0015f
    /** Compact change covering at least this fraction of the frame counts even without a click. */
    const val COMPACT_CHANGE_RATIO_THRESHOLD = 0.005f
    /** Larger global change must still be one dominant blob to count as a real change. */
    const val GLOBAL_CHANGED_RATIO_THRESHOLD = 0.015f
    const val COMPACT_DOMINANCE_THRESHOLD = 0.35f
    /** Click neighborhood radius, as a fraction of each grid dimension. */
    const val LOCAL_RADIUS_RATIO = 0.08f
    const val LOCAL_CHANGED_RATIO_THRESHOLD = 0.06f
    const val LOCAL_MEAN_DELTA_THRESHOLD = 6.0f
    const val LOCAL_CONCENTRATION_FACTOR = 2.0f
    /** Diffuse change above this fraction of the frame is treated as animation/noise. */
    const val ANIMATED_SPREAD_RATIO = 0.04f
    /** Short delay before the confirmation frame used to separate animation from a real change. */
    const val CONFIRMATION_DELAY_MS = 140L

    /** Returns null when either screenshot is missing or cannot be decoded. */
    fun hasSignificantVisualChange(
        beforeBase64: String?,
        afterBase64: String?,
    ): Boolean? = classify(beforeBase64, afterBase64)?.let { it.change == CanvasVisualChange.CHANGED }

    fun classify(
        beforeBase64: String?,
        afterBase64: String?,
        clickX: Double? = null,
        clickY: Double? = null,
    ): CanvasVisualChangeResult? {
        if (beforeBase64.isNullOrBlank() || afterBase64.isNullOrBlank()) return null
        val before = decodeGrayGrid(beforeBase64) ?: return null
        val after = decodeGrayGrid(afterBase64) ?: return null
        return classify(before, after, clickX, clickY)
    }

    internal fun classify(
        beforeGray: IntArray,
        afterGray: IntArray,
        clickX: Double? = null,
        clickY: Double? = null,
    ): CanvasVisualChangeResult {
        if (beforeGray.isEmpty() || beforeGray.size != afterGray.size) {
            return CanvasVisualChangeResult(CanvasVisualChange.NOT_CHANGED, "invalid_grid", 0f, 0f)
        }
        val total = beforeGray.size
        val localWindow = localWindow(clickX, clickY)
        var totalDelta = 0L
        var changedCells = 0
        var localDelta = 0L
        var localChanged = 0
        var localCells = 0
        val changedMask = BooleanArray(total)
        for (index in beforeGray.indices) {
            val delta = abs(beforeGray[index] - afterGray[index])
            totalDelta += delta
            val changed = delta > CELL_DELTA
            if (changed) {
                changedCells++
                changedMask[index] = true
            }
            if (localWindow != null && localWindow.contains(index)) {
                localCells++
                localDelta += delta
                if (changed) localChanged++
            }
        }
        val meanDelta = totalDelta.toFloat() / total
        val changedRatio = changedCells.toFloat() / total
        if (changedCells == 0) {
            return CanvasVisualChangeResult(
                CanvasVisualChange.NOT_CHANGED,
                "no_change",
                changedRatio,
                meanDelta,
                localChangedRatio = if (localCells > 0) 0f else null,
                localMeanDelta = if (localCells > 0) 0f else null,
            )
        }
        val largestComponent = largestConnectedComponent(changedMask, GRID_WIDTH, GRID_HEIGHT)
        val largestRatio = largestComponent.toFloat() / changedCells
        val minComponentCells = ceil(total * MIN_COMPONENT_AREA_RATIO).toInt().coerceAtLeast(6)
        val localChangedRatio = if (localCells > 0) localChanged.toFloat() / localCells else null
        val localMeanDelta = if (localCells > 0) localDelta.toFloat() / localCells else null
        val outsideCells = total - localCells
        val outsideMean = if (outsideCells > 0 && localWindow != null) {
            (totalDelta - localDelta).toFloat() / outsideCells
        } else {
            meanDelta
        }
        if (localWindow != null && localChangedRatio != null && localMeanDelta != null) {
            val localized = localMeanDelta >= outsideMean * LOCAL_CONCENTRATION_FACTOR + 2.0f
            val strongLocal = localChangedRatio >= LOCAL_CHANGED_RATIO_THRESHOLD ||
                (localMeanDelta >= LOCAL_MEAN_DELTA_THRESHOLD && localChanged >= 2)
            if (strongLocal && localized && largestComponent >= minComponentCells) {
                return CanvasVisualChangeResult(
                    CanvasVisualChange.CHANGED,
                    "local_compact",
                    changedRatio,
                    meanDelta,
                    localChangedRatio,
                    localMeanDelta,
                    largestRatio,
                )
            }
        }
        val compactDominant = largestComponent >= minComponentCells &&
            largestRatio >= COMPACT_DOMINANCE_THRESHOLD
        if (compactDominant &&
            (changedRatio >= COMPACT_CHANGE_RATIO_THRESHOLD ||
                (changedRatio >= GLOBAL_CHANGED_RATIO_THRESHOLD && largestRatio >= COMPACT_DOMINANCE_THRESHOLD))
        ) {
            return CanvasVisualChangeResult(
                CanvasVisualChange.CHANGED,
                "global_compact",
                changedRatio,
                meanDelta,
                localChangedRatio,
                localMeanDelta,
                largestRatio,
            )
        }
        val diffuse = changedRatio >= ANIMATED_SPREAD_RATIO ||
            (localChangedRatio != null && localChangedRatio >= 0.10f && !compactDominant) ||
            (localMeanDelta != null && localMeanDelta >= LOCAL_MEAN_DELTA_THRESHOLD &&
                outsideMean > 0f && localMeanDelta < outsideMean * LOCAL_CONCENTRATION_FACTOR + 2.0f)
        if (diffuse) {
            return CanvasVisualChangeResult(
                CanvasVisualChange.ANIMATED_AMBIGUOUS,
                "diffuse_or_animated",
                changedRatio,
                meanDelta,
                localChangedRatio,
                localMeanDelta,
                largestRatio,
            )
        }
        return CanvasVisualChangeResult(
            CanvasVisualChange.NOT_CHANGED,
            "below_threshold",
            changedRatio,
            meanDelta,
            localChangedRatio,
            localMeanDelta,
            largestRatio,
        )
    }

    /**
     * Two-frame confirmation: compares before -> after (first) and after -> later (confirmation).
     * - changed then stable -> CHANGED (real effect)
     * - still changing -> ANIMATED_AMBIGUOUS (persistent animation / video; do not retry or claim success)
     * - unchanged then changed later with a net compact change -> CHANGED (delayed hit; never retry)
     */
    fun classifyWithConfirmation(
        beforeGray: IntArray,
        afterGray: IntArray,
        laterGray: IntArray,
        clickX: Double? = null,
        clickY: Double? = null,
    ): CanvasVisualChangeResult {
        val first = classify(beforeGray, afterGray, clickX, clickY)
        val second = classify(afterGray, laterGray, clickX, clickY)
        return when {
            first.change == CanvasVisualChange.CHANGED && second.change == CanvasVisualChange.NOT_CHANGED ->
                first.copy(reason = "${first.reason}+confirmed")
            first.change == CanvasVisualChange.CHANGED && second.change != CanvasVisualChange.NOT_CHANGED ->
                first.copy(change = CanvasVisualChange.ANIMATED_AMBIGUOUS, reason = "persistent_animation")
            first.change == CanvasVisualChange.NOT_CHANGED && second.change == CanvasVisualChange.NOT_CHANGED ->
                first.copy(reason = "no_change")
            first.change == CanvasVisualChange.NOT_CHANGED && second.change == CanvasVisualChange.CHANGED -> {
                val net = classify(beforeGray, laterGray, clickX, clickY)
                if (net.change == CanvasVisualChange.CHANGED) {
                    net.copy(reason = "delayed_${net.reason}")
                } else {
                    first.copy(change = CanvasVisualChange.ANIMATED_AMBIGUOUS, reason = "moving_screen")
                }
            }
            first.change == CanvasVisualChange.NOT_CHANGED && second.change == CanvasVisualChange.ANIMATED_AMBIGUOUS ->
                first.copy(change = CanvasVisualChange.ANIMATED_AMBIGUOUS, reason = "screen_animation")
            first.change == CanvasVisualChange.ANIMATED_AMBIGUOUS && second.change == CanvasVisualChange.NOT_CHANGED -> {
                val net = classify(beforeGray, laterGray, clickX, clickY)
                when (net.change) {
                    CanvasVisualChange.CHANGED -> net.copy(reason = "settled_${net.reason}")
                    CanvasVisualChange.NOT_CHANGED -> first.copy(
                        change = CanvasVisualChange.NOT_CHANGED,
                        reason = "animation_stopped_unchanged",
                    )
                    CanvasVisualChange.ANIMATED_AMBIGUOUS -> first
                }
            }
            else -> first.copy(change = CanvasVisualChange.ANIMATED_AMBIGUOUS, reason = "persistent_animation")
        }
    }

    fun classifyWithConfirmation(
        beforeBase64: String?,
        afterBase64: String?,
        laterBase64: String?,
        clickX: Double? = null,
        clickY: Double? = null,
    ): CanvasVisualChangeResult? {
        if (beforeBase64.isNullOrBlank() || afterBase64.isNullOrBlank() || laterBase64.isNullOrBlank()) return null
        val before = decodeGrayGrid(beforeBase64) ?: return null
        val after = decodeGrayGrid(afterBase64) ?: return null
        val later = decodeGrayGrid(laterBase64) ?: return null
        return classifyWithConfirmation(before, after, later, clickX, clickY)
    }

    internal const val STATE_GRID_WIDTH = 16
    internal const val STATE_GRID_HEIGHT = 9
    private const val STATE_GRADIENT_THRESHOLD = 12
    private const val POINT_SIG_COLS = 4
    private const val POINT_SIG_ROWS = 4
    private const val POINT_SIG_QUANT = 16

    /**
     * Compact visual-state identity for canvas exploration-tree nodes. Thresholded horizontal /
     * vertical gradients between 8x8 block means of the 128x72 gray grid: small compression or
     * animation noise (below CELL_DELTA) does not flip bits, while a confirmed visual change
     * almost always produces a different signature. Null when the screenshot is missing or
     * undecodable (callers must treat the visual state as unknown, not as unchanged).
     */
    fun visualSignature(base64: String?): String? {
        if (base64.isNullOrBlank()) return null
        val gray = decodeGrayGrid(base64) ?: return null
        return visualSignature(gray)
    }

    internal fun visualSignature(gray: IntArray): String? {
        if (gray.size != CELL_COUNT) return null
        val means = blockMeans(gray, STATE_GRID_WIDTH, STATE_GRID_HEIGHT)
        val bits = StringBuilder(STATE_GRID_WIDTH * STATE_GRID_HEIGHT * 2)
        for (row in 0 until STATE_GRID_HEIGHT) {
            for (col in 0 until STATE_GRID_WIDTH - 1) {
                val diff = means[row * STATE_GRID_WIDTH + col + 1] - means[row * STATE_GRID_WIDTH + col]
                bits.append(if (diff > STATE_GRADIENT_THRESHOLD) '1' else '0')
            }
        }
        for (row in 0 until STATE_GRID_HEIGHT - 1) {
            for (col in 0 until STATE_GRID_WIDTH) {
                val diff = means[(row + 1) * STATE_GRID_WIDTH + col] - means[row * STATE_GRID_WIDTH + col]
                bits.append(if (diff > STATE_GRADIENT_THRESHOLD) '1' else '0')
            }
        }
        return bitsToHex(bits)
    }

    /**
     * Compact pixel-free signature of the screen region around a normalized action point
     * (tap point / swipe midpoint): 4x4 quantized block means of the local click window -> 16 hex
     * chars. Distinguishes different screen content at the same coordinates without storing any
     * screenshot or crop pixels in the DB / memory card.
     */
    fun pointSignature(base64: String?, x: Double?, y: Double?): String? {
        if (base64.isNullOrBlank() || x == null || y == null || !x.isFinite() || !y.isFinite()) return null
        val gray = decodeGrayGrid(base64) ?: return null
        return pointSignature(gray, x, y)
    }

    internal fun pointSignature(gray: IntArray, x: Double, y: Double): String? {
        if (gray.size != CELL_COUNT) return null
        val window = localWindow(x, y) ?: return null
        val cols = window.right - window.left + 1
        val rows = window.bottom - window.top + 1
        if (cols <= 0 || rows <= 0) return null
        val out = StringBuilder(POINT_SIG_COLS * POINT_SIG_ROWS)
        for (oy in 0 until POINT_SIG_ROWS) {
            val y0 = window.top + oy * rows / POINT_SIG_ROWS
            val y1 = (window.top + (oy + 1) * rows / POINT_SIG_ROWS - 1).coerceAtLeast(y0)
            for (ox in 0 until POINT_SIG_COLS) {
                val x0 = window.left + ox * cols / POINT_SIG_COLS
                val x1 = (window.left + (ox + 1) * cols / POINT_SIG_COLS - 1).coerceAtLeast(x0)
                var sum = 0L
                var count = 0
                for (yy in y0.coerceAtLeast(0)..y1.coerceAtMost(GRID_HEIGHT - 1)) {
                    for (xx in x0.coerceAtLeast(0)..x1.coerceAtMost(GRID_WIDTH - 1)) {
                        sum += gray[yy * GRID_WIDTH + xx]
                        count++
                    }
                }
                val mean = if (count > 0) (sum / count).toInt() else 0
                out.append("0123456789abcdef"[(mean / POINT_SIG_QUANT).coerceIn(0, 15)])
            }
        }
        return out.toString()
    }

    private fun blockMeans(gray: IntArray, cols: Int, rows: Int): IntArray {
        val out = IntArray(cols * rows)
        for (row in 0 until rows) {
            val y0 = row * GRID_HEIGHT / rows
            val y1 = (((row + 1) * GRID_HEIGHT / rows).coerceAtLeast(y0 + 1) - 1).coerceAtMost(GRID_HEIGHT - 1)
            for (col in 0 until cols) {
                val x0 = col * GRID_WIDTH / cols
                val x1 = (((col + 1) * GRID_WIDTH / cols).coerceAtLeast(x0 + 1) - 1).coerceAtMost(GRID_WIDTH - 1)
                var sum = 0L
                var count = 0
                for (y in y0..y1) {
                    for (x in x0..x1) {
                        sum += gray[y * GRID_WIDTH + x]
                        count++
                    }
                }
                out[row * cols + col] = if (count > 0) (sum / count).toInt() else 0
            }
        }
        return out
    }

    private fun bitsToHex(bits: CharSequence): String {
        val hex = "0123456789abcdef"
        val out = StringBuilder((bits.length + 3) / 4)
        var i = 0
        while (i < bits.length) {
            var value = 0
            for (b in 0 until 4) {
                value = value shl 1
                if (i + b < bits.length && bits[i + b] == '1') value = value or 1
            }
            out.append(hex[value])
            i += 4
        }
        return out.toString()
    }

    private data class LocalWindow(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        fun contains(index: Int): Boolean {
            val x = index % GRID_WIDTH
            val y = index / GRID_WIDTH
            return x in left..right && y in top..bottom
        }
    }

    /** Click-neighborhood window, or null when the click point is unknown. */
    private fun localWindow(clickX: Double?, clickY: Double?): LocalWindow? {
        if (clickX == null || clickY == null || !clickX.isFinite() || !clickY.isFinite()) return null
        val cx = (clickX.coerceIn(0.0, 1000.0) / 1000.0 * GRID_WIDTH).toInt().coerceIn(0, GRID_WIDTH - 1)
        val cy = (clickY.coerceIn(0.0, 1000.0) / 1000.0 * GRID_HEIGHT).toInt().coerceIn(0, GRID_HEIGHT - 1)
        val rx = (GRID_WIDTH * LOCAL_RADIUS_RATIO).toInt().coerceAtLeast(2)
        val ry = (GRID_HEIGHT * LOCAL_RADIUS_RATIO).toInt().coerceAtLeast(2)
        val left = (cx - rx).coerceAtLeast(0)
        val right = (cx + rx).coerceAtMost(GRID_WIDTH - 1)
        val top = (cy - ry).coerceAtLeast(0)
        val bottom = (cy + ry).coerceAtMost(GRID_HEIGHT - 1)
        return LocalWindow(left, top, right, bottom)
    }

    private fun largestConnectedComponent(
        changed: BooleanArray,
        width: Int,
        height: Int,
    ): Int {
        val visited = BooleanArray(changed.size)
        val queue = IntArray(changed.size)
        var largest = 0
        for (start in changed.indices) {
            if (!changed[start] || visited[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true
            var size = 0
            while (head < tail) {
                val index = queue[head++]
                size++
                val x = index % width
                val y = index / width
                if (x > 0) {
                    val left = index - 1
                    if (changed[left] && !visited[left]) {
                        visited[left] = true
                        queue[tail++] = left
                    }
                }
                if (x < width - 1) {
                    val right = index + 1
                    if (changed[right] && !visited[right]) {
                        visited[right] = true
                        queue[tail++] = right
                    }
                }
                if (y > 0) {
                    val up = index - width
                    if (changed[up] && !visited[up]) {
                        visited[up] = true
                        queue[tail++] = up
                    }
                }
                if (y < height - 1) {
                    val down = index + width
                    if (changed[down] && !visited[down]) {
                        visited[down] = true
                        queue[tail++] = down
                    }
                }
            }
            if (size > largest) largest = size
        }
        return largest
    }

    private fun decodeGrayGrid(base64: String): IntArray? {
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val scaled = if (source.width == GRID_WIDTH && source.height == GRID_HEIGHT) {
                source
            } else {
                Bitmap.createScaledBitmap(source, GRID_WIDTH, GRID_HEIGHT, true)
            }
            try {
                val pixels = IntArray(GRID_WIDTH * GRID_HEIGHT)
                scaled.getPixels(pixels, 0, GRID_WIDTH, 0, 0, GRID_WIDTH, GRID_HEIGHT)
                IntArray(pixels.size) { index ->
                    val color = pixels[index]
                    val red = (color shr 16) and 0xFF
                    val green = (color shr 8) and 0xFF
                    val blue = color and 0xFF
                    (red * 77 + green * 150 + blue * 29) shr 8
                }
            } finally {
                if (scaled !== source) scaled.recycle()
                source.recycle()
            }
        } catch (_: Exception) {
            null
        }
    }
}
