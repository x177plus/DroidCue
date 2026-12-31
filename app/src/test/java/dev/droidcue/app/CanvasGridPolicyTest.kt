package dev.droidcue.app

import dev.droidcue.app.agent.CanvasGridPolicy
import dev.droidcue.app.agent.RefineCropPolicy
import dev.droidcue.app.agent.VisionRefineResult
import dev.droidcue.app.agent.mapVisionRefinePoint
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelToolCall
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class CanvasGridPolicyTest {
    @Test
    fun gridLinesSpanTenEqualCellsIncludingClampedEdges() {
        val wide = CanvasGridPolicy.gridLines(1280)
        assertEquals(11, wide.size)
        assertEquals(0, wide.first())
        assertEquals(1279, wide.last())
        assertEquals(128, wide[1])
        assertEquals(256, wide[2])
        assertEquals(640, wide[5])
        assertEquals(1152, wide[9])

        val short = CanvasGridPolicy.gridLines(576)
        assertEquals(11, short.size)
        assertEquals(0, short.first())
        assertEquals(575, short.last())
        assertEquals(58, short[1])
        assertTrue(CanvasGridPolicy.gridLines(0).isEmpty())
    }

    @Test
    fun labelsCoverZeroToThousandWithReadableStep() {
        val labels = CanvasGridPolicy.LABEL_VALUES
        assertEquals(0, labels.first())
        assertEquals(1000, labels.last())
        assertTrue(labels.all { it % 100 == 0 })
        assertEquals(CanvasGridPolicy.LABEL_STEP, labels[1])
        assertEquals(labels, CanvasGridPolicy.spec(1280, 576).labels)
    }

    @Test
    fun specKeepsGridThinLowAlphaAndLabelsHighContrast() {
        val spec = CanvasGridPolicy.spec(1280, 576)
        assertTrue("line stroke should be 1-2px at 1280: ${spec.lineStrokeWidth}", spec.lineStrokeWidth in 1f..2f)
        assertEquals(11, spec.verticalLineX.size)
        assertEquals(11, spec.horizontalLineY.size)
        val lineAlpha = (CanvasGridPolicy.LINE_COLOR ushr 24) and 0xFF
        assertTrue("grid lines must stay low alpha: $lineAlpha", lineAlpha in 1..0x80)
        val labelAlpha = (CanvasGridPolicy.LABEL_COLOR ushr 24) and 0xFF
        val outlineAlpha = (CanvasGridPolicy.LABEL_OUTLINE_COLOR ushr 24) and 0xFF
        assertTrue(labelAlpha >= 0xC0)
        assertTrue(outlineAlpha >= 0xC0)
        assertEquals(1280f / 10f, CanvasGridPolicy.normalizedToPixel(100, 1280), 0.01f)
        assertEquals(576f / 2f, CanvasGridPolicy.normalizedToPixel(500, 576), 0.01f)
    }

    @Test
    fun topAndLeftLabelCentersAlignExactlyWithNormalizedGridCoordinates() {
        for ((contentW, contentH) in listOf(
            1280 to 576,
            1024 to 574,
            2400 to 1080,
            1080 to 2400,
            720 to 1280,
        )) {
            val spec = CanvasGridPolicy.spec(contentW, contentH)
            assertEquals("grid output width must equal content width", contentW, spec.width)
            assertEquals("grid output height must equal content height", contentH, spec.height)
            assertEquals(contentW, spec.contentWidth)
            assertEquals(contentH, spec.contentHeight)
            assertEquals("grid must add no left padding", 0, spec.contentLeft)
            assertEquals("grid must add no top padding", 0, spec.contentTop)
            val textWidth = 40f
            // Explicit realistic ascent/descent (as produced by Paint.FontMetrics for a bold
            // 16px label): ascent is negative, descent positive. Canvas.drawText takes a baseline.
            val ascent = -spec.labelTextSize * 0.85f
            val descent = spec.labelTextSize * 0.25f
            val glyphHalf = (ascent + descent) / 2f
            var previousTopCenter = -1f
            for (label in spec.labels) {
                val expectedX = CanvasGridPolicy.normalizedToPixel(label, contentW)
                val expectedY = CanvasGridPolicy.normalizedToPixel(label, contentH)
                val top = CanvasGridPolicy.topLabelAnchor(label, spec, textWidth, ascent, descent)
                val topCenter = top.x + textWidth / 2f
                assertEquals(expectedX, CanvasGridPolicy.topLabelCenterX(label, spec), 0.001f)
                if (label in 200..800) {
                    assertEquals(
                        "top label $label center must align at ${contentW}x$contentH",
                        expectedX,
                        topCenter,
                        0.001f,
                    )
                }
                assertTrue("top label $label clips left: ${top.x}", top.x >= -0.001f)
                assertTrue(
                    "top label $label clips right: ${top.x + textWidth} > ${spec.width}",
                    top.x + textWidth <= spec.width + 0.001f,
                )
                assertTrue("top label $label glyph clips top: ${top.y + ascent}", top.y + ascent >= -0.001f)
                assertTrue(
                    "top label $label glyph clips bottom: ${top.y + descent} > ${spec.height}",
                    top.y + descent <= spec.height + 0.001f,
                )
                assertTrue("top labels order left-to-right", topCenter > previousTopCenter)
                previousTopCenter = topCenter

                val left = CanvasGridPolicy.leftLabelAnchor(label, spec, ascent, descent)
                // Canvas.drawText y is the baseline: glyph center = baseline + (ascent+descent)/2.
                val leftGlyphCenter = left.y + glyphHalf
                assertEquals(expectedY, CanvasGridPolicy.leftLabelCenterY(label, spec), 0.001f)
                if (label in 200..800) {
                    assertEquals(
                        "left label $label glyph center must align at ${contentW}x$contentH",
                        expectedY,
                        leftGlyphCenter,
                        0.001f,
                    )
                    assertEquals(
                        "left label $label baseline must sit below center by -glyphHalf",
                        expectedY - glyphHalf,
                        left.y,
                        0.001f,
                    )
                }
                assertTrue("left label $label clips left: ${left.x}", left.x >= -0.001f)
                assertTrue(
                    "left label $label clips right: ${left.x + textWidth} > ${spec.width}",
                    left.x + textWidth <= spec.width + 0.001f,
                )
                assertTrue("left label $label glyph clips top: ${left.y + ascent}", left.y + ascent >= -0.001f)
                assertTrue(
                    "left label $label glyph clips bottom: ${left.y + descent} > ${spec.height}",
                    left.y + descent <= spec.height + 0.001f,
                )
            }
            // 0/1000 labels are inset so their glyphs stay inside the image edges; middle labels
            // stay centered on their grid lines.
            val zeroTop = CanvasGridPolicy.topLabelAnchor(0, spec, textWidth, ascent, descent)
            assertEquals(spec.labelPadding, zeroTop.x, 0.001f)
            assertTrue("zero top label clips left", zeroTop.x >= 0f)
            val maxTop = CanvasGridPolicy.topLabelAnchor(1000, spec, textWidth, ascent, descent)
            assertEquals(spec.width - spec.labelPadding, maxTop.x + textWidth, 0.001f)
            assertTrue("max top label clips right", maxTop.x + textWidth <= spec.width)
            val zeroLeft = CanvasGridPolicy.leftLabelAnchor(0, spec, ascent, descent)
            assertTrue("zero left label glyph clips top", zeroLeft.y + ascent >= 0f)
            val maxLeft = CanvasGridPolicy.leftLabelAnchor(1000, spec, ascent, descent)
            assertTrue("max left label glyph clips bottom", maxLeft.y + descent <= spec.height)
            val midTop = CanvasGridPolicy.topLabelAnchor(400, spec, textWidth, ascent, descent)
            assertEquals(
                CanvasGridPolicy.normalizedToPixel(400, contentW),
                midTop.x + textWidth / 2f,
                0.001f,
            )
            val midLeft = CanvasGridPolicy.leftLabelAnchor(400, spec, ascent, descent)
            assertEquals(
                CanvasGridPolicy.normalizedToPixel(400, contentH),
                midLeft.y + glyphHalf,
                0.001f,
            )

            // Drawn grid lines sit exactly at normalizedToPixel(index*100) with clamped edges
            // (0 and size-1 on the image edges).
            assertEquals(0, spec.verticalLineX.first())
            assertEquals(contentW - 1, spec.verticalLineX.last())
            assertEquals(0, spec.horizontalLineY.first())
            assertEquals(contentH - 1, spec.horizontalLineY.last())
            for (index in 0 until spec.verticalLineX.size) {
                val normalized = index * (1000 / CanvasGridPolicy.GRID_DIVISIONS)
                val expected = CanvasGridPolicy.normalizedToPixel(normalized, contentW)
                    .roundToInt()
                    .coerceIn(0, contentW - 1)
                assertEquals(
                    "vertical line $index at ${spec.verticalLineX[index]} vs $expected",
                    expected,
                    spec.verticalLineX[index],
                )
            }
            for (index in 0 until spec.horizontalLineY.size) {
                val normalized = index * (1000 / CanvasGridPolicy.GRID_DIVISIONS)
                val expected = CanvasGridPolicy.normalizedToPixel(normalized, contentH)
                    .roundToInt()
                    .coerceIn(0, contentH - 1)
                assertEquals(
                    "horizontal line $index at ${spec.horizontalLineY[index]} vs $expected",
                    expected,
                    spec.horizontalLineY[index],
                )
            }
            // Tick labels (every 200) match the line list exactly at even grid indices.
            for (i in spec.labels.indices) {
                val label = spec.labels[i]
                val lineIndex = i * 2
                assertEquals(
                    CanvasGridPolicy.normalizedToPixel(label, contentW)
                        .roundToInt()
                        .coerceIn(0, contentW - 1),
                    spec.verticalLineX[lineIndex],
                )
            }
        }
    }

    @Test
    fun specAddsNoPaddingAndImageNormalizedMappingIsIdentity() {
        for ((contentW, contentH) in listOf(
            1280 to 576,
            1368 to 625,
            200 to 200,
            720 to 1280,
            1080 to 2400,
            2400 to 1080,
        )) {
            val spec = CanvasGridPolicy.spec(contentW, contentH)
            assertEquals("width must equal content width", contentW, spec.width)
            assertEquals("height must equal content height", contentH, spec.height)
            assertEquals(contentW, spec.contentWidth)
            assertEquals(contentH, spec.contentHeight)
            assertEquals(0, spec.contentLeft)
            assertEquals(0, spec.contentTop)
            assertEquals(0, spec.verticalLineX.first())
            assertEquals(contentW - 1, spec.verticalLineX.last())
            assertEquals(0, spec.horizontalLineY.first())
            assertEquals(contentH - 1, spec.horizontalLineY.last())
            for (index in 0..CanvasGridPolicy.GRID_DIVISIONS) {
                val normalized = index * (1000 / CanvasGridPolicy.GRID_DIVISIONS)
                assertEquals(
                    CanvasGridPolicy.normalizedToPixel(normalized, contentW)
                        .roundToInt()
                        .coerceIn(0, contentW - 1),
                    spec.verticalLineX[index],
                )
                assertEquals(
                    CanvasGridPolicy.normalizedToPixel(normalized, contentH)
                        .roundToInt()
                        .coerceIn(0, contentH - 1),
                    spec.horizontalLineY[index],
                )
            }
            // Model reports coordinates normalized over the whole returned image; with a
            // same-size content bitmap that maps to full-screen/crop-local coordinates identically
            // (no ruler-band offset like the old 1368x625 padded image).
            for ((x, y) in listOf(
                0 to 0,
                860 to 100,
                866 to 100,
                878 to 60,
                500 to 500,
                1000 to 1000,
            )) {
                val imagePxX = x / 1000.0 * spec.width
                val imagePxY = y / 1000.0 * spec.height
                val contentNormX = (imagePxX - spec.contentLeft) / spec.contentWidth * 1000.0
                val contentNormY = (imagePxY - spec.contentTop) / spec.contentHeight * 1000.0
                assertEquals("x identity at ${contentW}x$contentH", x.toDouble(), contentNormX, 1e-9)
                assertEquals("y identity at ${contentW}x$contentH", y.toDouble(), contentNormY, 1e-9)
            }
        }
    }

    @Test
    fun overlayPolicyAppliesOnlyToCanvasOrIconLookups() {
        assertTrue(CanvasGridPolicy.shouldOverlayFullScreen(canvasLike = true, visualIconLookup = false))
        assertFalse(CanvasGridPolicy.shouldOverlayFullScreen(canvasLike = false, visualIconLookup = false))
        assertTrue(CanvasGridPolicy.shouldOverlayFullScreen(canvasLike = false, visualIconLookup = true))
        assertFalse(CanvasGridPolicy.shouldOverlayFullScreen(true, false, enabled = false))
        assertFalse(CanvasGridPolicy.shouldOverlayFullScreen(false, true, enabled = false))

        assertTrue(CanvasGridPolicy.shouldOverlayRefineCrop(canvasLike = true, visualIconTarget = false))
        assertTrue(CanvasGridPolicy.shouldOverlayRefineCrop(canvasLike = false, visualIconTarget = true))
        assertFalse(CanvasGridPolicy.shouldOverlayRefineCrop(canvasLike = false, visualIconTarget = false))
        assertFalse(CanvasGridPolicy.shouldOverlayRefineCrop(true, false, enabled = false))
    }

    @Test
    fun cropGridCoordinatesStayInCropLocalSpaceWhileCrosshairMappingUnchanged() {
        val fullW = 1280
        val fullH = 720
        val geometry = RefineCropPolicy.geometry(fullW, fullH, 878.0, 60.0)!!
        val (outW, outH) = RefineCropPolicy.outputSize(geometry.cropWidth, geometry.cropHeight)
        val crosshair = RefineCropPolicy.crosshairPoint(
            coarseX = 878.0,
            coarseY = 60.0,
            fullWidth = fullW,
            fullHeight = fullH,
            geometry = geometry,
            outWidth = outW,
            outHeight = outH,
        )!!
        assertEquals(656.4f, crosshair.first, 1.0f)
        assertEquals(101.6f, crosshair.second, 1.0f)

        // A grid-read crop-local coordinate always maps with the crop-local 0-1000 contract.
        val localX = 430.0
        val localY = 360.0
        val decision = ModelDecision(
            null,
            listOf(
                ModelToolCall(
                    id = "tap",
                    name = "tap",
                    arguments = buildJsonObject {
                        put("x", localX)
                        put("y", localY)
                    },
                ),
            ),
        )
        val mapped = mapVisionRefinePoint(
            decision = decision,
            left = geometry.left,
            top = geometry.top,
            cropWidth = geometry.cropWidth,
            cropHeight = geometry.cropHeight,
            fullWidth = fullW,
            fullHeight = fullH,
        ) as VisionRefineResult.Success
        val expectedPx = geometry.left + localX / 1000.0 * geometry.cropWidth
        val expectedPy = geometry.top + localY / 1000.0 * geometry.cropHeight
        assertEquals(expectedPx / fullW * 1000.0, mapped.x, 1e-6)
        assertEquals(expectedPy / fullH * 1000.0, mapped.y, 1e-6)

        val cropSpec = CanvasGridPolicy.spec(outW, outH)
        assertEquals("crop grid width must equal crop content width", outW, cropSpec.width)
        assertEquals("crop grid height must equal crop content height", outH, cropSpec.height)
        assertEquals(outW, cropSpec.contentWidth)
        assertEquals(outH, cropSpec.contentHeight)
        assertEquals(0, cropSpec.contentLeft)
        assertEquals(0, cropSpec.contentTop)
        assertEquals(0, cropSpec.labels.first())
        assertEquals(1000, cropSpec.labels.last())
        assertTrue(cropSpec.labels.contains(500).not())
        assertEquals(outW / 2f, CanvasGridPolicy.normalizedToPixel(500, outW), 0.01f)
        assertEquals(outH / 2f, CanvasGridPolicy.normalizedToPixel(500, outH), 0.01f)
        // The crop-local 0/1000 labels sit inset inside the crop edges (never clipped); middle
        // labels stay centered on normalizedToPixel(outW/outH).
        val topZero = CanvasGridPolicy.topLabelAnchor(0, cropSpec, 32f, -12f, 3f)
        val topMax = CanvasGridPolicy.topLabelAnchor(1000, cropSpec, 32f, -12f, 3f)
        assertEquals(cropSpec.labelPadding, topZero.x, 0.001f)
        assertEquals(cropSpec.width - cropSpec.labelPadding, topMax.x + 32f, 0.001f)
        assertTrue(topZero.x >= 0f && topZero.x + 32f <= cropSpec.width)
        assertTrue(topMax.x >= 0f && topMax.x + 32f <= cropSpec.width)
        val midTop = CanvasGridPolicy.topLabelAnchor(400, cropSpec, 32f, -12f, 3f)
        assertEquals(
            CanvasGridPolicy.normalizedToPixel(400, outW),
            midTop.x + 16f,
            0.001f,
        )
        val ascent = -12f
        val descent = 3f
        val leftMax = CanvasGridPolicy.leftLabelAnchor(1000, cropSpec, ascent, descent)
        assertTrue("crop left max label glyph clips bottom", leftMax.y + descent <= cropSpec.height)
        assertTrue("crop left max label glyph clips top", leftMax.y + ascent >= 0f)
        val leftMid = CanvasGridPolicy.leftLabelAnchor(400, cropSpec, ascent, descent)
        assertEquals(
            CanvasGridPolicy.normalizedToPixel(400, outH),
            leftMid.y + (ascent + descent) / 2f,
            0.001f,
        )
    }

    @Test
    fun hintsDescribeInPlaceGridReadingWithoutRulerBands() {
        for (hint in listOf(
            CanvasGridPolicy.FULL_SCREEN_GRID_HINT,
            CanvasGridPolicy.REFINE_CROP_GRID_HINT,
            CanvasGridPolicy.REGION_CROP_GRID_HINT,
        )) {
            assertTrue(hint, hint.contains("10×10 坐标网格"))
            assertTrue(hint, hint.contains("0-1000"))
            assertTrue(hint, hint.contains("每 100 一格"))
            assertTrue(hint, hint.contains("每 200"))
            assertTrue(hint, hint.contains("内容边缘内侧"))
            assertFalse("hint must not mention ruler bands: $hint", hint.contains("刻度带"))
            assertFalse("hint must not claim image is not full screen: $hint", hint.contains("整张图片不是全屏图像"))
            assertFalse("hint must not claim padded size: $hint", hint.contains("实际尺寸大于内容区"))
        }
        assertTrue(CanvasGridPolicy.FULL_SCREEN_GRID_HINT.contains("整张图片"))
        assertTrue(CanvasGridPolicy.FULL_SCREEN_GRID_HINT.contains("全屏"))
        assertTrue(CanvasGridPolicy.FULL_SCREEN_GRID_HINT.contains("0-1000 坐标网格"))
        assertTrue(CanvasGridPolicy.REFINE_CROP_GRID_HINT.contains("本裁剪图"))
        assertTrue(CanvasGridPolicy.REFINE_CROP_GRID_HINT.contains("相对本裁剪图的 0-1000"))
        assertTrue(CanvasGridPolicy.REFINE_CROP_GRID_HINT.contains("不是整屏坐标"))
        assertTrue(CanvasGridPolicy.REGION_CROP_GRID_HINT.contains("本裁剪图"))
    }
}
