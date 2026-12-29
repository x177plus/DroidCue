package dev.droidcue.app

import dev.droidcue.app.perception.OcrDetPostProcess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrPostProcessTest {
    private fun fillRect(prob: FloatArray, width: Int, left: Int, top: Int, right: Int, bottom: Int, value: Float) {
        for (y in top until bottom) {
            for (x in left until right) prob[y * width + x] = value
        }
    }

    @Test
    fun emptyProbabilityMapProducesNoBoxes() {
        val boxes = OcrDetPostProcess.postProcess(FloatArray(64 * 64), 64, 64, 64, 64, 128, 128)
        assertTrue(boxes.isEmpty())
    }

    @Test
    fun detectsBoxMapsToOriginalCoordinatesAndUnclips() {
        val prob = FloatArray(64 * 64)
        fillRect(prob, 64, 10, 12, 30, 27, 0.9f)
        val boxes = OcrDetPostProcess.postProcess(prob, 64, 64, 64, 64, 128, 128)
        assertEquals(1, boxes.size)
        val box = boxes[0]
        assertEquals(0.9f, box.score, 1e-4f)
        // w=20, h=15 -> d = 20*15*1.4 / (2*35) = 6; scale = 128/64 = 2.
        assertEquals(8, box.left)
        assertEquals(12, box.top)
        assertEquals(72, box.right)
        assertEquals(66, box.bottom)
    }

    @Test
    fun mapsDetCoordinatesWithIndependentXAndYScale() {
        val prob = FloatArray(64 * 64)
        fillRect(prob, 64, 10, 10, 20, 20, 0.9f)
        val boxes = OcrDetPostProcess.postProcess(prob, 64, 64, 64, 64, 128, 256)
        assertEquals(1, boxes.size)
        val box = boxes[0]
        // w=h=10 -> d=3.5; sx=2, sy=4.
        assertEquals(Math.round((10f - 3.5f) * 2f), box.left)
        assertEquals(Math.round((10f - 3.5f) * 4f), box.top)
        assertEquals(Math.round((20f + 3.5f) * 2f), box.right)
        assertEquals(Math.round((20f + 3.5f) * 4f), box.bottom)
    }

    @Test
    fun discardsBoxesBelowScoreThreshold() {
        val prob = FloatArray(64 * 64)
        fillRect(prob, 64, 10, 10, 30, 30, 0.44f)
        val boxes = OcrDetPostProcess.postProcess(prob, 64, 64, 64, 64, 64, 64)
        assertTrue(boxes.isEmpty())
    }

    @Test
    fun discardsTinyNoiseAndKeepsMinimumArea() {
        val noise = FloatArray(64 * 64)
        fillRect(noise, 64, 10, 10, 13, 13, 0.9f)
        assertTrue(OcrDetPostProcess.postProcess(noise, 64, 64, 64, 64, 64, 64).isEmpty())

        val tiny = FloatArray(64 * 64)
        fillRect(tiny, 64, 10, 10, 12, 20, 0.9f) // w=2 < 3
        assertTrue(OcrDetPostProcess.postProcess(tiny, 64, 64, 64, 64, 64, 64).isEmpty())

        val minArea = FloatArray(64 * 64)
        fillRect(minArea, 64, 10, 10, 14, 14, 0.9f) // 4x4 = 16
        assertEquals(1, OcrDetPostProcess.postProcess(minArea, 64, 64, 64, 64, 64, 64).size)
    }

    @Test
    fun discardsOversizedPhotoLikeBox() {
        val prob = FloatArray(64 * 64)
        fillRect(prob, 64, 2, 2, 62, 62, 0.9f)
        val boxes = OcrDetPostProcess.postProcess(prob, 64, 64, 64, 64, 128, 128)
        assertTrue(boxes.isEmpty())
    }

    @Test
    fun sortsBoxesByTopThenLeft() {
        val prob = FloatArray(64 * 64)
        fillRect(prob, 64, 30, 10, 38, 18, 0.9f) // top=10, left=30
        fillRect(prob, 64, 5, 10, 13, 18, 0.9f)  // top=10, left=5
        fillRect(prob, 64, 5, 40, 13, 48, 0.9f)  // top=40, left=5
        val boxes = OcrDetPostProcess.postProcess(prob, 64, 64, 64, 64, 64, 64)
        assertEquals(3, boxes.size)
        assertTrue(boxes[0].top < boxes[1].top || (boxes[0].top == boxes[1].top && boxes[0].left < boxes[1].left))
        assertTrue(boxes[1].top < boxes[2].top || (boxes[1].top == boxes[2].top && boxes[1].left < boxes[2].left))
        // First box comes from the (top=10, left=5) blob.
        assertTrue(boxes[0].left < boxes[1].left)
        assertTrue(boxes[0].top < boxes[2].top)
    }

    @Test
    fun capsAtMaxBoxes() {
        val width = 320
        val prob = FloatArray(width * width)
        for (row in 0 until 10) {
            for (col in 0 until 10) {
                val left = 20 + col * 30
                val top = 20 + row * 25
                fillRect(prob, width, left, top, left + 5, top + 5, 0.9f)
            }
        }
        val boxes = OcrDetPostProcess.postProcess(prob, width, width, width, width, width, width)
        assertEquals(80, boxes.size)
        for (i in 1 until boxes.size) {
            val prev = boxes[i - 1]
            val cur = boxes[i]
            assertTrue(prev.top < cur.top || (prev.top == cur.top && prev.left <= cur.left))
        }
    }

    @Test
    fun mergesTinyDotIntoAdjacentHostComponent() {
        val prob = FloatArray(64 * 64)
        fillRect(prob, 64, 10, 10, 14, 20, 0.9f) // glyph stem 4x10
        fillRect(prob, 64, 11, 6, 13, 8, 0.9f)   // i/j-like dot 2x2, 2px above the stem
        val boxes = OcrDetPostProcess.postProcess(prob, 64, 64, 64, 64, 64, 64)
        assertEquals(1, boxes.size)
        val box = boxes[0]
        assertEquals(0.9f, box.score, 1e-4f)
        // Merged bbox: x 10..13 (w=4), y 6..19 (h=14) -> d = 4*14*1.4/(2*18) = 2.178.
        assertEquals(8, box.left)
        assertEquals(4, box.top)
        assertEquals(16, box.right)
        assertEquals(22, box.bottom)
    }

    @Test
    fun keepsAdjacentComparableGlyphsAsSeparateBoxes() {
        val stacked = FloatArray(64 * 64)
        fillRect(stacked, 64, 10, 10, 14, 14, 0.9f)
        fillRect(stacked, 64, 10, 15, 14, 19, 0.9f) // 1px vertical gap, same size
        assertEquals(2, OcrDetPostProcess.postProcess(stacked, 64, 64, 64, 64, 64, 64).size)

        val sideBySide = FloatArray(64 * 64)
        fillRect(sideBySide, 64, 10, 10, 18, 18, 0.9f)
        fillRect(sideBySide, 64, 20, 10, 28, 18, 0.9f) // 2px horizontal gap, same size
        assertEquals(2, OcrDetPostProcess.postProcess(sideBySide, 64, 64, 64, 64, 64, 64).size)
    }

    @Test
    fun resizesProbabilityMapToDetectionInputSize() {
        val probWidth = 32
        val prob = FloatArray(probWidth * probWidth)
        fillRect(prob, probWidth, 5, 5, 15, 15, 0.9f)
        val boxes = OcrDetPostProcess.postProcess(prob, probWidth, probWidth, 64, 64, 64, 64)
        assertEquals(1, boxes.size)
        val box = boxes[0]
        // Upscaled threshold>0.2 region is x/y 9..30 (w=h=22) -> d = 22*22*1.4/(2*44) = 7.7.
        assertEquals(1, box.left)
        assertEquals(1, box.top)
        assertEquals(39, box.right)
        assertEquals(39, box.bottom)
        assertTrue(box.score > 0.6f)
    }
}
