package dev.droidcue.app.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

sealed interface SpeechEvent {
    data class Partial(val text: String) : SpeechEvent
    /** Final text; an empty Final("") is the explicit "abandoned/empty utterance" terminal event. */
    data class Final(val text: String) : SpeechEvent
    /** VAD detected the onset of a new speech segment (utterance start boundary). */
    data object SpeechStarted : SpeechEvent
}

/**
 * M3: every completed VAD segment produces exactly one terminal event. Blank/empty recognition is
 * still emitted as Final("") so phone and web binding holders release the previous utterance's
 * pending-confirmation binding instead of reusing it for the next real sentence.
 */
internal fun finalEventForRecognizedText(raw: String): SpeechEvent = SpeechEvent.Final(raw.trim())

/**
 * Synchronous, single-threaded dual-stage recognizer contract.
 * All calls (acceptSamples/flush/cancelUtterance/close) must be serialized by the caller on one thread
 * so the native VAD / streaming / offline objects are never touched concurrently.
 */
interface DualStageRecognizer : AutoCloseable {
    /** True once any processed frame detected speech in this instance. */
    val speechDetected: Boolean

    /** Feeds arbitrary-length [-1, 1] mono 16 kHz samples; returns partial/final events produced. */
    fun acceptSamples(samples: FloatArray): List<SpeechEvent>

    /** Ends input: flushes pending audio and finalizes any residual speech segment. */
    fun flush(): List<SpeechEvent>

    /** Drops the in-progress stream/segment (used when canceling the current utterance). */
    fun cancelUtterance(): List<SpeechEvent>

    override fun close()
}

internal const val SPEECH_SAMPLE_RATE = 16000
internal const val SPEECH_FRAME_SAMPLES = 512
internal const val SPEECH_FLUSH_SILENCE_FRAMES = 16

/** Shared Paraformer-small offline recognizer configuration (also used by [VoiceFileRecognizer]). */
internal fun createOfflineRecognizer(models: SpeechModelManager): OfflineRecognizer {
    val paraformerModel = models.modelFile(SpeechModels.PARAFORMER_MODEL).absolutePath
    val paraformerTokens = models.modelFile(SpeechModels.PARAFORMER_TOKENS).absolutePath
    return OfflineRecognizer(
        null,
        OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SPEECH_SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                paraformer = OfflineParaformerModelConfig(model = paraformerModel),
                tokens = paraformerTokens,
                numThreads = 2,
                provider = "cpu",
                debug = false,
            ),
            decodingMethod = "greedy_search",
        ),
    )
}

/**
 * Offline two-tier Chinese ASR core: streaming CTC partials + Paraformer-Small finals, segmented by Silero VAD.
 * Loading happens eagerly in the constructor so failures surface immediately to the owner thread.
 */
class DualStageSpeechRecognizer(
    context: Context,
    models: SpeechModelManager,
) : DualStageRecognizer {
    private val appContext = context.applicationContext
    private val vad: Vad
    private val online: OnlineRecognizer
    private val offline: OfflineRecognizer
    private var onlineStream: OnlineStream?

    private val pendingFrame = FloatArray(SPEECH_FRAME_SAMPLES)
    private var pendingCount = 0
    private var lastPartial = ""
    private var closed = false
    private var vadSpeechActive = false

    override var speechDetected: Boolean = false
        private set

    init {
        var vadTmp: Vad? = null
        var onlineTmp: OnlineRecognizer? = null
        var offlineTmp: OfflineRecognizer? = null
        var streamTmp: OnlineStream? = null
        try {
            val vadConfig = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = "silero_vad.onnx",
                    threshold = 0.5f,
                    minSilenceDuration = 0.5f,
                    minSpeechDuration = 0.25f,
                    windowSize = SPEECH_FRAME_SAMPLES,
                    maxSpeechDuration = 20f,
                ),
                sampleRate = SPEECH_SAMPLE_RATE,
                numThreads = 1,
                provider = "cpu",
                debug = false,
            )
            vadTmp = Vad(appContext.assets, vadConfig)

            val streamingModel = models.modelFile(SpeechModels.STREAMING_MODEL).absolutePath
            val streamingTokens = models.modelFile(SpeechModels.STREAMING_TOKENS).absolutePath
            onlineTmp = OnlineRecognizer(
                null,
                OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SPEECH_SAMPLE_RATE, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        zipformer2Ctc = OnlineZipformer2CtcModelConfig(model = streamingModel),
                        tokens = streamingTokens,
                        numThreads = 2,
                        provider = "cpu",
                        debug = false,
                    ),
                    enableEndpoint = false,
                    decodingMethod = "greedy_search",
                ),
            )
            offlineTmp = createOfflineRecognizer(models)
            streamTmp = onlineTmp.createStream()
        } catch (t: Throwable) {
            runCatching { streamTmp?.release() }
            runCatching { offlineTmp?.release() }
            runCatching { onlineTmp?.release() }
            runCatching { vadTmp?.release() }
            throw t
        }
        vad = vadTmp
        online = onlineTmp
        offline = offlineTmp
        onlineStream = streamTmp
    }

    override fun acceptSamples(samples: FloatArray): List<SpeechEvent> {
        if (closed || samples.isEmpty()) return emptyList()
        val events = ArrayList<SpeechEvent>(2)
        for (sample in samples) {
            pendingFrame[pendingCount++] = sample
            if (pendingCount == SPEECH_FRAME_SAMPLES) {
                pendingCount = 0
                processFrame(pendingFrame, events)
            }
        }
        return events
    }

    override fun flush(): List<SpeechEvent> {
        if (closed) return emptyList()
        val events = ArrayList<SpeechEvent>(2)
        if (pendingCount > 0) {
            for (i in pendingCount until SPEECH_FRAME_SAMPLES) pendingFrame[i] = 0f
            pendingCount = 0
            processFrame(pendingFrame, events)
        }
        val silence = FloatArray(SPEECH_FRAME_SAMPLES)
        repeat(SPEECH_FLUSH_SILENCE_FRAMES) { vad.acceptWaveform(silence) }
        vad.flush()
        drainSegments(events)
        vadSpeechActive = false
        return events
    }

    override fun cancelUtterance(): List<SpeechEvent> {
        if (closed) return emptyList()
        val events = ArrayList<SpeechEvent>(1)
        pendingCount = 0
        vadSpeechActive = false
        resetStream(forcePartialClear = true, events)
        runCatching { vad.reset() }
        while (!vad.empty()) vad.pop()
        return events
    }

    override fun close() {
        if (closed) return
        closed = true
        val stream = onlineStream
        onlineStream = null
        runCatching { stream?.release() }
        runCatching { vad.release() }
        runCatching { online.release() }
        runCatching { offline.release() }
    }

    private fun processFrame(frame: FloatArray, events: MutableList<SpeechEvent>) {
        vad.acceptWaveform(frame)
        val speechNow = vad.isSpeechDetected()
        if (speechNow) speechDetected = true
        if (speechNow && !vadSpeechActive) {
            vadSpeechActive = true
            events += SpeechEvent.SpeechStarted
        }

        val stream = onlineStream
        if (stream != null) {
            stream.acceptWaveform(frame, SPEECH_SAMPLE_RATE)
            while (online.isReady(stream)) online.decode(stream)
            val text = online.getResult(stream).text
            if (text.isNotBlank() && text != lastPartial) {
                lastPartial = text
                events += SpeechEvent.Partial(text)
            }
        }

        drainSegments(events)
    }

    private fun drainSegments(events: MutableList<SpeechEvent>) {
        while (!vad.empty()) {
            val segment = vad.front()
            vad.pop()
            vadSpeechActive = false
            resetStream(forcePartialClear = true, events)
            decodeOffline(segment.samples, events)
        }
    }

    private fun resetStream(forcePartialClear: Boolean, events: MutableList<SpeechEvent>) {
        val old = onlineStream
        onlineStream = runCatching { online.createStream() }.getOrNull()
        runCatching { old?.release() }
        val hadPartial = lastPartial.isNotEmpty()
        lastPartial = ""
        if (hadPartial || forcePartialClear) events += SpeechEvent.Partial("")
    }

    private fun decodeOffline(samples: FloatArray, events: MutableList<SpeechEvent>) {
        if (samples.isEmpty()) {
            events += finalEventForRecognizedText("")
            return
        }
        val stream = offline.createStream()
        try {
            stream.acceptWaveform(samples, SPEECH_SAMPLE_RATE)
            offline.decode(stream)
            // M3: always emit the segment terminal event, including Final("") for empty/noise.
            events += finalEventForRecognizedText(offline.getResult(stream).text)
        } finally {
            runCatching { stream.release() }
        }
    }
}
