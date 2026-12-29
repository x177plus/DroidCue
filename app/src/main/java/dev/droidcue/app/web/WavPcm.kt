package dev.droidcue.app.web

sealed interface WavPcmResult {
    data class Ok(val samples: FloatArray, val durationMs: Long) : WavPcmResult
    data class Error(val message: String) : WavPcmResult
}

const val WAV_SAMPLE_RATE = 16000
const val WAV_MAX_SECONDS = 60
const val WAV_MAX_SAMPLES = WAV_SAMPLE_RATE * WAV_MAX_SECONDS

/**
 * Parses a RIFF/WAVE file that must be 16 kHz mono 16-bit PCM.
 * Tolerates extra chunks (JUNK/LIST/fact/...) and odd-sized chunk padding.
 */
fun parsePcm16ToMonoFloat(wav: ByteArray): WavPcmResult {
    if (wav.size < 12 || !asciiMatches(wav, 0, "RIFF") || !asciiMatches(wav, 8, "WAVE")) {
        return WavPcmResult.Error("不是有效的 WAV 文件")
    }
    var offset = 12
    var fmtFound = false
    var audioFormat = 0
    var channels = 0
    var sampleRate = 0
    var bitsPerSample = 0
    var dataOffset = -1
    var dataSize = -1L

    while (offset + 8 <= wav.size) {
        val id = String(wav, offset, 4, Charsets.US_ASCII)
        val size = readU32(wav, offset + 4)
        val contentStart = offset + 8
        if (size < 0 || contentStart.toLong() + size > wav.size.toLong()) {
            if (id == "data") return WavPcmResult.Error("WAV 数据不完整")
            break
        }
        when (id) {
            "fmt " -> {
                if (size < 16) return WavPcmResult.Error("WAV fmt 块不完整")
                audioFormat = readU16(wav, contentStart)
                channels = readU16(wav, contentStart + 2)
                sampleRate = readU32(wav, contentStart + 4).toInt()
                bitsPerSample = readU16(wav, contentStart + 14)
                fmtFound = true
            }
            "data" -> {
                dataOffset = contentStart
                dataSize = size
            }
        }
        offset = contentStart + size.toInt() + (size.toInt() and 1)
    }

    if (!fmtFound) return WavPcmResult.Error("WAV 缺少 fmt 块")
    if (audioFormat != 1) return WavPcmResult.Error("仅支持 PCM 编码的 WAV（format=$audioFormat）")
    if (channels != 1) return WavPcmResult.Error("仅支持单声道（当前 $channels 声道）")
    if (sampleRate != WAV_SAMPLE_RATE) return WavPcmResult.Error("仅支持 16000 Hz 采样率（当前 $sampleRate Hz）")
    if (bitsPerSample != 16) return WavPcmResult.Error("仅支持 16 位采样（当前 $bitsPerSample 位）")
    if (dataOffset < 0) return WavPcmResult.Error("WAV 缺少 data 块")

    val sampleCountLong = dataSize / 2
    if (sampleCountLong > WAV_MAX_SAMPLES) {
        return WavPcmResult.Error("音频超过 ${WAV_MAX_SECONDS} 秒上限")
    }
    val sampleCount = sampleCountLong.toInt()
    val samples = FloatArray(sampleCount)
    var p = dataOffset
    for (i in 0 until sampleCount) {
        val lo = wav[p].toInt() and 0xFF
        val hi = wav[p + 1].toInt()
        val value = (hi shl 8) or lo
        samples[i] = value / 32768f
        p += 2
    }
    val durationMs = sampleCount * 1000L / WAV_SAMPLE_RATE
    return WavPcmResult.Ok(samples, durationMs)
}

private fun asciiMatches(bytes: ByteArray, offset: Int, text: String): Boolean {
    if (offset + text.length > bytes.size) return false
    for (i in text.indices) {
        if (bytes[offset + i].toInt() and 0xFF != text[i].code) return false
    }
    return true
}

private fun readU16(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readU32(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFF) or
        ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFF) shl 24)
