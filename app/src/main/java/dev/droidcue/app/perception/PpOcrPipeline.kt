package dev.droidcue.app.perception

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Row-major RGB image buffer: [r, g, b, r, g, b, ...] with 3 bytes per pixel (0..255 unsigned).
 */
class RgbImage(
    val width: Int,
    val height: Int,
    val rgb: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "invalid image size: ${width}x${height}" }
        require(rgb.size == width * height * 3) { "rgb buffer size mismatch: expected ${width * height * 3}, got ${rgb.size}" }
    }

    companion object {
        /** Builds an [RgbImage] from packed ARGB ints (e.g. Bitmap.getPixels / BufferedImage RGB). */
        fun fromArgb(width: Int, height: Int, argb: IntArray): RgbImage {
            require(argb.size == width * height) { "argb buffer size mismatch" }
            val out = ByteArray(width * height * 3)
            for (i in argb.indices) {
                val c = argb[i]
                val p = i * 3
                out[p] = ((c shr 16) and 0xFF).toByte()
                out[p + 1] = ((c shr 8) and 0xFF).toByte()
                out[p + 2] = (c and 0xFF).toByte()
            }
            return RgbImage(width, height, out)
        }
    }
}

/**
 * Pure-JVM PP-OCRv6 Small pipeline (det + rec) running on ONNX Runtime.
 * No Android dependencies, so it is exercised by JVM unit/integration tests.
 */
/** H-02: monotonic deadline tracker shared by OCR pipeline stage/box checkpoints. */
internal class OcrDeadlineTracker(
    private val deadlineElapsedMs: Long?,
    private val clock: () -> Long,
) {
    fun expired(): Boolean = deadlineElapsedMs != null && clock() >= deadlineElapsedMs
    fun active(): Boolean = !expired()
}

internal data class OcrTensorOutput(
    val shape: LongArray,
    val values: FloatArray,
)

/**
 * Minimal inference session boundary so the pipeline's absolute-deadline checkpoints (including
 * tensor creation before session.run) are exercised by controllable-delay fakes in unit tests.
 */
internal interface OcrInferenceSession : AutoCloseable {
    val inputName: String
    val outputName: String
    /**
     * Creates the input tensor, calls [beforeRun] after tensor creation and before inference,
     * then runs inference. Returns null without running when [beforeRun] returns false.
     */
    fun run(input: FloatArray, shape: LongArray, beforeRun: () -> Boolean): OcrTensorOutput?
}

internal fun interface OcrSessionLoader {
    fun load(modelPath: String): OcrInferenceSession
}

internal class OnnxOcrSessionLoader(private val intraOpThreads: Int) : OcrSessionLoader, AutoCloseable {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val options: OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(intraOpThreads)
        setInterOpNumThreads(1)
    }

    override fun load(modelPath: String): OcrInferenceSession {
        val session = env.createSession(modelPath, options)
        return OnnxOcrSession(env, session)
    }

    override fun close() {
        runCatching { options.close() }
    }
}

private class OnnxOcrSession(
    private val env: OrtEnvironment,
    private val session: OrtSession,
) : OcrInferenceSession {
    override val inputName: String = session.inputNames.first()
    override val outputName: String = session.outputNames.first()

    override fun run(input: FloatArray, shape: LongArray, beforeRun: () -> Boolean): OcrTensorOutput? {
        val inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape)
        try {
            if (!beforeRun()) return null
            session.run(mapOf(inputName to inputTensor)).use { result ->
                val output = result.get(outputName).orElseThrow {
                    IllegalStateException("missing output $outputName")
                } as OnnxTensor
                val outShape = output.info.shape
                var count = 1L
                outShape.forEach { count *= it }
                if (count <= 0L || count > Int.MAX_VALUE) {
                    throw IllegalStateException("invalid output shape ${outShape.contentToString()}")
                }
                val values = FloatArray(count.toInt())
                output.floatBuffer.get(values)
                return OcrTensorOutput(outShape, values)
            }
        } finally {
            inputTensor.close()
        }
    }

    override fun close() {
        runCatching { session.close() }
    }
}

class PpOcrPipeline private constructor(
    private val detModelPath: String,
    private val recModelPath: String,
    private val onnxLoader: OnnxOcrSessionLoader?,
    private val injectedLoader: OcrSessionLoader?,
) : AutoCloseable {
    constructor(
        detModelPath: String,
        recModelPath: String,
        intraOpThreads: Int = DEFAULT_INTRA_OP_THREADS,
    ) : this(detModelPath, recModelPath, OnnxOcrSessionLoader(intraOpThreads), null)

    internal constructor(
        detModelPath: String,
        recModelPath: String,
        sessionLoader: OcrSessionLoader,
    ) : this(detModelPath, recModelPath, null, sessionLoader)

    private val loader: OcrSessionLoader
        get() = onnxLoader ?: requireNotNull(injectedLoader)

    private var detSession: OcrInferenceSession? = null
    private var recSession: OcrInferenceSession? = null

    data class DeadlineResult(
        val texts: List<RecognizedText>,
        val aborted: Boolean,
        val abortStage: String? = null,
    )

    fun recognize(rgb: RgbImage, dict: List<String>): List<RecognizedText> =
        recognizeWithinDeadline(rgb, dict, deadlineElapsedMs = null).texts

    /**
     * H-02: deadline-aware OCR. Session initialization (det then rec), detection input prep /
     * tensor creation / run, post-processing, per-box crop / resize / tensor creation / run,
     * decoding and post-processing checkpoints all share one absolute deadline; crossing it at
     * any point aborts and discards partial output so late OCR can never be fused.
     */
    @Synchronized
    fun recognizeWithinDeadline(
        rgb: RgbImage,
        dict: List<String>,
        deadlineElapsedMs: Long?,
        clock: () -> Long = { System.nanoTime() / 1_000_000L },
    ): DeadlineResult {
        val deadline = OcrDeadlineTracker(deadlineElapsedMs, clock)
        if (deadline.expired()) return abortedResult("before_detection")
        val det = detSession ?: run {
            if (deadline.expired()) return abortedResult("before_detection_session_load")
            loader.load(detModelPath).also {
                detSession = it
                if (deadline.expired()) return abortedResult("after_detection_session_load")
            }
        }
        if (deadline.expired()) return abortedResult("after_detection_session_load")
        val rec = recSession ?: run {
            if (deadline.expired()) return abortedResult("before_recognition_session_load")
            loader.load(recModelPath).also {
                recSession = it
                if (deadline.expired()) return abortedResult("after_recognition_session_load")
            }
        }
        if (deadline.expired()) return abortedResult("after_recognition_session_load")
        val detRun = runDetection(rgb, det, deadline) ?: return abortedResult("during_detection_run")
        if (deadline.expired()) return abortedResult("after_detection")
        val boxes = OcrDetPostProcess.postProcess(
            prob = detRun.prob,
            probWidth = detRun.probWidth,
            probHeight = detRun.probHeight,
            detWidth = detRun.detWidth,
            detHeight = detRun.detHeight,
            origWidth = rgb.width,
            origHeight = rgb.height,
        )
        if (deadline.expired()) return abortedResult("after_postprocess")
        if (boxes.isEmpty()) return DeadlineResult(emptyList(), aborted = false)
        val chars = dict + " "
        val results = ArrayList<RecognizedText>(boxes.size)
        for (box in boxes) {
            if (deadline.expired()) return abortedResult("before_box")
            val item = recognizeBox(rgb, box, chars, rec, deadline)
            if (deadline.expired()) return abortedResult("after_box")
            if (item != null) results += item
        }
        if (deadline.expired()) return abortedResult("after_boxes")
        return DeadlineResult(results, aborted = false)
    }

    private fun abortedResult(stage: String): DeadlineResult =
        DeadlineResult(emptyList(), aborted = true, abortStage = stage)

    private data class DetOutput(
        val prob: FloatArray,
        val probWidth: Int,
        val probHeight: Int,
        val detWidth: Int,
        val detHeight: Int,
    )

    private fun runDetection(
        rgb: RgbImage,
        session: OcrInferenceSession,
        deadline: OcrDeadlineTracker,
    ): DetOutput? {
        if (deadline.expired()) return null
        val maxSide = max(rgb.width, rgb.height)
        val ratio = if (maxSide > DET_MAX_SIDE) DET_MAX_SIDE.toDouble() / maxSide else 1.0
        val detH = max(Math.round(rgb.height * ratio / DET_STRIDE).toInt() * DET_STRIDE, DET_STRIDE)
        val detW = max(Math.round(rgb.width * ratio / DET_STRIDE).toInt() * DET_STRIDE, DET_STRIDE)
        val input = resizeRegionToChwBgr(
            src = rgb,
            cropLeft = 0,
            cropTop = 0,
            cropW = rgb.width,
            cropH = rgb.height,
            dstW = detW,
            dstH = detH,
            mean = DET_MEAN_BGR,
            std = DET_STD_BGR,
        )
        if (deadline.expired()) return null
        val shape = longArrayOf(1, 3, detH.toLong(), detW.toLong())
        val output = session.run(input, shape) { !deadline.expired() } ?: return null
        if (deadline.expired()) return null
        val outShape = output.shape
        if (outShape.size < 4) throw IllegalStateException("invalid det output shape ${outShape.contentToString()}")
        val probH = outShape[2].toInt()
        val probW = outShape[3].toInt()
        val needed = probH * probW
        if (probH <= 0 || probW <= 0 || output.values.size < needed) {
            throw IllegalStateException("invalid det output ${outShape.contentToString()}")
        }
        val prob = if (output.values.size == needed) output.values else output.values.copyOf(needed)
        return DetOutput(prob, probW, probH, detW, detH)
    }

    private fun recognizeBox(
        rgb: RgbImage,
        box: OcrDetPostProcess.Box,
        chars: List<String>,
        session: OcrInferenceSession,
        deadline: OcrDeadlineTracker,
    ): RecognizedText? {
        if (deadline.expired()) return null
        val w = box.right - box.left
        val h = box.bottom - box.top
        if (w <= 0 || h <= 0) return null
        val targetW = max(REC_MIN_WIDTH, REC_HEIGHT * w / h).coerceAtMost(REC_MAX_WIDTH)
        val input = resizeRegionToChwBgr(
            src = rgb,
            cropLeft = box.left,
            cropTop = box.top,
            cropW = w,
            cropH = h,
            dstW = targetW,
            dstH = REC_HEIGHT,
            mean = REC_MEAN_BGR,
            std = REC_STD_BGR,
        )
        if (deadline.expired()) return null
        val shape = longArrayOf(1, 3, REC_HEIGHT.toLong(), targetW.toLong())
        val output = session.run(input, shape) { !deadline.expired() } ?: return null
        if (deadline.expired()) return null
        val outShape = output.shape
        if (outShape.size < 3) return null
        val timeSteps = outShape[1].toInt()
        val classes = outShape[2].toInt()
        if (timeSteps <= 0 || classes <= 0) return null
        val needed = timeSteps * classes
        if (output.values.size < needed) {
            throw IllegalStateException("invalid rec output ${outShape.contentToString()}")
        }
        val probs = if (output.values.size == needed) output.values else output.values.copyOf(needed)
        if (deadline.expired()) return null
        val decoded = OcrCtcDecode.decode(probs, timeSteps, classes, chars, MIN_CONFIDENCE) ?: return null
        if (deadline.expired()) return null
        if (decoded.text.isBlank()) return null
        if (decoded.text.length == 1) {
            val ch = decoded.text[0]
            // Arrow/icon noise is often a single low-confidence Latin letter (Y/V); real text is >= 0.9.
            if (ch.code < 128 && ch.isLetter() && decoded.confidence < SINGLE_ASCII_LETTER_MIN_CONFIDENCE) return null
        }
        return RecognizedText(
            text = decoded.text,
            left = box.left,
            top = box.top,
            right = box.right,
            bottom = box.bottom,
            confidence = decoded.confidence,
            source = "ocr",
        )
    }

    @Synchronized
    override fun close() {
        val det = detSession
        detSession = null
        runCatching { det?.close() }
        val rec = recSession
        recSession = null
        runCatching { rec?.close() }
        runCatching { onnxLoader?.close() }
    }

    companion object {
        const val DET_MAX_SIDE = 960
        const val DET_STRIDE = 32
        const val REC_HEIGHT = 48
        const val REC_MIN_WIDTH = 320
        const val REC_MAX_WIDTH = 1600
        const val MIN_CONFIDENCE = 0.6f
        const val SINGLE_ASCII_LETTER_MIN_CONFIDENCE = 0.85f
        const val DEFAULT_INTRA_OP_THREADS = 4

        // Channel order is BGR; stats align with the PP-OCR preprocessing reference.
        val DET_MEAN_BGR = floatArrayOf(0.485f, 0.456f, 0.406f)
        val DET_STD_BGR = floatArrayOf(0.229f, 0.224f, 0.225f)
        val REC_MEAN_BGR = floatArrayOf(0.5f, 0.5f, 0.5f)
        val REC_STD_BGR = floatArrayOf(0.5f, 0.5f, 0.5f)
    }
}

/**
 * Greedy CTC decoder for the recognition head. The model emits per-timestep softmax probabilities already.
 */
object OcrCtcDecode {
    data class Result(val text: String, val confidence: Float)

    fun decode(
        probs: FloatArray,
        timeSteps: Int,
        classes: Int,
        chars: List<String>,
        minConfidence: Float = 0.6f,
    ): Result? {
        if (timeSteps <= 0 || classes <= 0) return null
        require(probs.size >= timeSteps * classes) { "probs size ${probs.size} < $timeSteps*$classes" }
        val text = StringBuilder()
        var kept = 0
        var probSum = 0.0
        var prev = -1
        for (t in 0 until timeSteps) {
            val base = t * classes
            var bestIndex = 0
            var bestProb = probs[base]
            for (c in 1 until classes) {
                val p = probs[base + c]
                if (p > bestProb) {
                    bestProb = p
                    bestIndex = c
                }
            }
            if (bestIndex != 0 && bestIndex != prev && bestIndex - 1 < chars.size) {
                text.append(chars[bestIndex - 1])
                probSum += bestProb
                kept++
            }
            prev = bestIndex
        }
        if (kept == 0 || text.isEmpty()) return null
        val confidence = (probSum / kept).toFloat()
        if (confidence < minConfidence) return null
        return Result(text.toString(), confidence)
    }
}

/**
 * Detection post-processing: threshold -> 8-connected components (merging nearby tiny dot-like parts) ->
 * score/unclip/scale.
 */
object OcrDetPostProcess {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int, val score: Float)

    const val DEFAULT_PROB_THRESHOLD = 0.2f
    const val DEFAULT_BOX_THRESHOLD = 0.45f
    const val DEFAULT_UNCLIP_RATIO = 1.4f
    const val DEFAULT_MIN_COMPONENT_AREA = 16
    const val DEFAULT_MAX_AREA_RATIO = 0.5f
    const val DEFAULT_MAX_BOXES = 80
    private const val DOT_MERGE_AREA_FACTOR = 5
    private const val DOT_MERGE_GAP = 2

    fun postProcess(
        prob: FloatArray,
        probWidth: Int,
        probHeight: Int,
        detWidth: Int,
        detHeight: Int,
        origWidth: Int,
        origHeight: Int,
        probThreshold: Float = DEFAULT_PROB_THRESHOLD,
        boxThreshold: Float = DEFAULT_BOX_THRESHOLD,
        unclipRatio: Float = DEFAULT_UNCLIP_RATIO,
        minComponentArea: Int = DEFAULT_MIN_COMPONENT_AREA,
        maxAreaRatio: Float = DEFAULT_MAX_AREA_RATIO,
        maxBoxes: Int = DEFAULT_MAX_BOXES,
    ): List<Box> {
        if (probWidth <= 0 || probHeight <= 0 || detWidth <= 0 || detHeight <= 0) return emptyList()
        if (origWidth <= 0 || origHeight <= 0) return emptyList()
        if (prob.size < probWidth * probHeight) return emptyList()
        val total = detWidth * detHeight
        val p = if (probWidth == detWidth && probHeight == detHeight) {
            prob
        } else {
            resizeProb(prob, probWidth, probHeight, detWidth, detHeight)
        }
        val mask = ByteArray(total)
        var any = false
        for (i in 0 until total) {
            if (p[i] > probThreshold) {
                mask[i] = 1
                any = true
            }
        }
        if (!any) return emptyList()

        val visited = ByteArray(total)
        val queue = IntArray(total)
        val components = ArrayList<Component>()
        for (y in 0 until detHeight) {
            val row = y * detWidth
            for (x in 0 until detWidth) {
                val start = row + x
                if (mask[start].toInt() == 0 || visited[start].toInt() != 0) continue
                var head = 0
                var tail = 0
                queue[tail++] = start
                visited[start] = 1
                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var sum = p[start].toDouble()
                var count = 1
                while (head < tail) {
                    val cur = queue[head++]
                    val cy = cur / detWidth
                    val cx = cur - cy * detWidth
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy
                    val ny0 = if (cy > 0) cy - 1 else 0
                    val ny1 = if (cy + 1 < detHeight) cy + 1 else detHeight - 1
                    val nx0 = if (cx > 0) cx - 1 else 0
                    val nx1 = if (cx + 1 < detWidth) cx + 1 else detWidth - 1
                    for (ny in ny0..ny1) {
                        val nrow = ny * detWidth
                        for (nx in nx0..nx1) {
                            val ni = nrow + nx
                            if (mask[ni].toInt() != 0 && visited[ni].toInt() == 0) {
                                visited[ni] = 1
                                queue[tail++] = ni
                                sum += p[ni]
                                count++
                            }
                        }
                    }
                }
                components += Component(minX, maxX, minY, maxY, sum, count)
            }
        }

        // Merge only tiny dot-like parts close to a much larger host (e.g. the dot of i/j), so that
        // adjacent glyphs/labels of comparable size stay separate boxes.
        components.sortByDescending { it.bboxArea }
        val merged = ArrayList<Component>()
        for (comp in components) {
            var host: Component? = null
            for (candidate in merged) {
                if (candidate.bboxArea < comp.bboxArea * DOT_MERGE_AREA_FACTOR) continue
                val gapX = max(0, max(comp.minX, candidate.minX) - min(comp.maxX, candidate.maxX) - 1)
                val gapY = max(0, max(comp.minY, candidate.minY) - min(comp.maxY, candidate.maxY) - 1)
                if (gapX > DOT_MERGE_GAP || gapY > DOT_MERGE_GAP) continue
                val overlapX = min(comp.maxX, candidate.maxX) - max(comp.minX, candidate.minX) + 1
                if (overlapX * 2 < comp.w) continue
                host = candidate
                break
            }
            if (host != null) host.merge(comp) else merged += comp
        }

        val boxes = ArrayList<Box>()
        val sx = origWidth.toFloat() / detWidth
        val sy = origHeight.toFloat() / detHeight
        val fullArea = origWidth.toDouble() * origHeight.toDouble()
        for (comp in merged) {
            val w = comp.w
            val h = comp.h
            if (w < 3 || h < 3 || w * h < minComponentArea) continue
            val score = if (comp.count > 0) (comp.sum / comp.count).toFloat() else 0f
            if (score < boxThreshold) continue
            val d = w.toFloat() * h.toFloat() * unclipRatio / (2f * (w + h).toFloat())
            val left = max(0, Math.round((comp.minX - d) * sx))
            val top = max(0, Math.round((comp.minY - d) * sy))
            val right = min(origWidth, Math.round((comp.minX + w + d) * sx))
            val bottom = min(origHeight, Math.round((comp.minY + h + d) * sy))
            if (right - left < 4 || bottom - top < 4) continue
            val area = (right - left).toDouble() * (bottom - top).toDouble()
            if (area > fullArea * maxAreaRatio) continue
            boxes += Box(left, top, right, bottom, score)
        }
        boxes.sortWith(compareBy<Box> { it.top }.thenBy { it.left })
        return if (boxes.size > maxBoxes) boxes.subList(0, maxBoxes).toList() else boxes
    }

    private fun resizeProb(src: FloatArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): FloatArray {
        val out = FloatArray(dstW * dstH)
        if (dstW == srcW && dstH == srcH) {
            src.copyInto(out, 0, 0, dstW * dstH)
            return out
        }
        val xt = AxisTable(srcW, dstW)
        val yt = AxisTable(srcH, dstH)
        for (dy in 0 until dstH) {
            val y0 = yt.i0[dy] * srcW
            val y1 = yt.i1[dy] * srcW
            val wy = yt.w[dy]
            val wy0 = 1f - wy
            val dstRow = dy * dstW
            for (dx in 0 until dstW) {
                val x0 = xt.i0[dx]
                val x1 = xt.i1[dx]
                val wx = xt.w[dx]
                val wx0 = 1f - wx
                val v = src[y0 + x0] * (wx0 * wy0) +
                    src[y0 + x1] * (wx * wy0) +
                    src[y1 + x0] * (wx0 * wy) +
                    src[y1 + x1] * (wx * wy)
                out[dstRow + dx] = v
            }
        }
        return out
    }
}

private class Component(
    var minX: Int,
    var maxX: Int,
    var minY: Int,
    var maxY: Int,
    var sum: Double,
    var count: Int,
) {
    val w: Int get() = maxX - minX + 1
    val h: Int get() = maxY - minY + 1
    val bboxArea: Int get() = w * h

    fun merge(other: Component) {
        if (other.minX < minX) minX = other.minX
        if (other.maxX > maxX) maxX = other.maxX
        if (other.minY < minY) minY = other.minY
        if (other.maxY > maxY) maxY = other.maxY
        sum += other.sum
        count += other.count
    }
}

private class AxisTable(srcLen: Int, dstLen: Int) {
    val i0 = IntArray(dstLen)
    val i1 = IntArray(dstLen)
    val w = FloatArray(dstLen)

    init {
        val scale = srcLen.toFloat() / dstLen.toFloat()
        val last = (srcLen - 1).toFloat()
        for (d in 0 until dstLen) {
            var s = (d + 0.5f) * scale - 0.5f
            if (s < 0f) s = 0f else if (s > last) s = last
            val lo = s.toInt()
            i0[d] = lo
            i1[d] = if (lo + 1 < srcLen) lo + 1 else lo
            w[d] = s - lo
        }
    }
}

/**
 * Bilinear resize of a crop region to a normalized BGR planar CHW float buffer.
 */
private fun resizeRegionToChwBgr(
    src: RgbImage,
    cropLeft: Int,
    cropTop: Int,
    cropW: Int,
    cropH: Int,
    dstW: Int,
    dstH: Int,
    mean: FloatArray,
    std: FloatArray,
): FloatArray {
    val xt = AxisTable(cropW, dstW)
    val yt = AxisTable(cropH, dstH)
    val plane = dstW * dstH
    val out = FloatArray(plane * 3)
    val buf = src.rgb
    val srcW = src.width
    val inv255 = 1f / 255f
    for (dy in 0 until dstH) {
        val y0 = cropTop + yt.i0[dy]
        val y1 = cropTop + yt.i1[dy]
        val wy = yt.w[dy]
        val wy0 = 1f - wy
        val row0 = y0 * srcW
        val row1 = y1 * srcW
        val dstRow = dy * dstW
        for (dx in 0 until dstW) {
            val x0 = cropLeft + xt.i0[dx]
            val x1 = cropLeft + xt.i1[dx]
            val wx = xt.w[dx]
            val wx0 = 1f - wx
            val w00 = wx0 * wy0
            val w01 = wx * wy0
            val w10 = wx0 * wy
            val w11 = wx * wy
            val p00 = (row0 + x0) * 3
            val p01 = (row0 + x1) * 3
            val p10 = (row1 + x0) * 3
            val p11 = (row1 + x1) * 3
            val dp = dstRow + dx
            for (c in 0 until 3) {
                val ch = 2 - c // output channel 0 = B, 1 = G, 2 = R
                val v = (buf[p00 + ch].toInt() and 0xFF) * w00 +
                    (buf[p01 + ch].toInt() and 0xFF) * w01 +
                    (buf[p10 + ch].toInt() and 0xFF) * w10 +
                    (buf[p11 + ch].toInt() and 0xFF) * w11
                // Match cv2.resize(uint8) output used by the PaddleOCR reference: round to integer pixels first.
                val pixel = Math.round(v).coerceIn(0, 255) * inv255
                out[c * plane + dp] = (pixel - mean[c]) / std[c]
            }
        }
    }
    return out
}
