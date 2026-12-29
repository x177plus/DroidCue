package dev.droidcue.app.web

import dev.droidcue.app.voice.DualStageRecognizer
import dev.droidcue.app.voice.Pcm16AudioBuffer
import dev.droidcue.app.voice.SpeechEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class WebLiveAudioAvailability(
    val ok: Boolean,
    val code: String = "",
    val message: String = "",
)

/** Pure gating check for opening a web live voice stream. */
fun checkWebLiveAudioAvailability(
    webLiveActive: Boolean,
    phoneLiveActive: Boolean,
    speechReady: Boolean,
): WebLiveAudioAvailability = when {
    phoneLiveActive -> WebLiveAudioAvailability(false, "phone_live_active", "手机正在实时指令中")
    !webLiveActive -> WebLiveAudioAvailability(false, "live_not_active", "请先开启实时指令")
    !speechReady -> WebLiveAudioAvailability(
        false,
        "speech_not_ready",
        "离线语音模型未安装，请先在手机设置下载（约 104 MB）",
    )
    else -> WebLiveAudioAvailability(true)
}

/**
 * Owns the single active web live voice session (one WebSocket stream at a time) and its lifecycle.
 * All Android/native dependencies arrive as lambdas so this class is JVM-testable.
 */
class WebLiveAudioManager(
    private val webLiveActive: () -> Boolean,
    private val phoneLiveActive: () -> Boolean,
    private val speechReady: () -> Boolean,
    private val recognizerFactory: () -> DualStageRecognizer,
    private val submitFinal: (String) -> LiveSubmitResult,
    private val updatePartial: (String) -> Unit,
    private val onSpeechStart: () -> Unit = {},
    private val onUtteranceAbandoned: () -> Unit = {},
    private val onActiveChanged: (Boolean) -> Unit = {},
    /**
     * H18-06: captures the owning live-session identity when this audio connection is created;
     * all callbacks from this connection are bound to that exact identity/lease.
     */
    private val captureConnectionBinding: () -> Any? = { null },
    private val submitFinalBound: ((String, Any?) -> LiveSubmitResult)? = null,
    private val updatePartialBound: ((String, Any?) -> Unit)? = null,
    private val onSpeechStartBound: ((Any?) -> Unit)? = null,
    private val onUtteranceAbandonedBound: ((Any?) -> Unit)? = null,
    /**
     * N-02: independent close cleanup path. Invoked synchronously when a connection closes
     * (with its frozen binding) BEFORE the manager releases the active slot; unlike normal
     * partial/utterance callbacks it is not gated by connectionClosed/connectionPermit.
     */
    private val onConnectionClosed: () -> Unit = {},
    private val onConnectionClosedBound: ((Any?) -> Unit)? = null,
) {
    private val lock = Any()
    private var active: WebLiveAudioSession? = null
    private var activeClosedFlag: AtomicBoolean? = null
    /** H18-06 test hook: runs after the connection-closed flag is set and before close waits. */
    @Volatile internal var afterCloseFlagSetHook: (() -> Unit)? = null

    fun open(emit: (WebLiveAudioEvent) -> Unit): WebLiveAudioOpenResult = synchronized(lock) {
        val availability = checkWebLiveAudioAvailability(
            webLiveActive = webLiveActive(),
            phoneLiveActive = phoneLiveActive(),
            speechReady = speechReady(),
        )
        if (!availability.ok) {
            return WebLiveAudioOpenResult.Error(availability.code, availability.message)
        }
        if (active != null) {
            return WebLiveAudioOpenResult.Error("busy", "已有网页语音连接")
        }
        val connectionBinding = captureConnectionBinding()
        val connectionPermit = WebLiveConnectionPermit()
        val effectiveBinding: Any? = if (connectionBinding is WebLiveConnectionBinding) {
            connectionBinding.copy(connectionPermit = connectionPermit)
        } else {
            connectionBinding
        }
        val connectionClosed = AtomicBoolean(false)
        lateinit var session: WebLiveAudioSession
        session = WebLiveAudioSession(
            recognizerFactory = recognizerFactory,
            submitFinal = { text ->
                // H19-06: re-validate the shared synchronous close/permit flag at submit time.
                if (connectionClosed.get() || !connectionPermit.isOpen()) {
                    LiveSubmitResult("rejected", "实时指令已结束")
                } else if (submitFinalBound != null) {
                    submitFinalBound.invoke(text, effectiveBinding)
                } else {
                    submitFinal(text)
                }
            },
            emit = emit,
            updatePartial = { text ->
                if (!connectionClosed.get() && connectionPermit.isOpen()) {
                    if (updatePartialBound != null) updatePartialBound.invoke(text, effectiveBinding)
                    else updatePartial(text)
                }
            },
            onSpeechStart = {
                if (!connectionClosed.get() && connectionPermit.isOpen()) {
                    if (onSpeechStartBound != null) onSpeechStartBound.invoke(effectiveBinding)
                    else onSpeechStart()
                }
            },
            onUtteranceAbandoned = {
                if (!connectionClosed.get() && connectionPermit.isOpen()) {
                    if (onUtteranceAbandonedBound != null) {
                        onUtteranceAbandonedBound.invoke(effectiveBinding)
                    } else {
                        onUtteranceAbandoned()
                    }
                }
            },
            connectionPermit = connectionPermit,
            onClosed = {
                connectionClosed.set(true)
                connectionPermit.revoke()
                // N-02: clear partial/utterance captured by this connection before releasing the
                // active slot; never goes through the permit-gated submit/partial callbacks.
                runCatching {
                    if (onConnectionClosedBound != null) {
                        onConnectionClosedBound.invoke(effectiveBinding)
                    } else {
                        if (effectiveBinding != null && updatePartialBound != null) {
                            updatePartialBound.invoke("", effectiveBinding)
                        } else {
                            updatePartial("")
                        }
                        if (effectiveBinding != null && onUtteranceAbandonedBound != null) {
                            onUtteranceAbandonedBound.invoke(effectiveBinding)
                        } else {
                            onUtteranceAbandoned()
                        }
                    }
                }
                onSessionClosed(session)
            },
        )
        active = session
        activeClosedFlag = connectionClosed
        session.start()
        onActiveChanged(true)
        return WebLiveAudioOpenResult.Ok(session)
    }

    fun closeActive() {
        val current: WebLiveAudioSession?
        synchronized(lock) {
            activeClosedFlag?.set(true)
            current = active
        }
        // H19-06: revoke the shared connection permit synchronously BEFORE close waits; any
        // in-flight recognition result/submit re-verifies this permit (and the session close
        // below notifies the manager synchronously when the handle itself is closed).
        current?.revokeConnectionPermitForClose()
        afterCloseFlagSetHook?.let { runCatching { it() } }
        current?.close()
    }

    private fun onSessionClosed(session: WebLiveAudioSession) {
        var changed = false
        synchronized(lock) {
            if (active === session) {
                active = null
                activeClosedFlag = null
                changed = true
            }
        }
        if (changed) onActiveChanged(false)
    }
}

/**
 * One streaming web voice recognition session: PCM16LE frames are queued from the WebSocket reader and
 * decoded serially on a dedicated worker using the shared dual-stage recognizer.
 */
class WebLiveAudioSession(
    private val recognizerFactory: () -> DualStageRecognizer,
    private val submitFinal: (String) -> LiveSubmitResult,
    private val emit: (WebLiveAudioEvent) -> Unit,
    private val updatePartial: (String) -> Unit,
    private val onSpeechStart: () -> Unit = {},
    private val onUtteranceAbandoned: () -> Unit = {},
    private val onClosed: () -> Unit = {},
    private val connectionPermit: WebLiveConnectionPermit? = null,
) : WebLiveAudioHandle {
    private val closed = AtomicBoolean(false)
    private val finishing = AtomicBoolean(false)
    private val releaseScheduled = AtomicBoolean(false)
    private val closedNotified = AtomicBoolean(false)
    private val releaseLatch = CountDownLatch(1)
    private val queuedBytes = AtomicLong(0)
    private val audioBuffer = Pcm16AudioBuffer()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "droidcue-web-live-audio").apply { isDaemon = true }
    }

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var recognizer: DualStageRecognizer? = null

    @Volatile
    private var lastPartial: String = ""

    fun start() {
        if (closed.get() || finishing.get()) return
        try {
            executor.execute {
                workerThread = Thread.currentThread()
                if (closed.get()) return@execute
                val created = try {
                    recognizerFactory()
                } catch (e: Throwable) {
                    fail("离线语音识别初始化失败：${e.message?.takeIf { it.isNotBlank() } ?: "未知错误"}")
                    return@execute
                }
                if (closed.get()) {
                    runCatching { created.close() }
                    return@execute
                }
                recognizer = created
            }
        } catch (_: RejectedExecutionException) {
            releaseOnWorker()
        }
    }

    override fun feedPcm16(bytes: ByteArray) {
        if (bytes.isEmpty() || closed.get() || finishing.get()) return
        if (bytes.size > MAX_FEED_BYTES) return
        val queued = queuedBytes.addAndGet(bytes.size.toLong())
        if (queued > MAX_QUEUED_BYTES) {
            queuedBytes.addAndGet(-bytes.size.toLong())
            return
        }
        try {
            executor.execute {
                if (closed.get()) return@execute
                try {
                    val current = recognizer ?: return@execute
                    val samples = audioBuffer.append(bytes)
                    if (samples.isEmpty()) return@execute
                    dispatchEvents(current.acceptSamples(samples))
                } catch (e: Throwable) {
                    fail("离线语音识别出错：${e.message?.takeIf { it.isNotBlank() } ?: "未知错误"}")
                } finally {
                    queuedBytes.addAndGet(-bytes.size.toLong())
                }
            }
        } catch (_: RejectedExecutionException) {
            queuedBytes.addAndGet(-bytes.size.toLong())
        }
    }

    /** Flushes remaining audio/VAD speech, finalizes it, then releases the recognizer. Idempotent. */
    fun finish() {
        if (!finishing.compareAndSet(false, true)) return
        if (closed.get()) return
        scheduleRelease(flushFirst = true)
    }

    internal fun revokeConnectionPermitForClose() {
        runCatching { connectionPermit?.revoke() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // H19-06: revoke the shared permit and notify the manager SYNCHRONOUSLY before waiting for
        // the worker, so a real socket close is visible to callbacks immediately (not after the
        // async release thread runs).
        val hadPartial = lastPartial.isNotEmpty()
        lastPartial = ""
        runCatching { connectionPermit?.revoke() }
        notifyClosed()
        if (hadPartial) runCatching { updatePartial("") }
        runCatching { onUtteranceAbandoned() }
        scheduleRelease(flushFirst = false)
        if (Thread.currentThread() !== workerThread) {
            runCatching { releaseLatch.await(RELEASE_WAIT_MS, TimeUnit.MILLISECONDS) }
        }
    }

    private fun scheduleRelease(flushFirst: Boolean) {
        if (!releaseScheduled.compareAndSet(false, true)) return
        try {
            executor.execute {
                try {
                    if (flushFirst && !closed.get()) {
                        val current = recognizer
                        if (current != null) {
                            val events = runCatching { current.flush() }.getOrElse { emptyList() }
                            dispatchEvents(events)
                        }
                    }
                } finally {
                    releaseOnWorker()
                }
            }
            executor.shutdown()
        } catch (_: RejectedExecutionException) {
            releaseOnWorker()
        }
    }

    private fun releaseOnWorker() {
        val current = recognizer
        recognizer = null
        runCatching { current?.close() }
        clearPartialSilently()
        notifyClosed()
        releaseLatch.countDown()
        runCatching { executor.shutdown() }
        if (Thread.currentThread() === workerThread) workerThread = null
    }

    private fun notifyClosed() {
        if (closedNotified.compareAndSet(false, true)) {
            runCatching { onClosed() }
        }
    }

    private fun dispatchEvents(events: List<SpeechEvent>) {
        for (event in events) {
            if (closed.get()) return
            when (event) {
                is SpeechEvent.Partial -> handlePartial(event.text)
                is SpeechEvent.Final -> handleFinal(event.text)
                // H20/M23: VAD speech onset is the real utterance-start boundary; bind the pending
                // confirmation before any partial is recognized.
                SpeechEvent.SpeechStarted -> if (!closed.get()) runCatching { onSpeechStart() }
            }
        }
    }

    private fun handlePartial(text: String) {
        if (closed.get()) return
        if (text == lastPartial) return
        lastPartial = text
        runCatching { updatePartial(text) }
        safeEmit(WebLiveAudioEvent.Partial(text))
    }

    private fun handleFinal(raw: String) {
        // H19-06: a closed audio connection must never submit a late final. A manager-level
        // closeActive revokes the shared permit first; the submit wrapper then returns rejected
        // (keeping the observable rejected Result), while an actually closed handle drops work.
        if (closed.get()) return
        val text = raw.trim()
        clearPartialForFinal()
        if (text.isEmpty()) {
            runCatching { onUtteranceAbandoned() }
            return
        }
        safeEmit(WebLiveAudioEvent.Final(text))
        val result = runCatching { submitFinal(text) }.getOrElse { error ->
            LiveSubmitResult("rejected", error.message?.takeIf { it.isNotBlank() } ?: "实时指令执行失败")
        }
        if (closed.get()) return
        safeEmit(
            WebLiveAudioEvent.Result(
                action = result.action,
                message = result.message,
                taskId = result.taskId,
                text = text,
                cancelReason = result.cancelReason,
                errorCode = result.errorCode,
                retryable = result.retryable,
                cancelState = result.cancelState,
            )
        )
    }

    private fun fail(message: String) {
        if (closed.get()) return
        lastPartial = ""
        runCatching { updatePartial("") }
        runCatching { onUtteranceAbandoned() }
        safeEmit(WebLiveAudioEvent.Error("recognize_failed", message))
        close()
    }

    private fun clearPartialForFinal() {
        if (lastPartial.isEmpty()) return
        lastPartial = ""
        runCatching { updatePartial("") }
        safeEmit(WebLiveAudioEvent.Partial(""))
    }

    private fun clearPartialSilently() {
        val hadPartial = lastPartial.isNotEmpty()
        lastPartial = ""
        if (hadPartial) runCatching { updatePartial("") }
    }

    private fun safeEmit(event: WebLiveAudioEvent) {
        runCatching { emit(event) }
    }

    private companion object {
        const val MAX_FEED_BYTES = 64 * 1024
        const val MAX_QUEUED_BYTES = 2L * 1024 * 1024
        const val RELEASE_WAIT_MS = 2_000L
    }
}
