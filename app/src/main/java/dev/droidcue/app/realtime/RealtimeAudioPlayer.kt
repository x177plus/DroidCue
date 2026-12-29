package dev.droidcue.app.realtime

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure decision for AudioTrack.write() results (M5). AudioTrack returns the number of bytes
 * written, 0 (temporary congestion), or a negative error code instead of throwing.
 */
object AudioWritePolicy {
    sealed interface Step {
        data class Advance(val bytes: Int) : Step
        data object RetryZero : Step
        data class Fatal(val message: String, val rebuild: Boolean) : Step
    }

    fun evaluate(requested: Int, written: Int, zeroStreak: Int, maxZeroStreak: Int = 8): Step = when {
        written < 0 -> Step.Fatal("音频播放写入失败（错误码 $written）", rebuild = true)
        written == 0 -> if (zeroStreak >= maxZeroStreak) {
            Step.Fatal("音频播放持续无法写入（连续零写入 $zeroStreak 次）", rebuild = true)
        } else {
            Step.RetryZero
        }
        written > requested -> Step.Advance(requested)
        else -> Step.Advance(written)
    }
}

/** Bounded per-chunk and cumulative queued PCM byte budget for the playback queue. */
class AudioQueueBudget(
    // Unified with the protocol decoder ceiling (H26): any chunk the Live protocol accepts must
    // also be playable instead of being silently dropped by a smaller player budget.
    private val maxChunkBytes: Int = GeminiLiveProtocol.MAX_AUDIO_CHUNK_BYTES,
    private val maxPendingBytes: Long = 384L * 1024L,
    private val maxPendingChunks: Int = 25,
) {
    private var bytes: Long = 0L
    private var chunks: Int = 0

    @Synchronized
    fun tryReserve(size: Int): Boolean {
        if (size <= 0 || size > maxChunkBytes) return false
        if (chunks + 1 > maxPendingChunks) return false
        if (bytes + size > maxPendingBytes) return false
        bytes += size
        chunks++
        return true
    }

    @Synchronized
    fun release(size: Int) {
        bytes = (bytes - size).coerceAtLeast(0L)
        chunks = (chunks - 1).coerceAtLeast(0)
    }

    @Synchronized
    fun pendingBytes(): Long = bytes
}

/**
 * Plays Gemini Live 24 kHz PCM16 mono audio when the session is configured for AUDIO output.
 *
 * - All AudioTrack init/play/write exceptions are caught inside the playback thread and reported
 *   once via [onError]; they can never crash the process.
 * - A bounded pending-chunk counter drops new audio under congestion.
 * - Writes are split into small chunks and check [generation] between chunks so [flush]
 *   (interrupted/barge-in) discards stale audio promptly instead of waiting for a long write.
 * - M5: negative/zero/short write results are honored via [AudioWritePolicy]; a persistent write
 *   failure releases and rebuilds the track on the next chunk.
 */
class RealtimeAudioPlayer(
    private val onError: (String) -> Unit = {},
) {
    private val generation = AtomicLong(0)
    private val released = AtomicBoolean(false)
    private val budget = AudioQueueBudget()
    private val errorReported = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "realtime-audio-out").apply { isDaemon = true }
    }
    private var track: AudioTrack? = null

    fun enqueue(pcm16: ByteArray) {
        if (released.get() || pcm16.isEmpty()) return
        // Bound single chunk size and cumulative queued PCM bytes before enqueueing.
        if (!budget.tryReserve(pcm16.size)) return
        val reservedBytes = pcm16.size
        val gen = generation.get()
        try {
            executor.execute {
                try {
                    if (released.get() || generation.get() != gen) return@execute
                    val t = ensureTrack() ?: return@execute
                    var offset = 0
                    var zeroStreak = 0
                    var activeTrack = t
                    while (offset < pcm16.size) {
                        if (released.get() || generation.get() != gen) break
                        val count = minOf(WRITE_CHUNK_BYTES, pcm16.size - offset)
                        val written = runCatching { activeTrack.write(pcm16, offset, count) }
                            .getOrElse {
                                reportError("音频播放写入失败：${it.message ?: it.javaClass.simpleName}")
                                -1
                            }
                        when (val step = AudioWritePolicy.evaluate(count, written, zeroStreak)) {
                            is AudioWritePolicy.Step.Advance -> {
                                offset += step.bytes
                                zeroStreak = 0
                            }
                            AudioWritePolicy.Step.RetryZero -> {
                                zeroStreak++
                                // Bound zero-write retries per chunk; yield briefly before retrying.
                                Thread.sleep(2)
                            }
                            is AudioWritePolicy.Step.Fatal -> {
                                reportError(step.message)
                                if (step.rebuild) {
                                    releaseTrack(activeTrack)
                                    track = null
                                    activeTrack = ensureTrack() ?: break
                                }
                                break
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (e: Throwable) {
                    reportError("音频播放异常：${e.message ?: e.javaClass.simpleName}")
                } finally {
                    budget.release(reservedBytes)
                }
            }
        } catch (_: Throwable) {
            budget.release(reservedBytes)
        }
    }

    /** Stops playback and discards all queued audio chunks (barge-in / interrupted). */
    fun flush() {
        generation.incrementAndGet()
        if (released.get()) return
        runCatching {
            executor.execute {
                val t = track ?: return@execute
                runCatching {
                    t.pause()
                    t.flush()
                    t.play()
                }
            }
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        generation.incrementAndGet()
        runCatching {
            executor.execute {
                val t = track
                track = null
                releaseTrack(t)
            }
        }
        runCatching { executor.shutdown() }
    }

    private fun releaseTrack(t: AudioTrack?) {
        if (t == null) return
        runCatching { t.pause() }
        runCatching { t.flush() }
        runCatching { t.release() }
    }

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        val created = runCatching { buildTrack() }.getOrNull()
        if (created == null) {
            reportError("无法初始化音频播放（AudioTrack 不可用）")
            return null
        }
        track = created
        return created
    }

    private fun buildTrack(): AudioTrack? {
        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferBytes = maxOf(minBuffer, SAMPLE_RATE / 2)
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val created = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { created.release() }
            return null
        }
        try {
            created.play()
        } catch (e: Throwable) {
            runCatching { created.release() }
            throw e
        }
        return created
    }

    private fun reportError(message: String) {
        if (errorReported.compareAndSet(false, true)) {
            runCatching { onError(message) }
        }
    }

    companion object {
        const val SAMPLE_RATE: Int = 24_000
        private const val WRITE_CHUNK_BYTES: Int = 960 // 20 ms mono PCM16 at 24 kHz
    }
}
