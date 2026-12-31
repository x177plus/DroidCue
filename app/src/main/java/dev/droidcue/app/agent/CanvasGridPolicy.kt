package dev.droidcue.app.agent

import kotlin.math.roundToInt

/**
 * Pure geometry/style policy for the light 10x10 coordinate grid overlay drawn on canvas
 * screenshots and magnified refine/region crops (Set-of-Mark style).
 *
 * [CanvasGridPolicy.LINE_COLOR] stays low-alpha and thin (1-2px at 1280px content width) so game
 * icons are not obscured; edge labels are high-contrast with a dark outline. Coordinate values
 * always span 0-1000 over the whole output image: full screen for full screenshots, crop-local
 * for crops (matching mapVisionRefinePoint / mapCropPointToFull).
 *
 * The grid never adds padding or ruler bands: the output bitmap has exactly the content size, so
 * image-normalized coordinates and content/screen-normalized coordinates are identical. A label
 * value N maps to normalizedToPixel(N, size) with zero offset; 0/1000 labels are inset just
 * enough to keep their glyphs fully inside the image edges.
 */
data class CanvasGridSpec(
    /** Output bitmap size; always equal to the content size (grid adds no padding). */
    val width: Int,
    val height: Int,
    /** Screenshot/crop content size (the logical 0-1000 coordinate space). */
    val contentWidth: Int,
    val contentHeight: Int,
    /** Content origin inside the output bitmap; always 0 (no ruler bands). */
    val contentLeft: Int,
    val contentTop: Int,
    /** Grid line coordinates in the output bitmap. */
    val verticalLineX: List<Int>,
    val horizontalLineY: List<Int>,
    val labels: List<Int>,
    val lineStrokeWidth: Float,
    val labelTextSize: Float,
    val labelOutlineWidth: Float,
    val labelPadding: Float,
)

data class CanvasGridLabelAnchor(val x: Float, val y: Float)

object CanvasGridPolicy {
    const val CANVAS_GRID_OVERLAY_ENABLED = true
    const val GRID_DIVISIONS = 10
    const val LABEL_STEP = 200

    /** Low-alpha white hairlines (~35% alpha) so icons stay readable underneath. */
    const val LINE_COLOR = 0x59FFFFFF
    const val LABEL_COLOR = 0xFFFFFFFF.toInt()
    const val LABEL_OUTLINE_COLOR = 0xE6000000.toInt()

    const val FULL_SCREEN_GRID_HINT =
        "整张图片叠加了 10×10 坐标网格：整张图片即全屏 0-1000 坐标网格（网格线每 100 一格，标签每 200 标注，标签位于内容边缘内侧）。请直接按整张图片的 0-1000 归一化坐标给出目标中心 x/y，也可用网格刻度核对；不要读错格，图标目标取图标本身中心。"
    const val REFINE_CROP_GRID_HINT =
        "本裁剪图叠加了 10×10 坐标网格：整张裁剪图即本裁剪图的 0-1000 坐标网格（网格线每 100 一格，标签每 200 标注，标签位于内容边缘内侧；左上角为 (0,0)，右下角为 (1000,1000)），不是整屏坐标。请直接按整张裁剪图的 0-1000 归一化坐标给出目标中心 x/y（相对本裁剪图的 0-1000），也可用网格刻度核对；不要读错格，图标目标取图标本身中心。"
    const val REGION_CROP_GRID_HINT =
        "本裁剪图叠加了 10×10 坐标网格：整张裁剪图即本裁剪图的 0-1000 坐标网格（网格线每 100 一格，标签每 200 标注，标签位于内容边缘内侧），不是整屏坐标。请直接按整张裁剪图的 0-1000 归一化坐标给出目标中心 x/y，也可用网格刻度核对；不要读错格，图标目标取图标本身中心。"

    val LABEL_VALUES: List<Int> = (0..1000 step LABEL_STEP).toList()

    /**
     * Full-screen grids are only drawn for canvas-like pages or small-icon visual coordinate
     * lookups; semantic 768px agent snapshots stay untouched.
     */
    fun shouldOverlayFullScreen(
        canvasLike: Boolean,
        visualIconLookup: Boolean,
        enabled: Boolean = CANVAS_GRID_OVERLAY_ENABLED,
    ): Boolean = enabled && (canvasLike || visualIconLookup)

    fun shouldOverlayRefineCrop(
        canvasLike: Boolean,
        visualIconTarget: Boolean,
        enabled: Boolean = CANVAS_GRID_OVERLAY_ENABLED,
    ): Boolean = enabled && (canvasLike || visualIconTarget)

    /**
     * 10 equal cells across [size], including clamped edge lines (0 .. size-1). Each line sits
     * at normalizedToPixel(index * 100, size) rounded to the nearest pixel so every line matches
     * the 0-1000 coordinate mapping exactly.
     */
    fun gridLines(size: Int): List<Int> {
        if (size <= 0) return emptyList()
        return (0..GRID_DIVISIONS)
            .map { index ->
                normalizedToPixel(index * (1000 / GRID_DIVISIONS), size)
                    .roundToInt()
                    .coerceIn(0, size - 1)
            }
            .distinct()
    }

    /**
     * Spec for drawing a grid directly over a [width] x [height] content bitmap. The output
     * bitmap is exactly [width] x [height] (no padding/ruler bands): grid lines sit at
     * normalizedToPixel(index * 100, size) and image-normalized coordinates map to full-screen
     * or crop-local coordinates without any offset.
     */
    fun spec(width: Int, height: Int): CanvasGridSpec {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val longest = maxOf(safeW, safeH)
        val scale = longest / 1280f
        val lineStroke = (1.5f * scale).coerceIn(1f, 2f)
        val textSize = (16f * scale).coerceIn(11f, 18f)
        val outline = (textSize * 0.18f).coerceIn(2f, 3.5f)
        val padding = (textSize * 0.35f).coerceAtLeast(2f)
        val vertical = gridLines(safeW)
        val horizontal = gridLines(safeH)
        return CanvasGridSpec(
            width = safeW,
            height = safeH,
            contentWidth = safeW,
            contentHeight = safeH,
            contentLeft = 0,
            contentTop = 0,
            verticalLineX = vertical,
            horizontalLineY = horizontal,
            labels = LABEL_VALUES,
            lineStrokeWidth = lineStroke,
            labelTextSize = textSize,
            labelOutlineWidth = outline,
            labelPadding = padding,
        )
    }

    fun normalizedToPixel(normalized: Int, size: Int): Float {
        if (size <= 0) return 0f
        return normalized.coerceIn(0, 1000) / 1000f * size
    }

    fun topLabelCenterX(label: Int, spec: CanvasGridSpec): Float =
        normalizedToPixel(label, spec.width)

    fun leftLabelCenterY(label: Int, spec: CanvasGridSpec): Float =
        normalizedToPixel(label, spec.height)

    /**
     * Baseline anchor for a top-edge label. Intermediate labels sit centered over their vertical
     * grid line; the 0/1000 labels are clamped inside the image edge (inward inset) so glyphs
     * never clip. Baseline uses real Paint.FontMetrics so text sits just inside the top edge.
     */
    fun topLabelAnchor(
        label: Int,
        spec: CanvasGridSpec,
        textWidth: Float,
        ascent: Float,
        descent: Float,
    ): CanvasGridLabelAnchor {
        val maxX = (spec.width - spec.labelPadding - textWidth).coerceAtLeast(spec.labelPadding)
        val x = (topLabelCenterX(label, spec) - textWidth / 2f)
            .coerceIn(spec.labelPadding, maxX)
        val y = clampedBaseline(
            desired = spec.labelPadding - ascent,
            ascent = ascent,
            descent = descent,
            height = spec.height,
            padding = spec.labelPadding,
        )
        return CanvasGridLabelAnchor(x, y)
    }

    /**
     * Baseline anchor for a left-edge label. Intermediate labels sit centered over their
     * horizontal grid line; the 0/1000 labels are clamped inside the image edge (inward inset)
     * so glyphs never clip. Canvas.drawText takes a baseline y, so the glyph vertical center is
     * `baseline + (ascent + descent) / 2`; solving for centerY gives
     * `baseline = centerY - (ascent + descent) / 2` with real Paint.FontMetrics (ascent is
     * negative, descent positive). Passing a text height instead shifted every left label down.
     */
    fun leftLabelAnchor(
        label: Int,
        spec: CanvasGridSpec,
        ascent: Float,
        descent: Float,
    ): CanvasGridLabelAnchor {
        val centerY = leftLabelCenterY(label, spec)
        val y = clampedBaseline(
            desired = centerY - (ascent + descent) / 2f,
            ascent = ascent,
            descent = descent,
            height = spec.height,
            padding = spec.labelPadding,
        )
        val x = spec.labelPadding
        return CanvasGridLabelAnchor(x, y)
    }

    /** Keeps the glyph box within [0, height] with [padding] inset, falling back to raw bounds. */
    private fun clampedBaseline(
        desired: Float,
        ascent: Float,
        descent: Float,
        height: Int,
        padding: Float,
    ): Float {
        val min = padding - ascent
        val max = height - padding - descent
        if (min <= max) return desired.coerceIn(min, max)
        val rawMin = -ascent
        val rawMax = height - descent
        return if (rawMin <= rawMax) desired.coerceIn(rawMin, rawMax) else rawMin
    }
}
