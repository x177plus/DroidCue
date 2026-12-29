package dev.droidcue.app.voice

/**
 * Incremental PCM16LE byte stream -> mono float samples in [-1, 1].
 * Handles arbitrary chunk boundaries (including a single trailing odd byte carried across appends).
 * Not thread-safe; callers serialize access.
 */
class Pcm16AudioBuffer(
    private val maxBytesPerAppend: Int = DEFAULT_MAX_BYTES_PER_APPEND,
) {
    private var hasOddByte = false
    private var oddByte = 0

    init {
        require(maxBytesPerAppend > 0) { "maxBytesPerAppend must be positive" }
    }

    /**
     * Appends [length] bytes starting at [offset] and converts every complete 16-bit LE sample.
     * A trailing odd byte is retained until the next append. Inputs larger than [maxBytesPerAppend]
     * are rejected with [IllegalArgumentException] to bound transient allocation.
     */
    fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): FloatArray {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "读取范围不合法" }
        require(length <= maxBytesPerAppend) { "音频分片过大（$length 字节，上限 $maxBytesPerAppend）" }
        if (length == 0) return FloatArray(0)

        var index = offset
        val end = offset + length
        val totalBytes = (if (hasOddByte) 1 else 0) + length
        val sampleCount = totalBytes / 2
        val samples = FloatArray(sampleCount)
        var outIndex = 0

        if (hasOddByte) {
            if (index < end) {
                val hi = bytes[index].toInt()
                val value = ((hi shl 8) or oddByte).toShort()
                samples[outIndex++] = value / 32768f
                index++
                hasOddByte = false
            }
        }

        while (index + 1 < end) {
            val lo = bytes[index].toInt() and 0xFF
            val hi = bytes[index + 1].toInt()
            val value = ((hi shl 8) or lo).toShort()
            samples[outIndex++] = value / 32768f
            index += 2
        }

        if (index < end) {
            hasOddByte = true
            oddByte = bytes[index].toInt() and 0xFF
        }
        return samples
    }

    fun reset() {
        hasOddByte = false
        oddByte = 0
    }

    companion object {
        /** 64 KiB matches the WebSocket binary frame cap (~2 s of 16 kHz mono PCM16). */
        const val DEFAULT_MAX_BYTES_PER_APPEND = 64 * 1024
    }
}
