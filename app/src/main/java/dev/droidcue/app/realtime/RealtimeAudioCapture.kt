package dev.droidcue.app.realtime

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * Captures 16 kHz mono PCM16 for the live session. Audio lives in memory only and is forwarded as
 * bytes; nothing is ever written to disk or logged. Prefers VOICE_COMMUNICATION (some devices
 * enable hardware echo cancellation there), then VOICE_RECOGNITION, then MIC.
 *
 * Threading: [stop] returns immediately (safe from the main thread). The capture worker thread is
 * the single owner of [AudioRecord.release]; [stop] only signals and calls `stop()` from a
 * background helper thread to unblock a pending read, then waits briefly for the worker.
 */
class RealtimeAudioCapture(
    private val onAudio: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var record: AudioRecord? = null
    private var worker: Thread? = null
    private val lock = Any()

    val isRunning: Boolean get() = running

    /** Starts capture; returns null on success or an error message. */
    @SuppressLint("MissingPermission")
    fun start(): String? {
        synchronized(lock) {
            if (running) return null
            val opened = runCatching { openRecord() }
            val openError = opened.exceptionOrNull()
            if (openError != null) return openError.message ?: "无法初始化麦克风"
            val rec = opened.getOrThrow()
            record = rec
            running = true
            val thread = Thread({ readLoop(rec) }, "realtime-audio-in").apply {
                isDaemon = true
                start()
            }
            worker = thread
            return null
        }
    }

    /** Non-blocking stop: signals the worker, unblocks AudioRecord.read on a helper thread. */
    fun stop() {
        val rec: AudioRecord?
        val thread: Thread?
        synchronized(lock) {
            if (!running && record == null) return
            running = false
            rec = record
            record = null
            thread = worker
            worker = null
        }
        if (rec == null) return
        Thread({
            runCatching { rec.stop() }
            if (thread != null && thread !== Thread.currentThread()) {
                runCatching { thread.join(600L) }
            }
        }, "realtime-audio-stop").apply {
            isDaemon = true
            start()
        }
    }

    private fun openRecord(): AudioRecord {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) throw IllegalStateException("设备不支持 16 kHz 单声道录音")
        val bufferSize = maxOf(minBuffer, FRAME_BYTES * 8)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        var lastError: String? = null
        for (source in sources) {
            var rec: AudioRecord? = null
            try {
                rec = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    lastError = "AudioRecord 初始化失败（音源 $source）"
                    runCatching { rec.release() }
                    continue
                }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    lastError = "麦克风未能开始录音（音源 $source）"
                    runCatching { rec.release() }
                    continue
                }
                return rec
            } catch (e: SecurityException) {
                runCatching { rec?.release() }
                throw IllegalStateException("未授予麦克风权限", e)
            } catch (e: Exception) {
                lastError = e.message ?: "麦克风不可用（音源 $source）"
                runCatching { rec?.release() }
            }
        }
        throw IllegalStateException(lastError ?: "无法初始化麦克风")
    }

    private fun readLoop(rec: AudioRecord) {
        val shorts = ShortArray(FRAME_SAMPLES)
        val bytes = ByteArray(FRAME_BYTES)
        var failure: String? = null
        try {
            while (running) {
                val read = try {
                    rec.read(shorts, 0, FRAME_SAMPLES)
                } catch (e: Throwable) {
                    failure = e.message ?: "麦克风读取异常"
                    break
                }
                if (read <= 0) {
                    if (read < 0) {
                        failure = "麦克风读取失败（错误码 $read）"
                        break
                    }
                    continue
                }
                var out = 0
                for (i in 0 until read) {
                    val sample = shorts[i].toInt()
                    bytes[out++] = (sample and 0xFF).toByte()
                    bytes[out++] = ((sample shr 8) and 0xFF).toByte()
                }
                // Never let a downstream send failure crash the capture thread.
                runCatching { onAudio(bytes.copyOf(out)) }
            }
        } finally {
            val intentionalStop = !running
            synchronized(lock) {
                if (record === rec) record = null
                if (worker === Thread.currentThread()) worker = null
                running = false
            }
            // Single owner of release: the capture thread that created/used the record.
            releaseRecord(rec)
            if (failure != null && !intentionalStop) runCatching { onError(failure ?: "麦克风不可用") }
        }
    }

    private fun releaseRecord(rec: AudioRecord) {
        runCatching { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() }
        runCatching { rec.release() }
    }

    companion object {
        const val SAMPLE_RATE: Int = 16_000
        const val FRAME_SAMPLES: Int = 1_600 // 100 ms
        const val FRAME_BYTES: Int = FRAME_SAMPLES * 2
    }
}
