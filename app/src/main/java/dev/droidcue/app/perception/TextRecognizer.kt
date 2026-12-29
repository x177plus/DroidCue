package dev.droidcue.app.perception

/**
 * Text recognition hook reserved for the optional offline OCR model pack (PRD FR-P12).
 *
 * v1 does not bundle any OCR model, ONNX Runtime, or OpenCV. A future optional
 * model pack (e.g. PP-OCRv6 Small/Tiny) can implement this interface and be fused
 * with accessibility-tree nodes; it must never run on hard-protected apps or
 * password/OTP screens.
 */
interface TextRecognizer {
    val available: Boolean

    /**
     * Recognizes text from an in-memory JPEG screenshot.
     * Implementations must not persist the image.
     */
    suspend fun recognize(
        imageJpeg: ByteArray,
        width: Int,
        height: Int,
        /** H-02: absolute monotonic deadline bounding mutex wait + inference; null keeps legacy behavior. */
        deadlineElapsedMs: Long? = null,
    ): List<RecognizedText>
}

data class RecognizedText(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val confidence: Float,
    val source: String = "ocr",
)
