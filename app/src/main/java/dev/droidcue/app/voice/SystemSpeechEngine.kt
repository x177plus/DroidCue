package dev.droidcue.app.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import dev.droidcue.app.data.SettingsStore

/** Existing system SpeechRecognizer path, kept behavior-compatible behind [VoiceEngine]. */
class SystemSpeechEngine(
    context: Context,
    private val settingsStore: SettingsStore,
    private val listener: VoiceEngineListener,
) : VoiceEngine {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var live = false
    private var stopped = true
    private var suppressed = false
    private var pendingRestart: Runnable? = null

    override fun isAvailable(): Boolean = isSystemAvailable(appContext)

    override fun start(live: Boolean) {
        this.live = live
        stopped = false
        suppressed = false
        cancelPendingRestart()
        try {
            val r = ensureRecognizer()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                if (settingsStore.state.value.voicePreferOffline) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }
            r.startListening(intent)
            listener.onListening(true)
        } catch (e: Exception) {
            listener.onListening(false)
            listener.onError("无法启动语音识别：${e.message ?: "未知错误"}")
            stopInternal()
        }
    }

    override fun stop() {
        stopped = true
        live = false
        suppressPendingCallbacks()
        cancelPendingRestart()
        runCatching { recognizer?.stopListening() }
        runCatching { recognizer?.cancel() }
        destroyRecognizer()
    }

    override fun release() {
        stop()
    }

    override fun cancelUtterance() {
        suppressed = true
        cancelPendingRestart()
        runCatching { recognizer?.cancel() }
    }

    private fun ensureRecognizer(): SpeechRecognizer {
        recognizer?.let { return it }
        val created = SpeechRecognizer.createSpeechRecognizer(appContext)
        created.setRecognitionListener(recognitionListener)
        recognizer = created
        return created
    }

    private fun destroyRecognizer() {
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun stopInternal() {
        stopped = true
        live = false
        suppressPendingCallbacks()
        cancelPendingRestart()
        destroyRecognizer()
    }

    private fun suppressPendingCallbacks() {
        suppressed = true
    }

    private fun scheduleInternalRestart(delayMs: Long) {
        cancelPendingRestart()
        val runnable = Runnable {
            pendingRestart = null
            if (!stopped && live && !suppressed) start(live = true)
        }
        pendingRestart = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingRestart() {
        pendingRestart?.let { mainHandler.removeCallbacks(it) }
        pendingRestart = null
    }

    private fun failLive(message: String, status: String) {
        stopped = true
        live = false
        suppressed = true
        cancelPendingRestart()
        destroyRecognizer()
        listener.onListening(false)
        listener.onStatus(status)
        listener.onError(message)
    }

    private fun handleError(error: Int) {
        if (stopped || suppressed) return
        if (live) {
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                -> {
                    listener.onListening(false)
                    // H20/M23: recognizer restart abandons the old utterance binding so the next
                    // speech start captures the then-current pending confirmation.
                    listener.onUtteranceAbandoned()
                    listener.onPartial("")
                    scheduleInternalRestart(350)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    failLive("麦克风权限不足，实时指令已暂停", "已暂停 · 麦克风权限不足")
                }
                SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_CLIENT -> {
                    failLive("麦克风被占用或音频焦点被系统中断，实时指令已暂停", "已暂停 · 麦克风被占用")
                }
                else -> {
                    failLive(recognitionErrorMessage(error), "已暂停 · 麦克风被占用")
                }
            }
            return
        }
        val message = if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            "没有听清，请再试一次"
        } else {
            recognitionErrorMessage(error)
        }
        stopped = true
        cancelPendingRestart()
        destroyRecognizer()
        listener.onListening(false)
        listener.onError(message)
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (stopped || suppressed) return
            listener.onListening(true)
        }

        override fun onBeginningOfSpeech() {
            if (stopped || suppressed) return
            listener.onListening(true)
            // H20: real speech start is the utterance boundary for confirmation binding, not
            // startListening/onReadyForSpeech.
            listener.onSpeechStart()
        }

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (stopped || suppressed) return
            listener.onListening(false)
        }

        override fun onError(error: Int) {
            handleError(error)
        }

        override fun onResults(results: Bundle?) {
            if (stopped || suppressed) return
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            listener.onFinal(text)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (stopped || suppressed) return
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (text.isNotBlank()) listener.onPartial(text)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun recognitionErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "麦克风录音错误或音频焦点被占用"
        SpeechRecognizer.ERROR_NETWORK -> "语音识别网络错误；设备端识别不可用，可改用文字或配置云端 ASR"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "语音识别网络超时，请重试或改用文字"
        SpeechRecognizer.ERROR_NO_MATCH -> "没有听清，请再试一次"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "语音识别服务忙，请稍后重试"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "一段时间没有检测到语音，请点击麦克风重试"
        SpeechRecognizer.ERROR_SERVER -> "语音识别服务返回错误，请改用文字"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "未授予麦克风权限"
        else -> "语音识别失败（错误码 $error），请改用文字"
    }

    companion object {
        fun isSystemAvailable(context: Context): Boolean =
            runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
    }
}
