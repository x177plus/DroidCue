package dev.droidcue.app.voice

import com.k2fsa.sherpa.onnx.OfflineRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Whole-utterance offline recognition using the already-downloaded Paraformer-small model.
 * Config mirrors [SherpaVoiceEngine]'s offline recognizer; a single recognizer instance is reused.
 */
class VoiceFileRecognizer(private val models: SpeechModelManager) {
    private val mutex = Mutex()

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    suspend fun recognize(samples: FloatArray): Result<String> = withContext(Dispatchers.Default) {
        mutex.withLock {
            if (samples.isEmpty()) return@withLock Result.success("")
            if (!models.isReady()) {
                return@withLock Result.failure(IllegalStateException("离线语音模型未安装"))
            }
            try {
                val engine = ensureRecognizer()
                    ?: return@withLock Result.failure(IllegalStateException("离线语音模型初始化失败"))
                val stream = engine.createStream()
                try {
                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    engine.decode(stream)
                    Result.success(engine.getResult(stream).text.trim())
                } finally {
                    runCatching { stream.release() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
    }

    fun release() {
        val current = recognizer
        recognizer = null
        if (current != null) runCatching { current.release() }
    }

    private fun ensureRecognizer(): OfflineRecognizer? {
        recognizer?.let { return it }
        if (!models.isReady()) return null
        val created = createOfflineRecognizer(models)
        recognizer = created
        return created
    }

    private companion object {
        const val SAMPLE_RATE = SPEECH_SAMPLE_RATE
    }
}
