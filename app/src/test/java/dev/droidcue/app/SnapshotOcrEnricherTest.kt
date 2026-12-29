package dev.droidcue.app

import android.graphics.Rect
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.data.Selector
import dev.droidcue.app.perception.RecognizedText
import dev.droidcue.app.perception.SnapshotOcrEnricher
import dev.droidcue.app.perception.TextRecognizer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SnapshotOcrEnricherTest {
    private class FakeRecognizer(
        override var available: Boolean = true,
        var results: List<RecognizedText> = emptyList(),
        var error: Exception? = null,
    ) : TextRecognizer {
        var calls = 0
        var lastWidth = 0
        var lastHeight = 0
        var lastDeadline: Long? = null

        override suspend fun recognize(
            imageJpeg: ByteArray,
            width: Int,
            height: Int,
            deadlineElapsedMs: Long?,
        ): List<RecognizedText> {
            calls++
            lastWidth = width
            lastHeight = height
            lastDeadline = deadlineElapsedMs
            error?.let { throw it }
            return results
        }
    }

    private val screenshot = Base64.getEncoder().encodeToString(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))

    private fun treeElement(
        id: Int,
        text: String,
        bounds: Rect? = null,
        description: String = "",
    ) = ScreenElement(
        id = id,
        text = text,
        description = description,
        hint = "",
        viewId = "",
        className = "android.widget.TextView",
        bounds = bounds,
        clickable = true,
        longClickable = false,
        scrollable = false,
        editable = false,
        checkable = false,
        checked = false,
        enabled = true,
        packageName = "dev.test",
    )

    private fun snapshot(
        elements: List<ScreenElement>,
        screenshotBase64: String? = screenshot,
        screenshotWidth: Int = 460,
        screenshotHeight: Int = 1024,
        width: Int = 1080,
        height: Int = 2400,
        pageText: String = elements.map { it.label }.filter { it.isNotBlank() }.joinToString("\n"),
        fingerprint: String = "fp-tree",
        secureBlocked: Boolean = false,
        hasSensitiveField: Boolean = false,
        ocrApplied: Boolean = false,
    ) = UiSnapshot(
        id = "A000001",
        packageName = "dev.test",
        windowPackages = listOf("dev.test"),
        width = width,
        height = height,
        rotation = 0,
        timestamp = 1L,
        elements = elements,
        pageText = pageText,
        fingerprint = fingerprint,
        busy = false,
        hasSensitiveField = hasSensitiveField,
        screenshotBase64 = screenshotBase64,
        screenshotWidth = screenshotWidth,
        screenshotHeight = screenshotHeight,
        secureBlocked = secureBlocked,
        ocrApplied = ocrApplied,
    )

    /** android.graphics.Rect constructors are no-ops in local JVM tests; allocate the fields directly. */
    private fun fakeRect(left: Int, top: Int, right: Int, bottom: Int): Rect {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val rect = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, Rect::class.java) as Rect
        rect.left = left
        rect.top = top
        rect.right = right
        rect.bottom = bottom
        return rect
    }

    private fun enricher(
        recognizer: TextRecognizer?,
        modelReady: Boolean = true,
        enabled: Boolean = true,
    ) = SnapshotOcrEnricher(recognizer, { modelReady }, { enabled }, ::fakeRect)

    @Test
    fun sparseTreeAutoTriggersOcrAndFusesElements() = runBlocking {
        val recognizer = FakeRecognizer(
            results = listOf(
                RecognizedText("设置", 10, 20, 100, 60, 0.98f),
                RecognizedText("电池", 10, 100, 80, 120, 0.97f),
            ),
        )
        val original = snapshot(
            elements = listOf(treeElement(1, "返回"), treeElement(2, "更多")),
            pageText = "返回\n更多",
            fingerprint = "fp-tree",
        )
        val out = enricher(recognizer).enrich(original)
        assertTrue(out.ocrApplied)
        assertEquals(1, recognizer.calls)
        assertEquals(460, recognizer.lastWidth)
        assertEquals(1024, recognizer.lastHeight)
        assertEquals(4, out.elements.size)
        assertEquals("tree", out.elements[0].source)
        assertEquals("tree", out.elements[1].source)
        val first = out.elements[2]
        val second = out.elements[3]
        assertEquals(3, first.id)
        assertEquals(4, second.id)
        assertEquals("设置", first.text)
        assertEquals("电池", second.text)
        assertEquals("ocr", first.source)
        assertEquals("ocr", first.className)
        assertTrue(first.clickable)
        assertTrue(first.enabled)
        assertFalse(first.editable)
        assertFalse(first.checkable)
        assertFalse(first.longClickable)
        assertFalse(first.scrollable)
        assertEquals("", first.description)
        assertEquals("", first.hint)
        assertEquals("", first.viewId)
        assertEquals("dev.test", first.packageName)
        // 1080/460 = 2.3478..., 2400/1024 = 2.34375
        val fb = first.bounds!!
        assertEquals(23, fb.left)
        assertEquals(47, fb.top)
        assertEquals(235, fb.right)
        assertEquals(141, fb.bottom)
        val sb = second.bounds!!
        assertEquals(23, sb.left)
        assertEquals(234, sb.top)
        assertEquals(188, sb.right)
        assertEquals(281, sb.bottom)
        assertEquals("fp-tree", out.fingerprint)
        assertEquals("返回\n更多\n设置\n电池", out.pageText)
        assertTrue(out.containsText("设置"))
        assertTrue(out.containsText("电池"))
        assertNotNull(out.find(Selector(text = "电池")))
        val prompt = out.promptText()
        assertTrue(prompt.contains("截图 OCR 补充文本"))
        assertTrue(prompt.contains("设置"))
        assertTrue(prompt.contains("电池"))
        assertTrue(prompt.contains("[4]"))
    }

    @Test
    fun nonSparseTreeDoesNotTriggerUnlessForced() = runBlocking {
        val elements = (1..6).map { treeElement(it, "文本$it") }
        val recognizer = FakeRecognizer(results = listOf(RecognizedText("OCR", 1, 1, 10, 10, 0.9f)))
        val original = snapshot(elements = elements)
        val skipped = enricher(recognizer).enrich(original)
        assertFalse(skipped.ocrApplied)
        assertEquals(0, recognizer.calls)
        assertSame(original, skipped)

        val forced = enricher(recognizer).enrich(original, force = true)
        assertTrue(forced.ocrApplied)
        assertEquals(1, recognizer.calls)
    }

    @Test
    fun sparseThresholdCountsOnlyNonBlankTreeLabels() = runBlocking {
        val recognizer = FakeRecognizer(results = listOf(RecognizedText("OCR", 1, 1, 10, 10, 0.9f)))
        // 5 labeled + blank tree elements -> still sparse.
        val sparse = snapshot(
            elements = (1..5).map { treeElement(it, "t$it") } +
                (6..10).map { treeElement(it, "  ") },
        )
        val triggered = enricher(recognizer).enrich(sparse)
        assertTrue(triggered.ocrApplied)
        assertEquals(1, recognizer.calls)

        // Exactly 6 labeled -> not sparse.
        val dense = snapshot(elements = (1..6).map { treeElement(it, "t$it") })
        val notTriggered = enricher(recognizer).enrich(dense)
        assertFalse(notTriggered.ocrApplied)
        assertEquals(1, recognizer.calls)
    }

    @Test
    fun guardsBlockOcrWhenDisabledModelMissingOrRecognizerUnavailable() = runBlocking {
        val elements = listOf(treeElement(1, "返回"))
        val recognizer = FakeRecognizer(results = listOf(RecognizedText("OCR", 1, 1, 10, 10, 0.9f)))
        val original = snapshot(elements)

        assertFalse(enricher(recognizer, enabled = false).available())
        assertSame(original, enricher(recognizer, enabled = false).enrich(original, force = true))

        assertFalse(enricher(recognizer, modelReady = false).available())
        assertSame(original, enricher(recognizer, modelReady = false).enrich(original, force = true))

        recognizer.available = false
        assertFalse(enricher(recognizer).available())
        assertSame(original, enricher(recognizer).enrich(original, force = true))
        assertEquals(0, recognizer.calls)

        recognizer.available = true
        val nullRecognizer = enricher(null)
        assertFalse(nullRecognizer.available())
        assertSame(original, nullRecognizer.enrich(original, force = true))
    }

    @Test
    fun guardsBlockOcrWithoutScreenshotOrOnProtectedPages() = runBlocking {
        val elements = listOf(treeElement(1, "返回"))
        val recognizer = FakeRecognizer(results = listOf(RecognizedText("OCR", 1, 1, 10, 10, 0.9f)))
        val active = enricher(recognizer)

        val noShot = snapshot(elements, screenshotBase64 = null)
        assertSame(noShot, active.enrich(noShot, force = true))

        val blankShot = snapshot(elements, screenshotBase64 = "  ")
        assertSame(blankShot, active.enrich(blankShot, force = true))

        val zeroDims = snapshot(elements, screenshotWidth = 0, screenshotHeight = 0)
        assertSame(zeroDims, active.enrich(zeroDims, force = true))

        val secure = snapshot(elements, secureBlocked = true)
        assertSame(secure, active.enrich(secure, force = true))

        val sensitive = snapshot(elements, hasSensitiveField = true)
        assertSame(sensitive, active.enrich(sensitive, force = true))

        val already = snapshot(elements, ocrApplied = true)
        assertSame(already, active.enrich(already, force = true))

        assertEquals(0, recognizer.calls)
    }

    @Test
    fun emptyResultsOrRecognitionErrorReturnsOriginalSnapshot() = runBlocking {
        val elements = listOf(treeElement(1, "返回"))
        val original = snapshot(elements)

        val emptyRecognizer = FakeRecognizer(results = emptyList())
        assertSame(original, enricher(emptyRecognizer).enrich(original))

        val failing = FakeRecognizer(error = IllegalStateException("decode failed"))
        assertSame(original, enricher(failing).enrich(original))
        assertEquals(1, failing.calls)
    }

    @Test
    fun idsContinueFromMaxTreeIdAndOcrCountIsCapped() = runBlocking {
        val recognizer = FakeRecognizer(
            results = (0 until 100).map { RecognizedText("t$it", 1, 1, 10, 10, 0.9f) },
        )
        val original = snapshot(elements = listOf(treeElement(7, "a"), treeElement(12, "b")))
        val out = enricher(recognizer).enrich(original)
        assertTrue(out.ocrApplied)
        val ocr = out.elements.filter { it.source == "ocr" }
        assertEquals(SnapshotOcrEnricher.MAX_OCR_ELEMENTS, ocr.size)
        assertEquals(13, ocr.first().id)
        assertEquals(12 + SnapshotOcrEnricher.MAX_OCR_ELEMENTS, ocr.last().id)
    }

    @Test
    fun overlappingSameTextOcrElementIsSkippedAndAdjacentTreeNegativeStaysRejected() = runBlocking {
        val titleBounds = fakeRect(10, 110, 90, 150)
        val valueBounds = fakeRect(10, 150, 90, 190)
        val recognizer = FakeRecognizer(
            results = listOf(
                RecognizedText("发送成功", 10, 110, 90, 150, 0.99f),
                RecognizedText("发送成功", 10, 300, 90, 340, 0.90f),
                RecognizedText("新内容", 10, 400, 90, 440, 0.90f),
            ),
        )
        val original = snapshot(
            elements = listOf(
                treeElement(1, "发送成功", titleBounds),
                treeElement(2, "false", valueBounds),
            ),
            pageText = "发送成功\nfalse",
            width = 460,
            height = 1024,
        )
        val out = enricher(recognizer).enrich(original)
        assertTrue(out.ocrApplied)
        // Overlapping same-text OCR copy is skipped; non-overlapping same text and new text stay.
        assertEquals(
            listOf("发送成功", "false", "发送成功", "新内容"),
            out.elements.map { it.text },
        )
        assertFalse(
            "overlapping duplicate OCR title must not resurrect the rejected result",
            out.containsText("发送成功"),
        )
    }

    @Test
    fun descriptionCarriedNegatedSuccessBlocksOverlappingOcrCopy() = runBlocking {
        val bounds = fakeRect(10, 110, 90, 150)
        val recognizer = FakeRecognizer(
            results = listOf(RecognizedText("发送成功", 10, 110, 90, 150, 0.99f)),
        )
        val original = snapshot(
            elements = listOf(treeElement(1, "状态", bounds, description = "发送成功 false")),
            pageText = "状态\n发送成功 false",
            width = 460,
            height = 1024,
        )
        val out = enricher(recognizer).enrich(original, force = true)
        assertEquals("description-carried title OCR copy must be skipped", 1, out.elements.size)
        assertFalse("no OCR copy may become a new success anchor",
            out.elements.any { it.source == "ocr" })
        assertFalse(out.containsText("发送成功"))
        assertFalse(out.containsText("发送成功！"))
    }

    @Test
    fun punctuationVariantOcrCopyOfNegatedTreeResultIsSkipped() = runBlocking {
        val bounds = fakeRect(10, 110, 90, 150)
        val recognizer = FakeRecognizer(
            results = listOf(RecognizedText("发送成功！", 10, 110, 90, 150, 0.99f)),
        )
        val original = snapshot(
            elements = listOf(treeElement(1, "发送成功", bounds, description = "false")),
            pageText = "发送成功\nfalse",
            width = 460,
            height = 1024,
        )
        val out = enricher(recognizer).enrich(original, force = true)
        assertEquals("punctuation-variant OCR title copy must be skipped", 1, out.elements.size)
        assertFalse(out.containsText("发送成功"))
        assertFalse(out.containsText("发送成功！"))
    }

    @Test
    fun positiveTreeResultStillRejectsNothingAndNonSuccessOcrOnNegatedOverlapStays() = runBlocking {
        val titleBounds = fakeRect(10, 110, 90, 150)
        val recognizer = FakeRecognizer(
            results = listOf(
                RecognizedText("发送成功！", 10, 110, 90, 150, 0.99f),
                RecognizedText("确定", 10, 110, 90, 150, 0.95f),
            ),
        )
        val original = snapshot(
            elements = listOf(treeElement(1, "发送成功", titleBounds, description = "true")),
            pageText = "发送成功\ntrue",
            width = 460,
            height = 1024,
        )
        val out = enricher(recognizer).enrich(original, force = true)
        assertTrue(out.ocrApplied)
        assertEquals(
            "only the non-success OCR text stays; duplicate success title is skipped",
            listOf("发送成功", "确定"),
            out.elements.map { it.text },
        )
        assertTrue(out.containsText("发送成功"))
        assertFalse(out.containsText("发送成功！"))
    }

    @Test
    fun findPrefersTreeElementOverOcrElement() = runBlocking {
        val recognizer = FakeRecognizer(
            results = listOf(
                RecognizedText("设置", 10, 20, 100, 60, 0.98f),
                RecognizedText("电池", 10, 100, 80, 120, 0.97f),
            ),
        )
        val original = snapshot(elements = listOf(treeElement(1, "设置")))
        val out = enricher(recognizer).enrich(original)
        val treeHit = out.find(Selector(text = "设置"))
        assertNotNull(treeHit)
        assertEquals("tree", treeHit!!.source)
        val ocrHit = out.find(Selector(text = "电池"))
        assertNotNull(ocrHit)
        assertEquals("ocr", ocrHit!!.source)
        assertNull(out.find(Selector(text = "不存在的文本")))
    }

    @Test
    fun promptTextKeepsOcrSectionWhenTreeExceedsDisplayLimit() = runBlocking {
        val elements = (1..120).map { treeElement(it, "条目$it", Rect(0, 0, 20, 20)) }
        val recognizer = FakeRecognizer(results = listOf(RecognizedText("OCR尾部文本", 10, 900, 100, 940, 0.95f)))
        val out = enricher(recognizer).enrich(snapshot(elements = elements), force = true)
        val prompt = out.promptText()
        assertTrue(prompt.contains("已省略 20 个元素"))
        assertTrue(prompt.contains("OCR尾部文本"))
        assertNotNull(out.element(121))
    }
}
