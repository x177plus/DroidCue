package dev.droidcue.app.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock

/**
 * Offline two-tier Chinese ASR: streaming CTC partials + Paraformer-Small finals, segmented by Silero VAD.
 * All native objects, AudioRecord and VAD live on a dedicated HandlerThread and are released on stop.
 */
class SherpaVoiceEngine(
    context: Context,
    private val models: SpeechModelManager,
    private val listener: VoiceEngineListener,
) : VoiceEngine {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var liveSession = false

    @Volatile
    private var workerHandler: Handler? = null
    private var stopPosted = false

    @Volatile
    private var stopRequested = false

    // Engine-thread-only native / capture state.
    private var recognizer: DualStageRecognizer? = null
    private var audioRecord: AudioRecord? = null
    private var stopping = false
    private var heardSpeech = false
    private var sessionStartedAt = 0L
    private val shortBuffer = ShortArray(FRAME_SAMPLES)
    private val frameBuffer = FloatArray(FRAME_SAMPLES)

    override fun isAvailable(): Boolean = models.isReady()

    override fun start(live: Boolean) {
        if (workerHandler != null || stopRequested) return
        liveSession = live
        if (!models.isReady()) {
            postListening(false)
            postError(MODEL_NOT_READY_MESSAGE)
            return
        }
        stopPosted = false
        stopRequested = false
        val thread = HandlerThread("sherpa-voice")
        thread.start()
        val handler = Handler(thread.looper)
        workerHandler = handler
        handler.post { runSession(handler, live) }
    }

    override fun stop() {
        stopRequested = true
        if (stopPosted) return
        val handler = workerHandler ?: return
        stopPosted = true
        handler.post { performStop(handler) }
    }

    override fun release() {
        stop()
    }

    override fun cancelUtterance() {
        if (stopRequested) return
        val handler = workerHandler ?: return
        handler.post {
            if (!stopping) cancelUtteranceOnThread()
        }
    }

    private fun runSession(handler: Handler, live: Boolean) {
        if (stopRequested) {
            cleanupResources()
            finishThread(handler)
            return
        }
        postStatus("正在加载语音模型…")
        val loaded = runCatching { loadModels() }
        if (loaded.isFailure) {
            cleanupResources()
            postStatus("已暂停 · 离线语音不可用")
            postListening(false)
            postError("离线语音模型加载失败：${loaded.exceptionOrNull()?.message ?: "未知错误"}")
            finishThread(handler)
            return
        }
        if (stopRequested) {
            cleanupResources()
            finishThread(handler)
            return
        }
        val opened = runCatching { openAudioRecord() }
        if (opened.isFailure) {
            cleanupResources()
            postStatus("已暂停 · 麦克风不可用")
            postListening(false)
            postError("无法启动麦克风录音：${opened.exceptionOrNull()?.message ?: "麦克风不可用"}")
            finishThread(handler)
            return
        }
        if (stopRequested) {
            cleanupResources()
            finishThread(handler)
            return
        }
        sessionStartedAt = SystemClock.elapsedRealtime()
        heardSpeech = false
        postListening(true)
        val frameRunnable = object : Runnable {
            override fun run() {
                if (stopping || stopRequested) return
                processFrame(handler)
                if (!stopping && !stopRequested && workerHandler === handler) {
                    handler.post(this)
                }
            }
        }
        handler.post(frameRunnable)
    }

    private fun processFrame(handler: Handler) {
        val record = audioRecord ?: return
        val read = try {
            record.read(shortBuffer, 0, FRAME_SAMPLES)
        } catch (e: Exception) {
            abortWithError(handler, "无法读取麦克风音频：${e.message ?: "未知错误"}", "已暂停 · 麦克风不可用")
            return
        }
        if (read <= 0) {
            if (read < 0) {
                abortWithError(handler, "麦克风读取失败（错误码 $read），请检查麦克风是否被占用", "已暂停 · 麦克风不可用")
            }
            return
        }
        for (i in 0 until read) frameBuffer[i] = shortBuffer[i] / 32768f
        if (read < FRAME_SAMPLES) {
            for (i in read until FRAME_SAMPLES) frameBuffer[i] = 0f
        }

        val detector = recognizer
        if (detector != null) {
            val events = try {
                detector.acceptSamples(frameBuffer)
            } catch (e: Throwable) {
                abortWithError(handler, "语音识别出错：${e.message ?: "未知错误"}", "已暂停 · 离线语音不可用")
                return
            }
            if (detector.speechDetected) heardSpeech = true
            dispatchEvents(events)
        }

        if (!liveSession) {
            val elapsed = SystemClock.elapsedRealtime() - sessionStartedAt
            if (elapsed >= DICTATION_TIMEOUT_MS) {
                abortWithError(handler, "没有听清，请再试一次", null)
            } else if (!heardSpeech && elapsed >= DICTATION_NO_SPEECH_MS) {
                abortWithError(handler, "没有听清，请再试一次", null)
            }
        }
    }

    private fun dispatchEvents(events: List<SpeechEvent>) {
        for (event in events) {
            when (event) {
                is SpeechEvent.Partial -> postPartial(event.text)
                is SpeechEvent.Final -> postFinal(event.text)
                SpeechEvent.SpeechStarted -> postSpeechStart()
            }
        }
    }

    private fun cancelUtteranceOnThread() {
        val current = recognizer ?: return
        val events = runCatching { current.cancelUtterance() }.getOrElse { emptyList() }
        dispatchEvents(events)
        postAbandoned()
    }

    private fun performStop(handler: Handler) {
        if (stopping) {
            finishThread(handler)
            return
        }
        stopping = true
        try {
            val current = recognizer
            if (current != null) {
                val events = runCatching { current.flush() }.getOrElse { emptyList() }
                dispatchEvents(events)
            }
        } catch (_: Throwable) {
            // Still release native objects even if flushing fails.
        }
        cleanupResources()
        postListening(false)
        finishThread(handler)
    }

    private fun abortWithError(handler: Handler, message: String, status: String?) {
        if (stopping) return
        stopping = true
        stopRequested = true
        cleanupResources()
        if (status != null) postStatus(status)
        postListening(false)
        postError(message)
        finishThread(handler)
    }

    private fun loadModels() {
        recognizer = DualStageSpeechRecognizer(appContext, models)
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord() {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) throw IllegalStateException("设备不支持 16 kHz 单声道录音")
        val bufferSize = maxOf(minBuffer, FRAME_SAMPLES * 2 * 64)
        var lastError: String? = null
        val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (source in sources) {
            var record: AudioRecord? = null
            try {
                record = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    lastError = "AudioRecord 初始化失败（音源 $source）"
                    record.release()
                    continue
                }
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    lastError = "麦克风未能开始录音（音源 $source）"
                    record.release()
                    continue
                }
                audioRecord = record
                return
            } catch (e: SecurityException) {
                runCatching { record?.release() }
                throw IllegalStateException("未授予麦克风权限", e)
            } catch (e: Exception) {
                lastError = e.message ?: "麦克风不可用（音源 $source）"
                runCatching { record?.release() }
            }
        }
        throw IllegalStateException(lastError ?: "无法初始化麦克风")
    }

    private fun cleanupResources() {
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            runCatching { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
            runCatching { record.release() }
        }
        val current = recognizer
        recognizer = null
        runCatching { current?.close() }
    }

    private fun finishThread(handler: Handler) {
        if (workerHandler === handler) workerHandler = null
        handler.removeCallbacksAndMessages(null)
        handler.looper.quitSafely()
    }

    private fun postMain(action: () -> Unit) {
        mainHandler.post(action)
    }

    private fun postPartial(text: String) = postMain { listener.onPartial(text) }
    private fun postFinal(text: String) = postMain { listener.onFinal(text) }
    private fun postError(message: String) = postMain { listener.onError(message) }
    private fun postListening(listening: Boolean) = postMain { listener.onListening(listening) }
    private fun postStatus(status: String) = postMain { listener.onStatus(status) }
    private fun postSpeechStart() = postMain { listener.onSpeechStart() }
    private fun postAbandoned() = postMain { listener.onUtteranceAbandoned() }

    companion object {
        const val MODEL_NOT_READY_MESSAGE =
            "离线语音模型未安装，请到 设置 → 语音与实时指令 下载（约 104 MB），或切换为系统识别"

        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 512
        private const val DICTATION_TIMEOUT_MS = 30_000L
        private const val DICTATION_NO_SPEECH_MS = 10_000L
    }
}
