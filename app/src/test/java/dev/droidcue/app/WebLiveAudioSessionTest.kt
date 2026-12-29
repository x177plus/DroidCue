package dev.droidcue.app

import dev.droidcue.app.voice.DualStageRecognizer
import dev.droidcue.app.voice.SpeechEvent
import dev.droidcue.app.web.LiveSubmitResult
import dev.droidcue.app.web.WebLiveAudioEvent
import dev.droidcue.app.web.WebLiveAudioManager
import dev.droidcue.app.web.WebLiveAudioOpenResult
import dev.droidcue.app.web.WebLiveAudioSession
import dev.droidcue.app.web.WebLiveAudioAvailability
import dev.droidcue.app.web.checkWebLiveAudioAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WebLiveAudioSessionTest {
    private class FakeRecognizer(
        private val script: (callIndex: Int, samples: FloatArray) -> List<SpeechEvent> = { _, _ -> emptyList() },
        private val flushEvents: List<SpeechEvent> = emptyList(),
        private val failWith: Throwable? = null,
    ) : DualStageRecognizer {
        val sampleChunks = CopyOnWriteArrayList<FloatArray>()
        val samplesTotal = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        val flushCalled = AtomicBoolean(false)
        private val calls = AtomicInteger(0)

        override val speechDetected: Boolean = true

        override fun acceptSamples(samples: FloatArray): List<SpeechEvent> {
            if (failWith != null) throw failWith
            sampleChunks += samples.copyOf()
            samplesTotal.addAndGet(samples.size)
            val index = calls.getAndIncrement()
            return script(index, samples)
        }

        override fun flush(): List<SpeechEvent> {
            flushCalled.set(true)
            return flushEvents
        }

        override fun cancelUtterance(): List<SpeechEvent> = emptyList()

        override fun close() {
            closed.set(true)
        }
    }

    private class Recorder {
        val events = CopyOnWriteArrayList<WebLiveAudioEvent>()
        val partialUpdates = CopyOnWriteArrayList<String>()
        fun emit(event: WebLiveAudioEvent) {
            events += event
        }
        fun updatePartial(text: String) {
            partialUpdates += text
        }
    }

    private fun waitUntil(timeoutMs: Long = 3000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun availabilityCheckCoversAllGatesWithExactMessages() {
        assertEquals(
            WebLiveAudioAvailability(false, "live_not_active", "请先开启实时指令"),
            checkWebLiveAudioAvailability(webLiveActive = false, phoneLiveActive = false, speechReady = false),
        )
        assertEquals(
            WebLiveAudioAvailability(false, "phone_live_active", "手机正在实时指令中"),
            checkWebLiveAudioAvailability(webLiveActive = false, phoneLiveActive = true, speechReady = true),
        )
        assertEquals(
            WebLiveAudioAvailability(
                false,
                "speech_not_ready",
                "离线语音模型未安装，请先在手机设置下载（约 104 MB）",
            ),
            checkWebLiveAudioAvailability(webLiveActive = true, phoneLiveActive = false, speechReady = false),
        )
        assertTrue(checkWebLiveAudioAvailability(true, false, true).ok)
    }

    @Test
    fun managerAllowsOnlyOneSessionAndReopensAfterClose() {
        var webLive = false
        var phoneLive = false
        var speechReady = false
        val activeChanges = CopyOnWriteArrayList<Boolean>()
        val recognizer = FakeRecognizer()
        var recognizerCreated = false
        val manager = WebLiveAudioManager(
            webLiveActive = { webLive },
            phoneLiveActive = { phoneLive },
            speechReady = { speechReady },
            recognizerFactory = {
                recognizerCreated = true
                recognizer
            },
            submitFinal = { LiveSubmitResult("submitted", "已开始执行", "t_1") },
            updatePartial = {},
            onActiveChanged = { activeChanges += it },
        )

        assertEquals(
            WebLiveAudioOpenResult.Error("live_not_active", "请先开启实时指令"),
            manager.open { },
        )
        webLive = true
        phoneLive = true
        assertEquals(
            WebLiveAudioOpenResult.Error("phone_live_active", "手机正在实时指令中"),
            manager.open { },
        )
        phoneLive = false
        val notReady = manager.open { } as WebLiveAudioOpenResult.Error
        assertEquals("speech_not_ready", notReady.code)
        assertEquals("离线语音模型未安装，请先在手机设置下载（约 104 MB）", notReady.message)

        speechReady = true
        val first = manager.open { } as WebLiveAudioOpenResult.Ok
        val busy = manager.open { } as WebLiveAudioOpenResult.Error
        assertEquals("busy", busy.code)
        assertEquals("已有网页语音连接", busy.message)
        assertEquals(listOf(true), activeChanges)

        first.handle.close()
        waitUntil { activeChanges.size >= 2 && activeChanges[1] == false }
        val second = manager.open { } as WebLiveAudioOpenResult.Ok
        second.handle.close()
        // A session closed before its initializer runs never creates a recognizer at all.
        waitUntil { activeChanges.size >= 4 && activeChanges.last() == false }
        if (recognizerCreated) assertTrue(recognizer.closed.get())
    }

    @Test
    fun sessionConvertsPcmAndEmitsPartialFinalResultInOrder() {
        val recorder = Recorder()
        val submitted = CopyOnWriteArrayList<String>()
        val closed = CountDownLatch(1)
        val fake = FakeRecognizer(
            script = { _, _ ->
                listOf(
                    SpeechEvent.Partial("打开"),
                    SpeechEvent.Final("打开设置"),
                    SpeechEvent.Final("   "),
                )
            },
        )
        val session = WebLiveAudioSession(
            recognizerFactory = { fake },
            submitFinal = { text ->
                submitted += text
                LiveSubmitResult("submitted", "已开始执行", "t_1")
            },
            emit = recorder::emit,
            updatePartial = recorder::updatePartial,
            onClosed = { closed.countDown() },
        )
        session.start()
        // Little-endian 0x4000 (0.5f) split across two WebSocket frames.
        session.feedPcm16(byteArrayOf(0x00))
        session.feedPcm16(byteArrayOf(0x40, 0x00, 0x00))

        waitUntil { recorder.events.size >= 4 }
        assertEquals(listOf("打开设置"), submitted.toList())
        assertEquals(1, fake.sampleChunks.size)
        val samples = fake.sampleChunks[0]
        assertEquals(2, samples.size)
        assertEquals(0.5f, samples[0], 1e-4f)
        assertEquals(0f, samples[1], 1e-4f)

        val events = recorder.events.toList()
        assertEquals(4, events.size)
        assertEquals(WebLiveAudioEvent.Partial("打开"), events[0])
        assertEquals(WebLiveAudioEvent.Partial(""), events[1])
        assertEquals(WebLiveAudioEvent.Final("打开设置"), events[2])
        assertEquals(
            WebLiveAudioEvent.Result("submitted", "已开始执行", "t_1", "打开设置"),
            events[3],
        )
        assertEquals(listOf("打开", ""), recorder.partialUpdates.toList())

        session.close()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertTrue(fake.closed.get())
        // Idempotent close and ignored feeds afterwards.
        session.close()
        session.feedPcm16(byteArrayOf(1, 0))
        Thread.sleep(30)
        assertEquals(1, fake.sampleChunks.size)
    }

    @Test
    fun sessionMapsAppendedAndRejectedResults() {
        val recorder = Recorder()
        val results = listOf(
            LiveSubmitResult("appended", "已追加到当前任务", null),
            LiveSubmitResult("rejected", "手机正在执行其他任务", null),
        )
        val index = AtomicInteger(0)
        val fake = FakeRecognizer(
            script = { callIndex, _ ->
                if (callIndex == 0) listOf(SpeechEvent.Final("第一句"), SpeechEvent.Final("第二句")) else emptyList()
            },
        )
        val session = WebLiveAudioSession(
            recognizerFactory = { fake },
            submitFinal = { results[index.getAndIncrement()] },
            emit = recorder::emit,
            updatePartial = recorder::updatePartial,
        )
        session.start()
        session.feedPcm16(byteArrayOf(0x11, 0x22, 0x33, 0x44))
        waitUntil { recorder.events.count { it is WebLiveAudioEvent.Result } >= 2 }

        val resultEvents = recorder.events.filterIsInstance<WebLiveAudioEvent.Result>()
        assertEquals("appended", resultEvents[0].action)
        assertEquals("已追加到当前任务", resultEvents[0].message)
        assertEquals("第一句", resultEvents[0].text)
        assertEquals(null, resultEvents[0].taskId)
        assertEquals("rejected", resultEvents[1].action)
        assertEquals("手机正在执行其他任务", resultEvents[1].message)
        assertEquals("第二句", resultEvents[1].text)
        session.close()
    }

    @Test
    fun sessionPreservesStructuredCancellationFailureFields() {
        val recorder = Recorder()
        val fake = FakeRecognizer(
            script = { _, _ -> listOf(SpeechEvent.Final("终止操作")) },
        )
        val session = WebLiveAudioSession(
            recognizerFactory = { fake },
            submitFinal = {
                LiveSubmitResult(
                    action = "rejected",
                    message = "取消尚未持久化，可重试",
                    taskId = null,
                    cancelReason = "web_stop",
                    errorCode = "persistence_unavailable",
                    retryable = true,
                    cancelState = "persistence_pending",
                )
            },
            emit = recorder::emit,
            updatePartial = recorder::updatePartial,
        )
        session.start()
        session.feedPcm16(byteArrayOf(0x11, 0x22, 0x33, 0x44))
        waitUntil { recorder.events.any { it is WebLiveAudioEvent.Result } }
        val result = recorder.events.filterIsInstance<WebLiveAudioEvent.Result>().single()
        assertEquals("rejected", result.action)
        assertEquals("web_stop", result.cancelReason)
        assertEquals("persistence_unavailable", result.errorCode)
        assertTrue(result.retryable)
        assertEquals("persistence_pending", result.cancelState)
        session.close()
    }

    @Test
    fun finishFlushesRecognizerAndFinalizesSpeech() {
        val recorder = Recorder()
        val submitted = CopyOnWriteArrayList<String>()
        val closed = CountDownLatch(1)
        val fake = FakeRecognizer(
            flushEvents = listOf(
                SpeechEvent.Partial("剩余"),
                SpeechEvent.Final("剩余文本"),
            ),
        )
        val session = WebLiveAudioSession(
            recognizerFactory = { fake },
            submitFinal = { text ->
                submitted += text
                LiveSubmitResult("appended", "已追加到当前任务", null)
            },
            emit = recorder::emit,
            updatePartial = recorder::updatePartial,
            onClosed = { closed.countDown() },
        )
        session.start()
        session.finish()
        waitUntil { submitted.contains("剩余文本") }
        assertTrue(fake.flushCalled.get())
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertTrue(fake.closed.get())
        assertTrue(recorder.events.contains(WebLiveAudioEvent.Final("剩余文本")))
        assertTrue(
            recorder.events.contains(
                WebLiveAudioEvent.Result("appended", "已追加到当前任务", null, "剩余文本"),
            ),
        )
        val before = fake.samplesTotal.get()
        session.feedPcm16(byteArrayOf(0, 0))
        Thread.sleep(30)
        assertEquals(before, fake.samplesTotal.get())
    }

    @Test
    fun recognitionErrorEmitsErrorEventAndClosesSession() {
        val recorder = Recorder()
        val closed = CountDownLatch(1)
        val fake = FakeRecognizer(failWith = IllegalStateException("boom"))
        val session = WebLiveAudioSession(
            recognizerFactory = { fake },
            submitFinal = { LiveSubmitResult("submitted", "ok", "t_1") },
            emit = recorder::emit,
            updatePartial = recorder::updatePartial,
            onClosed = { closed.countDown() },
        )
        session.start()
        session.feedPcm16(byteArrayOf(1, 0))
        waitUntil { recorder.events.any { it is WebLiveAudioEvent.Error } }
        val error = recorder.events.filterIsInstance<WebLiveAudioEvent.Error>().first()
        assertEquals("recognize_failed", error.code)
        assertTrue(error.message.contains("boom"))
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertTrue(fake.closed.get())
        assertTrue(recorder.partialUpdates.contains(""))
    }

    @Test
    fun recognizerInitFailureEmitsErrorAndNotifiesClosed() {
        val recorder = Recorder()
        val closed = CountDownLatch(1)
        val session = WebLiveAudioSession(
            recognizerFactory = { throw IllegalStateException("model missing") },
            submitFinal = { LiveSubmitResult("submitted", "ok", "t_1") },
            emit = recorder::emit,
            updatePartial = recorder::updatePartial,
            onClosed = { closed.countDown() },
        )
        session.start()
        waitUntil { recorder.events.any { it is WebLiveAudioEvent.Error } }
        val error = recorder.events.filterIsInstance<WebLiveAudioEvent.Error>().first()
        assertEquals("recognize_failed", error.code)
        assertTrue(error.message.contains("初始化失败"))
        assertTrue(error.message.contains("model missing"))
        assertTrue(closed.await(2, TimeUnit.SECONDS))
    }
}
