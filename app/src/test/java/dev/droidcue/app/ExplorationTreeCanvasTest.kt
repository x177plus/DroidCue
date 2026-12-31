package dev.droidcue.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Base64
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.agent.CanvasScreenChangePolicy
import dev.droidcue.app.agent.RouteBudgetPolicy
import dev.droidcue.app.provider.ModelToolCall
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * P0-1 / P2-15: canvas exploration-tree identity uses a noise-resistant visual signature (not the
 * static accessibility tree), point-region signatures are compact/pixel-free, and action
 * signatures distinguish list items/OCR jitter/full type text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExplorationTreeCanvasTest {
    private val gridWidth = CanvasScreenChangePolicy.GRID_WIDTH
    private val gridHeight = CanvasScreenChangePolicy.GRID_HEIGHT
    private val cells = CanvasScreenChangePolicy.CELL_COUNT

    private fun frame(base: Int = 80): IntArray = IntArray(cells) { base }

    private fun paintRect(
        frame: IntArray,
        leftCol: Int,
        topRow: Int,
        rightCol: Int,
        bottomRow: Int,
        shade: Int,
    ) {
        for (row in topRow..bottomRow) {
            for (col in leftCol..rightCol) {
                frame[row * gridWidth + col] = shade
            }
        }
    }

    private fun pngBase64(base: Int, rect: Rect? = null, rectShade: Int = 220): String {
        val bitmap = Bitmap.createBitmap(gridWidth, gridHeight, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(base, base, base))
        if (rect != null) {
            for (y in rect.top until rect.bottom) {
                for (x in rect.left until rect.right) {
                    bitmap.setPixel(x, y, Color.rgb(rectShade, rectShade, rectShade))
                }
            }
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun canvasSnapshot(id: String, screenshot: String): UiSnapshot = UiSnapshot(
        id = id,
        packageName = "com.example.game",
        windowPackages = listOf("com.example.game"),
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = emptyList(),
        pageText = "",
        fingerprint = "same-tree-fingerprint",
        busy = false,
        hasSensitiveField = false,
        screenshotBase64 = screenshot,
        screenshotWidth = gridWidth,
        screenshotHeight = gridHeight,
        windowIdentity = "win-game",
    )

    private fun element(
        id: Int,
        text: String,
        bounds: Rect,
        viewId: String = "",
        source: String = "tree",
        clickable: Boolean = true,
    ): ScreenElement = ScreenElement(
        id = id,
        text = text,
        description = "",
        hint = "",
        viewId = viewId,
        className = "android.widget.TextView",
        bounds = bounds,
        clickable = clickable,
        longClickable = false,
        scrollable = false,
        editable = false,
        checkable = false,
        checked = false,
        enabled = true,
        packageName = "com.example.app",
        source = source,
    )

    private fun snapshot(elements: List<ScreenElement>): UiSnapshot = UiSnapshot(
        id = "S1",
        packageName = "com.example.app",
        windowPackages = listOf("com.example.app"),
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = elements,
        pageText = "",
        fingerprint = "fp",
        busy = false,
        hasSensitiveField = false,
        windowIdentity = "win-1",
    )

    @Test
    fun visualSignatureIsStableUnderSmallNoiseAndChangesWithContent() {
        val base = frame(80)
        val noisy = base.copyOf()
        for (i in 0 until 40) noisy[i] = 88
        val sigBase = CanvasScreenChangePolicy.visualSignature(base)
        assertNotNull(sigBase)
        assertEquals("small compression/animation noise must keep the same node signature", sigBase, CanvasScreenChangePolicy.visualSignature(noisy))
        val changed = frame(80)
        paintRect(changed, 30, 10, 80, 50, 220)
        assertNotEquals("confirmed visual change must produce a different state signature", sigBase, CanvasScreenChangePolicy.visualSignature(changed))
        assertNull(CanvasScreenChangePolicy.visualSignature(IntArray(10)))
    }

    @Test
    fun pointSignatureStabilizesUnderSmallNoiseAndDistinguishesSamePointRegions() {
        val base = frame(32)
        val sigBase = CanvasScreenChangePolicy.pointSignature(base, 500.0, 500.0)
        assertNotNull(sigBase)
        assertEquals(16, sigBase!!.length)
        val noisy = base.copyOf()
        // A few cells within the click window change by < CELL_DELTA noise.
        for (x in 58..63) noisy[34 * gridWidth + x] = 36
        assertEquals(
            "small noise at the action point must not change the region signature",
            sigBase,
            CanvasScreenChangePolicy.pointSignature(noisy, 500.0, 500.0),
        )
        val changed = base.copyOf()
        paintRect(changed, 56, 32, 74, 42, 220)
        assertNotEquals(
            "same position on a different screen region must produce a different signature",
            sigBase,
            CanvasScreenChangePolicy.pointSignature(changed, 500.0, 500.0),
        )
        assertNull(CanvasScreenChangePolicy.pointSignature(null as String?, 500.0, 500.0))
    }

    @Test
    fun canvasScreenKeyUsesVisualStateInsteadOfStaticTreeFingerprint() {
        val frameA = pngBase64(base = 40)
        val frameB = pngBase64(base = 40, rect = Rect(20, 10, 110, 60), rectShade = 220)
        val snapA = canvasSnapshot("A", frameA)
        val snapB = canvasSnapshot("B", frameB)
        val keyA = RouteBudgetPolicy.screenKey(snapA)
        val keyA2 = RouteBudgetPolicy.screenKey(snapA.copy(id = "A2", screenshotBase64 = pngBase64(base = 40)))
        val keyB = RouteBudgetPolicy.screenKey(snapB)
        assertTrue("canvas key must be visual-state based: $keyA", keyA.contains("|visual:"))
        assertEquals("same pixels reuse the same visual node", keyA, keyA2)
        assertNotEquals("visually changed canvas maps to a new node key", keyA, keyB)

        // Semantic pages keep the accessibility-tree fingerprint identity.
        val semantic = snapA.copy(
            elements = listOf(element(1, "开始游戏", Rect(10, 10, 200, 120), viewId = "id/start")),
            screenshotBase64 = frameB,
        )
        assertFalse(RouteBudgetPolicy.screenKey(semantic).contains("|visual:"))
    }

    @Test
    fun actionSignatureDistinguishesListItemsOcrJitterAndFullTypeText() {
        val item = element(1, "删除", Rect(0, 100, 1000, 200))
        val snapA = snapshot(listOf(item))
        val call = ModelToolCall(
            "a",
            "tap",
            buildJsonObject {
                put("snapshotId", "S1")
                put("elementId", 1)
            },
        )
        // Same text, no viewId, different list item bounds -> different edges.
        val snapB = snapshot(listOf(item.copy(bounds = Rect(0, 400, 1000, 500))))
        assertNotEquals(
            RouteBudgetPolicy.actionSignature(call, snapA),
            RouteBudgetPolicy.actionSignature(call, snapB),
        )
        // Small bounds jitter within the same 50-unit bucket stays one edge.
        val snapJitter = snapshot(listOf(item.copy(bounds = Rect(0, 104, 1000, 205))))
        assertEquals(
            RouteBudgetPolicy.actionSignature(call, snapA),
            RouteBudgetPolicy.actionSignature(call, snapJitter),
        )

        // OCR coordinates are quantized so jitter cannot bypass dedupe.
        val ocr = item.copy(text = "确定", source = "ocr", bounds = Rect(400, 500, 500, 550))
        val ocrJitter = ocr.copy(bounds = Rect(405, 505, 505, 555))
        assertEquals(
            RouteBudgetPolicy.actionSignature(call, snapshot(listOf(ocr))),
            RouteBudgetPolicy.actionSignature(call, snapshot(listOf(ocr, ocrJitter))),
        )

        // type identity hashes the full text, not only its first 48 chars.
        val prefix = "长".repeat(48)
        val typeA = ModelToolCall(
            "t1",
            "type",
            buildJsonObject {
                put("snapshotId", "S1")
                put("elementId", 1)
                put("text", prefix + "甲")
            },
        )
        val typeB = ModelToolCall(
            "t2",
            "type",
            buildJsonObject {
                put("snapshotId", "S1")
                put("elementId", 1)
                put("text", prefix + "乙")
            },
        )
        assertNotEquals(
            RouteBudgetPolicy.actionSignature(typeA, snapA),
            RouteBudgetPolicy.actionSignature(typeB, snapA),
        )

        // Coordinate taps use 50-unit buckets: small jitter collapses to the same edge.
        val tapA = ModelToolCall(
            "x1",
            "tap",
            buildJsonObject {
                put("snapshotId", "S1")
                put("x", 501)
                put("y", 500)
            },
        )
        val tapB = ModelToolCall(
            "x2",
            "tap",
            buildJsonObject {
                put("snapshotId", "S1")
                put("x", 512)
                put("y", 508)
            },
        )
        assertEquals(
            RouteBudgetPolicy.actionSignature(tapA, snapA),
            RouteBudgetPolicy.actionSignature(tapB, snapA),
        )
    }
}
