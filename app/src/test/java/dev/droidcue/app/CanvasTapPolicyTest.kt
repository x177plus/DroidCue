package dev.droidcue.app

import android.app.Application
import android.graphics.Rect
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.orientSnapshotSize
import dev.droidcue.app.agent.CanvasTapPolicy
import dev.droidcue.app.agent.MainLoopRefineDecision
import dev.droidcue.app.agent.MainLoopTapRefinePolicy
import dev.droidcue.app.agent.RefineCropPolicy
import dev.droidcue.app.agent.VisionRefineResult
import dev.droidcue.app.agent.mapVisionRefinePoint
import dev.droidcue.app.provider.ModelDecision
import dev.droidcue.app.provider.ModelToolCall
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CanvasTapPolicyTest {
    private fun element(
        id: Int,
        text: String = "",
        description: String = "",
        bounds: Rect? = null,
        clickable: Boolean = false,
        longClickable: Boolean = false,
        scrollable: Boolean = false,
        editable: Boolean = false,
        checkable: Boolean = false,
        enabled: Boolean = true,
        source: String = "tree",
    ) = ScreenElement(
        id = id,
        text = text,
        description = description,
        hint = "",
        viewId = "",
        className = "android.view.View",
        bounds = bounds,
        clickable = clickable,
        longClickable = longClickable,
        scrollable = scrollable,
        editable = editable,
        checkable = checkable,
        checked = false,
        enabled = enabled,
        packageName = "com.example.game",
        source = source,
    )

    private fun snapshot(
        elements: List<ScreenElement>,
        width: Int = 1000,
        height: Int = 1000,
        pageText: String = "",
        screenshotWidth: Int = 0,
        screenshotHeight: Int = 0,
    ) = UiSnapshot(
        id = "s1",
        packageName = "com.example.game",
        windowPackages = listOf("com.example.game"),
        width = width,
        height = height,
        rotation = 0,
        timestamp = 1L,
        elements = elements,
        pageText = pageText,
        fingerprint = "fp",
        busy = false,
        hasSensitiveField = false,
        screenshotWidth = screenshotWidth,
        screenshotHeight = screenshotHeight,
        secureProbed = true,
        windowIdentity = "id=1|title=Game|class=MainActivity",
    )

    @Test
    fun canvasPagesIncludeEmptyTreeAndFullscreenUnlabeledControls() {
        assertTrue(CanvasTapPolicy.isCanvasLike(snapshot(emptyList())))
        val fullscreenClickable = element(1, bounds = Rect(0, 0, 1000, 1000), clickable = true)
        assertTrue(CanvasTapPolicy.isCanvasLike(snapshot(listOf(fullscreenClickable))))
        val fullscreenInert = element(2, bounds = Rect(0, 0, 1000, 1000))
        assertTrue("unlabeled inert fullscreen container is canvas-like", CanvasTapPolicy.isCanvasLike(snapshot(listOf(fullscreenInert))))
        // A small actionable node is usable semantics, so the page is not canvas-like.
        val smallButton = element(3, bounds = Rect(10, 10, 110, 110), clickable = true)
        assertFalse(CanvasTapPolicy.isCanvasLike(snapshot(listOf(smallButton))))
        // A full-screen canvas root with only a sparse label (HUD/ad SDK text) stays canvas-like.
        val labeledFullscreen = element(4, text = "游戏", bounds = Rect(0, 0, 1000, 1000))
        assertTrue(CanvasTapPolicy.isCanvasLike(snapshot(listOf(labeledFullscreen))))
    }

    @Test
    fun scrollableAndSparseLabelClassificationMatchesCanvasContract() {
        // A single small scrollable node (no label / not clickable) is semantic, not canvas.
        val smallScrollable = element(1, bounds = Rect(700, 50, 900, 150), scrollable = true)
        assertFalse(CanvasTapPolicy.isCanvasLike(snapshot(listOf(smallScrollable))))
        assertFalse(
            "single scrollable must not take the canvas skip path",
            CanvasTapPolicy.shouldSkipCoordinateRefine(
                snapshot(listOf(smallScrollable)),
                xNorm = 800.0,
                yNorm = 100.0,
                canvasDeferRefineEnabled = true,
            ),
        )
        // HUD/ad labels on a full-screen canvas container do not turn the page semantic.
        val canvasRoot = element(1, bounds = Rect(0, 0, 1000, 1000))
        val hudLabel = element(2, text = "1200", bounds = Rect(20, 20, 120, 60))
        val adLabel = element(3, description = "广告", bounds = Rect(0, 900, 200, 960))
        val sparseCanvas = snapshot(
            listOf(canvasRoot, hudLabel, adLabel),
            pageText = "1200 广告",
        )
        assertTrue(CanvasTapPolicy.isCanvasLike(sparseCanvas))
        assertTrue(CanvasTapPolicy.shouldSkipCoordinateRefine(sparseCanvas, 800.0, 100.0))
        assertEquals(
            1280,
            CanvasTapPolicy.resolveScreenshotMaxSide(
                CanvasTapPolicy.ADAPTIVE_SCREENSHOT_MAX_SIDE,
                sparseCanvas.elements,
                sparseCanvas.width,
                sparseCanvas.height,
            ),
        )
        // OCR-only labels are synthetic observations and never count as accessibility semantics.
        val ocrOnly = element(4, text = "广告", bounds = Rect(0, 900, 200, 960), source = "ocr")
        assertTrue(CanvasTapPolicy.isCanvasLike(snapshot(listOf(canvasRoot, ocrOnly))))
        // Ordinary semantic page (list with labeled items + scrollable) stays semantic.
        val listItem1 = element(5, text = "设置", bounds = Rect(0, 100, 1000, 220), clickable = true)
        val listItem2 = element(6, text = "通知", bounds = Rect(0, 220, 1000, 340), clickable = true)
        val scrollList = element(7, bounds = Rect(0, 80, 1000, 2400), scrollable = true)
        val semanticList = snapshot(
            listOf(scrollList, listItem1, listItem2),
            width = 1000,
            height = 2400,
            pageText = "设置 通知",
        )
        assertFalse(CanvasTapPolicy.isCanvasLike(semanticList))
        assertFalse(
            CanvasTapPolicy.shouldSkipCoordinateRefine(
                semanticList,
                500.0,
                700.0,
                canvasDeferRefineEnabled = true,
            ),
        )
        // Label-only semantic pages (3+ labeled nodes) stay semantic.
        val text1 = element(8, text = "第一段", bounds = Rect(0, 0, 900, 100))
        val text2 = element(9, text = "第二段", bounds = Rect(0, 100, 900, 200))
        val text3 = element(10, text = "第三段", bounds = Rect(0, 200, 900, 300))
        val textPage = snapshot(listOf(text1, text2, text3), pageText = "第一段 第二段 第三段")
        assertFalse(CanvasTapPolicy.isCanvasLike(textPage))
    }

    @Test
    fun canvasPagesDeferPreDispatchRefineByDefaultAndCanRestoreForcedRefine() {
        // P1: canvas coordinate taps defer the crop refine to post-tap feedback (no mandatory
        // pre-dispatch model call), while the rollback switch restores the old forced pass.
        assertTrue(
            CanvasTapPolicy.shouldSkipCoordinateRefine(snapshot(emptyList()), 500.0, 500.0),
        )
        val fullscreenClickable = element(1, bounds = Rect(0, 0, 1000, 1000), clickable = true)
        val canvas = snapshot(listOf(fullscreenClickable), pageText = "游戏界面")
        assertTrue(CanvasTapPolicy.isCanvasLike(canvas))
        assertTrue(CanvasTapPolicy.shouldSkipCoordinateRefine(canvas, 878.0, 60.0))
        assertFalse(
            "rollback / forced pre-dispatch refine must not skip",
            CanvasTapPolicy.shouldSkipCoordinateRefine(canvas, 878.0, 60.0, canvasDeferRefineEnabled = false),
        )
    }

    @Test
    fun semanticPageSkipsOnlyOnSmallNonScrollableActionableOrLabeledLeaf() {
        // 60dp button on a 1080x2400 screen (density ~2.75 => ~165px square).
        val button = element(1, text = "确定", bounds = Rect(800, 100, 965, 265), clickable = true)
        val semantic = snapshot(listOf(button), width = 1080, height = 2400, pageText = "设置")
        assertFalse(CanvasTapPolicy.isCanvasLike(semantic))
        val centerX = 882.5 / 1080.0 * 1000.0
        val centerY = 182.5 / 2400.0 * 1000.0
        assertTrue(CanvasTapPolicy.shouldSkipCoordinateRefine(semantic, centerX, centerY))
        assertFalse("outside point must not skip", CanvasTapPolicy.shouldSkipCoordinateRefine(semantic, 100.0, 900.0))

        // Full-screen container hit inside a semantic page (3 labeled nodes make it semantic).
        val container = element(2, bounds = Rect(0, 0, 1000, 1000), clickable = true)
        val labelNode = element(3, text = "设置", bounds = Rect(0, 0, 100, 100))
        val labelNode2 = element(11, text = "通知", bounds = Rect(0, 100, 100, 200))
        val labelNode3 = element(12, text = "关于", bounds = Rect(0, 200, 100, 300))
        val containerPage = snapshot(
            listOf(container, labelNode, labelNode2, labelNode3),
            pageText = "设置 通知 关于",
        )
        assertFalse(CanvasTapPolicy.isCanvasLike(containerPage))
        assertFalse(CanvasTapPolicy.shouldSkipCoordinateRefine(containerPage, 800.0, 500.0))
        // Sparse labels on a full-screen canvas root are canvas-like and defer the refine.
        val sparseCanvas = snapshot(listOf(container, labelNode), pageText = "设置")
        assertTrue(CanvasTapPolicy.isCanvasLike(sparseCanvas))
        assertTrue(CanvasTapPolicy.shouldSkipCoordinateRefine(sparseCanvas, 800.0, 500.0))

        // Scrollable list hit.
        val scrollList = element(
            4,
            bounds = Rect(700, 50, 900, 150),
            scrollable = true,
        )
        val scrollPage = snapshot(
            listOf(scrollList, element(5, text = "标题", bounds = Rect(0, 0, 100, 100))),
            pageText = "列表",
        )
        assertFalse(CanvasTapPolicy.isCanvasLike(scrollPage))
        assertFalse(CanvasTapPolicy.shouldSkipCoordinateRefine(scrollPage, 800.0, 100.0))

        // Element without bounds never matches/skips.
        val noBounds = element(6, clickable = true, bounds = null)
        val noBoundsPage = snapshot(
            listOf(noBounds, element(7, text = "标题", bounds = Rect(0, 0, 100, 100))),
            pageText = "标题",
        )
        assertFalse(CanvasTapPolicy.isCanvasLike(noBoundsPage))
        assertFalse(CanvasTapPolicy.shouldSkipCoordinateRefine(noBoundsPage, 500.0, 500.0))

        // Large labeled button (>15% of screen) is a big container, not a skippable leaf.
        val bigButton = element(8, text = "大按钮", bounds = Rect(600, 0, 1000, 500), clickable = true)
        val bigPage = snapshot(listOf(bigButton), pageText = "大按钮")
        assertFalse(CanvasTapPolicy.shouldSkipCoordinateRefine(bigPage, 800.0, 250.0))
    }

    @Test
    fun adaptiveScreenshotResolutionUses1280OnCanvasAnd768OnSemanticPages() {
        val canvasElements = listOf(element(1, bounds = Rect(0, 0, 2400, 1080), clickable = true))
        assertEquals(
            1280,
            CanvasTapPolicy.resolveScreenshotMaxSide(
                CanvasTapPolicy.ADAPTIVE_SCREENSHOT_MAX_SIDE,
                canvasElements,
                2400,
                1080,
            ),
        )
        assertEquals(
            1280,
            CanvasTapPolicy.resolveScreenshotMaxSide(
                CanvasTapPolicy.ADAPTIVE_SCREENSHOT_MAX_SIDE,
                emptyList(),
                2400,
                1080,
            ),
        )
        val semanticElements = listOf(
            element(2, text = "设置", bounds = Rect(0, 0, 400, 120), clickable = true),
        )
        assertEquals(
            768,
            CanvasTapPolicy.resolveScreenshotMaxSide(
                CanvasTapPolicy.ADAPTIVE_SCREENSHOT_MAX_SIDE,
                semanticElements,
                2400,
                1080,
            ),
        )
        // Explicit sizes (secure probe / vision / detail) are untouched.
        assertEquals(64, CanvasTapPolicy.resolveScreenshotMaxSide(64, canvasElements, 2400, 1080))
        assertEquals(768, CanvasTapPolicy.resolveScreenshotMaxSide(768, canvasElements, 2400, 1080))
        assertEquals(1536, CanvasTapPolicy.resolveScreenshotMaxSide(1536, semanticElements, 2400, 1080))
    }

    @Test
    fun refineCropGeometryOutputSizeAndMappingRegressionAt1280And768() {
        val wide = RefineCropPolicy.geometry(1280, 720, 878.0, 60.0)
        assertNotNull(wide)
        wide!!
        assertEquals(845, wide.left)
        assertEquals(0, wide.top)
        assertEquals(435, wide.cropWidth)
        assertEquals(244, wide.cropHeight)
        assertEquals(1024 to 574, RefineCropPolicy.outputSize(wide.cropWidth, wide.cropHeight))

        val narrow = RefineCropPolicy.geometry(768, 432, 878.0, 60.0)
        assertNotNull(narrow)
        narrow!!
        assertEquals(507, narrow.left)
        assertEquals(0, narrow.top)
        assertEquals(261, narrow.cropWidth)
        assertEquals(146, narrow.cropHeight)
        assertEquals(1024 to 573, RefineCropPolicy.outputSize(narrow.cropWidth, narrow.cropHeight))

        val hd = RefineCropPolicy.geometry(2400, 1080, 878.0, 60.0)
        assertNotNull(hd)
        hd!!
        assertEquals(1584, hd.left)
        assertEquals(0, hd.top)
        assertEquals(816, hd.cropWidth)
        assertEquals(367, hd.cropHeight)
        assertEquals(1024 to 461, RefineCropPolicy.outputSize(hd.cropWidth, hd.cropHeight))

        // Round-trip normalized full-screen point -> local crop point -> mapped full-screen point.
        for ((fullW, fullH, geometry) in listOf(
            Triple(1280, 720, wide),
            Triple(768, 432, narrow),
        )) {
            val fullPx = 878.0 / 1000.0 * fullW
            val fullPy = 60.0 / 1000.0 * fullH
            val localX = (fullPx - geometry.left) / geometry.cropWidth * 1000.0
            val localY = (fullPy - geometry.top) / geometry.cropHeight * 1000.0
            val decision = ModelDecision(
                null,
                listOf(
                    ModelToolCall(
                        id = "t",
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
            )
            assertTrue("expected success at ${fullW}x$fullH: $mapped", mapped is VisionRefineResult.Success)
            mapped as VisionRefineResult.Success
            assertEquals(878.0, mapped.x, 0.05)
            assertEquals(60.0, mapped.y, 0.05)
        }
    }

    @Test
    fun crosshairPointMapsCoarsePointAndClampsAtCropEdges() {
        val fullW = 1280
        val fullH = 720
        val geometry = RefineCropPolicy.geometry(fullW, fullH, 878.0, 60.0)!!
        val (outW, outH) = RefineCropPolicy.outputSize(geometry.cropWidth, geometry.cropHeight)
        val point = RefineCropPolicy.crosshairPoint(
            coarseX = 878.0,
            coarseY = 60.0,
            fullWidth = fullW,
            fullHeight = fullH,
            geometry = geometry,
            outWidth = outW,
            outHeight = outH,
        )
        assertNotNull(point)
        point!!
        assertEquals(656.4f, point.first, 1.0f)
        assertEquals(101.6f, point.second, 1.0f)

        val topLeft = RefineCropPolicy.crosshairPoint(
            coarseX = 0.0,
            coarseY = 0.0,
            fullWidth = fullW,
            fullHeight = fullH,
            geometry = geometry,
            outWidth = outW,
            outHeight = outH,
        )!!
        assertEquals(0f, topLeft.first, 0.01f)
        assertEquals(0f, topLeft.second, 0.01f)

        val bottomRight = RefineCropPolicy.crosshairPoint(
            coarseX = 1000.0,
            coarseY = 1000.0,
            fullWidth = fullW,
            fullHeight = fullH,
            geometry = geometry,
            outWidth = outW,
            outHeight = outH,
        )!!
        assertTrue(bottomRight.first in 0f..(outW - 1).toFloat())
        assertTrue(bottomRight.second in 0f..(outH - 1).toFloat())

        val outOfRange = RefineCropPolicy.crosshairPoint(
            coarseX = 1300.0,
            coarseY = -200.0,
            fullWidth = fullW,
            fullHeight = fullH,
            geometry = geometry,
            outWidth = outW,
            outHeight = outH,
        )!!
        assertEquals((outW - 1).toFloat(), outOfRange.first, 0.01f)
        assertEquals(0f, outOfRange.second, 0.01f)

        val radius = RefineCropPolicy.markerRadius(1024, 1024)
        assertTrue("marker diameter should be ~20-36px: $radius", radius in 10f..18f)
        assertEquals(10f, RefineCropPolicy.markerRadius(1024, 461), 0.01f)
    }

    @Test
    fun mainLoopRefinePolicyAbortsCanvasNotFoundAndKeepsDocumentedFallbacks() {
        val canvasNotFound = MainLoopTapRefinePolicy.decide(
            canvasLike = true,
            result = VisionRefineResult.NotFound("裁剪图中找不到目标"),
            coarseX = 878.0,
            coarseY = 60.0,
        )
        assertTrue(canvasNotFound is MainLoopRefineDecision.Fail)
        assertTrue((canvasNotFound as MainLoopRefineDecision.Fail).message.contains("视觉精修未找到目标，未点击"))

        assertTrue(
            MainLoopTapRefinePolicy.decide(
                canvasLike = false,
                result = VisionRefineResult.NotFound("没找到"),
                coarseX = 800.0,
                coarseY = 100.0,
            ) is MainLoopRefineDecision.KeepCoarse,
        )
        // Documented main-loop tolerance: timeout/image failure keep coarse coordinates.
        assertEquals(
            MainLoopRefineDecision.KeepCoarse("timeout"),
            MainLoopTapRefinePolicy.decide(true, VisionRefineResult.Timeout, 800.0, 100.0),
        )
        assertEquals(
            MainLoopRefineDecision.KeepCoarse("failed"),
            MainLoopTapRefinePolicy.decide(true, VisionRefineResult.Failed("缺少当前截图"), 800.0, 100.0),
        )
        assertEquals(
            MainLoopRefineDecision.UseRefined(123.0, 456.0),
            MainLoopTapRefinePolicy.decide(true, VisionRefineResult.Success(123.0, 456.0), 800.0, 100.0),
        )
    }

    @Test
    fun tapMapDiagnosticsAndLandscapeSizeOrientation() {
        val snapshot = snapshot(
            elements = emptyList(),
            width = 2400,
            height = 1080,
            screenshotWidth = 1280,
            screenshotHeight = 576,
        )
        assertEquals(
            "x=878.0 y=60.0 px=2107,65 snap=2400x1080 shot=1280x576 canvas=true",
            CanvasTapPolicy.tapMapDiagnostics(snapshot, 878.0, 60.0),
        )
        // Orient 2400x1080 logical coordinates against a 1280-wide landscape screenshot, even if
        // getRealSize briefly reports portrait metrics.
        assertEquals(2400 to 1080, orientSnapshotSize(2400, 1080, 1280, 576))
        assertEquals(2400 to 1080, orientSnapshotSize(1080, 2400, 1280, 576))
        assertEquals(2400 to 1080, orientSnapshotSize(2400, 1080, 816, 367))
    }
}
