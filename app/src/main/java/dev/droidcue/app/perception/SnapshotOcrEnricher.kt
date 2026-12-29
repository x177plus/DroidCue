package dev.droidcue.app.perception

import android.graphics.Rect
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.VisibleTextMatcher
import dev.droidcue.app.data.SettingsStore
import kotlinx.coroutines.CancellationException
import java.util.Base64
import kotlin.math.roundToInt

/**
 * Fuses offline OCR text into a [UiSnapshot] as synthetic elements with source="ocr".
 * Runs only when OCR is enabled, the model pack is ready, a screenshot is present, and the page is not
 * secure-blocked or sensitive. By default only sparse accessibility trees (< 6 labeled elements) trigger OCR.
 */
class SnapshotOcrEnricher internal constructor(
    private val recognizer: TextRecognizer?,
    private val modelReady: () -> Boolean,
    private val ocrEnabled: () -> Boolean,
    private val rectFactory: (Int, Int, Int, Int) -> Rect,
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private fun deadlineExpired(deadlineElapsedMs: Long?): Boolean =
        deadlineElapsedMs != null && clock() >= deadlineElapsedMs
    constructor(
        recognizer: TextRecognizer?,
        ocrModels: OcrModelManager,
        settings: SettingsStore,
    ) : this(
        recognizer = recognizer,
        modelReady = { ocrModels.isReady() },
        ocrEnabled = { settings.state.value.ocrEnabled },
        rectFactory = { left, top, right, bottom -> Rect(left, top, right, bottom) },
    )

    fun available(): Boolean = ocrEnabled() && modelReady() && recognizer?.available == true

    suspend fun enrich(
        snapshot: UiSnapshot,
        force: Boolean = false,
        deadlineElapsedMs: Long? = null,
    ): UiSnapshot {
        if (!available()) return snapshot
        if (snapshot.ocrApplied) return snapshot
        if (snapshot.secureBlocked || snapshot.hasSensitiveField) return snapshot
        if (deadlineExpired(deadlineElapsedMs)) return snapshot
        val screenshotBase64 = snapshot.screenshotBase64
        if (screenshotBase64.isNullOrBlank()) return snapshot
        if (snapshot.screenshotWidth <= 0 || snapshot.screenshotHeight <= 0) return snapshot
        val treeElements = snapshot.elements.filter { it.source != "ocr" }
        if (!force) {
            val labeled = treeElements.count { it.label.isNotBlank() }
            if (labeled >= SPARSE_LABEL_THRESHOLD) return snapshot
        }
        val bytes = try {
            Base64.getDecoder().decode(screenshotBase64)
        } catch (e: Exception) {
            return snapshot
        }
        if (deadlineExpired(deadlineElapsedMs)) return snapshot
        val recognized = try {
            recognizer?.recognize(bytes, snapshot.screenshotWidth, snapshot.screenshotHeight, deadlineElapsedMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return snapshot
        // H-02: OCR inference may have consumed the remaining budget; never fuse late OCR results.
        if (deadlineExpired(deadlineElapsedMs)) return snapshot
        val usable = recognized.filter { it.text.isNotBlank() }.take(MAX_OCR_ELEMENTS)
        if (usable.isEmpty()) return snapshot

        val tree = treeElements.take(MAX_TREE_ELEMENTS)
        val maxId = treeElements.maxOfOrNull { it.id } ?: 0
        val sx = snapshot.width.toFloat() / snapshot.screenshotWidth.toFloat()
        val sy = snapshot.height.toFloat() / snapshot.screenshotHeight.toFloat()
        val treeTextAnchors = treeElements.mapNotNull { treeElement ->
            val treeBounds = treeElement.bounds ?: return@mapNotNull null
            // M-1 residual (v0.15.25): anchors cover every completeTextContext field (not just
            // text/label), including individual lines, normalized for punctuation/whitespace so
            // "发送成功" vs "发送成功！" and description-carried results are recognized as copies.
            val fields = listOf(
                treeElement.text, treeElement.description, treeElement.hint,
                treeElement.labelHint, treeElement.label,
            ) + treeElement.completeTextContext().lines()
            val texts = fields
                .flatMap { listOf(it) + it.lines() }
                .map(::normalizeForComparison)
                .filter { it.isNotEmpty() }
                .distinct()
            val context = treeElement.completeTextContext()
            val negatedSuccess = VisibleTextMatcher.containsSuccessMarker(context) &&
                VisibleTextMatcher.looksLikeFailure(context)
            if (texts.isEmpty() && !negatedSuccess) null
            else TreeTextAnchor(treeBounds, texts, negatedSuccess)
        }
        val ocrElements = buildList {
            usable.forEach { item ->
                val bounds = rectFactory(
                    (item.left * sx).roundToInt(),
                    (item.top * sy).roundToInt(),
                    (item.right * sx).roundToInt(),
                    (item.bottom * sy).roundToInt(),
                )
                // M-1 residual: skip OCR copies overlapping an existing tree element with the same
                // (punctuation/whitespace-normalized) text or field, and never let a success OCR
                // copy become a new independent result anchor over a tree success+negation element.
                val normalizedText = normalizeForComparison(item.text)
                val duplicateOfTree = treeTextAnchors.any { anchor ->
                    if (!boundsOverlap(anchor.bounds, bounds)) return@any false
                    if (anchor.negatedSuccess && VisibleTextMatcher.containsSuccessMarker(item.text)) {
                        return@any true
                    }
                    if (normalizedText.isEmpty()) return@any false
                    anchor.normalizedTexts.any { anchorText ->
                        normalizedText == anchorText ||
                            (normalizedText.length >= 2 && anchorText.length >= 2 &&
                                (anchorText.contains(normalizedText) || normalizedText.contains(anchorText)))
                    }
                }
                if (duplicateOfTree) return@forEach
                add(
                    ScreenElement(
                        id = maxId + 1 + size,
                        text = item.text,
                        description = "",
                        hint = "",
                        viewId = "",
                        className = "ocr",
                        bounds = bounds,
                        clickable = true,
                        longClickable = false,
                        scrollable = false,
                        editable = false,
                        checkable = false,
                        checked = false,
                        enabled = true,
                        packageName = snapshot.packageName,
                        source = "ocr",
                    )
                )
            }
        }
        if (ocrElements.isEmpty()) return snapshot
        val ocrText = ocrElements.joinToString("\n") { it.text }
        val pageText = if (snapshot.pageText.isBlank()) ocrText else snapshot.pageText + "\n" + ocrText
        return snapshot.copy(
            elements = tree + ocrElements,
            pageText = pageText,
            ocrApplied = true,
        )
    }

    private fun normalizeForComparison(text: String): String =
        text.replace(Regex("[\\s\\p{P}]+"), "").lowercase()

    private fun boundsOverlap(a: Rect, b: Rect): Boolean =
        a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    private data class TreeTextAnchor(
        val bounds: Rect,
        val normalizedTexts: List<String>,
        val negatedSuccess: Boolean,
    )

    companion object {
        const val SPARSE_LABEL_THRESHOLD = 6
        const val MAX_TREE_ELEMENTS = 120
        const val MAX_OCR_ELEMENTS = 80
    }
}
