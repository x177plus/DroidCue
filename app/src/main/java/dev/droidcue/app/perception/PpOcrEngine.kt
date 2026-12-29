package dev.droidcue.app.perception

import android.content.Context
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Android implementation of [TextRecognizer] backed by the downloadable PP-OCRv6 Small pack.
 * Decodes the in-memory screenshot, runs the pure-JVM pipeline on Dispatchers.Default, never persists the image.
 */
class PpOcrEngine(
    context: Context,
    private val models: OcrModelManager,
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) : TextRecognizer, AutoCloseable {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private val deadlineGate = OcrDeadlineGate(clock)

    @Volatile
    private var pipeline: PpOcrPipeline? = null

    @Volatile
    private var dict: List<String>? = null

    override val available: Boolean
        get() = models.isReady()

    override suspend fun recognize(
        imageJpeg: ByteArray,
        width: Int,
        height: Int,
        deadlineElapsedMs: Long?,
    ): List<RecognizedText> {
        if (imageJpeg.isEmpty()) return emptyList()
        val result = deadlineGate.withDeadline(deadlineElapsedMs, mutex) {
            withContext(Dispatchers.Default) {
                if (deadlineGate.expired(deadlineElapsedMs)) return@withContext emptyList()
                if (!models.isReady()) return@withContext emptyList()
                val options = BitmapFactory.Options().apply {
                    inScaled = false
                    inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                }
                val bitmap = runCatching { BitmapFactory.decodeByteArray(imageJpeg, 0, imageJpeg.size, options) }.getOrNull()
                    ?: return@withContext emptyList()
                try {
                    if (deadlineGate.expired(deadlineElapsedMs)) return@withContext emptyList()
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    val rgb = RgbImage.fromArgb(bitmap.width, bitmap.height, pixels)
                    // H-02: never start inference after the deadline elapsed.
                    if (deadlineGate.expired(deadlineElapsedMs)) return@withContext emptyList()
                    val active = ensurePipeline() ?: return@withContext emptyList()
                    // Model initialization (ONNX sessions) is synchronous and may cross the deadline;
                    // re-check before loading the dictionary and before starting inference.
                    if (deadlineGate.expired(deadlineElapsedMs)) return@withContext emptyList()
                    val dict = ensureDict()
                    if (deadlineGate.expired(deadlineElapsedMs)) return@withContext emptyList()
                    val result = active.recognizeWithinDeadline(rgb, dict, deadlineElapsedMs, clock)
                    // H-02: crossing the deadline at any pipeline stage aborts and discards late output.
                    if (result.aborted || deadlineGate.expired(deadlineElapsedMs)) emptyList() else result.texts
                } finally {
                    bitmap.recycle()
                }
            }
        }
        return result ?: emptyList()
    }

    private fun ensureDict(): List<String> {
        dict?.let { return it }
        val loaded = appContext.assets.open(OcrModels.DICT_ASSET).bufferedReader(Charsets.UTF_8).use { it.readLines() }
        dict = loaded
        return loaded
    }

    private fun ensurePipeline(): PpOcrPipeline? {
        pipeline?.let { return it }
        val det = models.modelFile(OcrModels.DET_MODEL)
        val rec = models.modelFile(OcrModels.REC_MODEL)
        if (!det.isFile || !rec.isFile) return null
        val created = PpOcrPipeline(det.absolutePath, rec.absolutePath)
        pipeline = created
        return created
    }

    /** Releases ONNX Runtime sessions; the next recognize() call reloads them lazily. */
    @Synchronized
    fun release() {
        val active = pipeline
        pipeline = null
        runCatching { active?.close() }
    }

    override fun close() = release()
}
