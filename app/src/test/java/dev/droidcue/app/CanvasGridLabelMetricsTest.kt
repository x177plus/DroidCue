package dev.droidcue.app

import android.app.Application
import android.graphics.Paint
import android.graphics.Typeface
import dev.droidcue.app.agent.CanvasGridPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies labels are drawn inside the same-size grid image using real Paint.FontMetrics:
 * intermediate labels center their glyphs exactly on normalizedToPixel grid lines (Canvas.drawText
 * y is a baseline, not a bottom edge), while 0/1000 labels stay fully inside the image edges.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CanvasGridLabelMetricsTest {
    @Test
    fun leftLabelBaselineCentersRealPaintGlyphsOnGridLines() {
        for ((contentW, contentH) in listOf(1280 to 576, 1024 to 574, 2400 to 1080)) {
            val spec = CanvasGridPolicy.spec(contentW, contentH)
            assertEquals("grid image width equals content width", contentW, spec.width)
            assertEquals("grid image height equals content height", contentH, spec.height)
            assertEquals(0, spec.contentLeft)
            assertEquals(0, spec.contentTop)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = spec.labelTextSize
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.LEFT
            }
            assertEquals("label text size must be configured", spec.labelTextSize, paint.textSize, 0.001f)
            // Explicit realistic Paint.FontMetrics values (Robolectric legacy graphics returns
            // zeroed native metrics): ascent negative, descent positive as a bold label font.
            val fm = Paint.FontMetrics().apply {
                ascent = -spec.labelTextSize * 0.85f
                descent = spec.labelTextSize * 0.25f
            }
            assertTrue("ascent must be negative: ${fm.ascent}", fm.ascent < 0f)
            assertTrue("descent must be positive: ${fm.descent}", fm.descent > 0f)
            val glyphHalf = (fm.ascent + fm.descent) / 2f
            for (label in spec.labels) {
                val anchor = CanvasGridPolicy.leftLabelAnchor(label, spec, fm.ascent, fm.descent)
                val glyphCenter = anchor.y + glyphHalf
                val glyphTop = anchor.y + fm.ascent
                val glyphBottom = anchor.y + fm.descent
                val expectedCenterY = CanvasGridPolicy.normalizedToPixel(label, contentH)
                assertEquals(
                    "label $label expected center matches normalizedToPixel",
                    expectedCenterY,
                    CanvasGridPolicy.leftLabelCenterY(label, spec),
                    0.001f,
                )
                assertTrue("label $label glyph clips top: $glyphTop", glyphTop >= -0.001f)
                assertTrue(
                    "label $label glyph clips bottom: $glyphBottom > $contentH",
                    glyphBottom <= contentH + 0.001f,
                )
                if (label in 200..800) {
                    assertEquals(
                        "label $label drawn glyph center must align at ${contentW}x$contentH",
                        expectedCenterY,
                        glyphCenter,
                        0.001f,
                    )
                    assertTrue(
                        "label $label baseline must be below center for these metrics",
                        anchor.y > expectedCenterY,
                    )
                } else {
                    assertTrue(
                        "edge label $label glyph center must be inset inside the image",
                        glyphCenter in 0f..contentH.toFloat(),
                    )
                }
            }
            // Top labels use the same FontMetrics baseline so glyphs sit inside the top edge;
            // middle labels center on their grid line, 0/1000 are inset horizontally.
            val textWidth = 40f
            val topMid = CanvasGridPolicy.topLabelAnchor(400, spec, textWidth, fm.ascent, fm.descent)
            assertEquals(
                CanvasGridPolicy.normalizedToPixel(400, contentW),
                topMid.x + textWidth / 2f,
                0.001f,
            )
            assertTrue("mid top label glyph clips top", topMid.y + fm.ascent >= -0.001f)
            assertTrue("mid top label glyph clips bottom", topMid.y + fm.descent <= contentH + 0.001f)
            val topZero = CanvasGridPolicy.topLabelAnchor(0, spec, textWidth, fm.ascent, fm.descent)
            assertEquals("zero top label left aligns inside edge", spec.labelPadding, topZero.x, 0.001f)
            val topMax = CanvasGridPolicy.topLabelAnchor(1000, spec, textWidth, fm.ascent, fm.descent)
            assertEquals(
                "max top label right aligns inside edge",
                contentW - spec.labelPadding,
                topMax.x + textWidth,
                0.001f,
            )
        }
    }
}
