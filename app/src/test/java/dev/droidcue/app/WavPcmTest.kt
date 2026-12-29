package dev.droidcue.app

import dev.droidcue.app.web.WavPcmResult
import dev.droidcue.app.web.parsePcm16ToMonoFloat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavPcmTest {
    @Test
    fun parsesStandard16kMonoPcm() {
        val input = shortArrayOf(-32768, 32767, 0, 16384, -16384)
        val result = parsePcm16ToMonoFloat(buildWav(input))
        assertTrue("expected Ok, got $result", result is WavPcmResult.Ok)
        val ok = result as WavPcmResult.Ok
        assertArrayEquals(
            floatArrayOf(-1f, 32767f / 32768f, 0f, 0.5f, -0.5f),
            ok.samples,
            0.0001f,
        )
        assertEquals(0L, ok.durationMs)
    }

    @Test
    fun toleratesExtraAndOddSizedChunks() {
        val input = shortArrayOf(-32768, 32767, 0, 16384)
        val wav = buildWav(input, extraJunkSize = 5, includeDataChunk = true)
        val result = parsePcm16ToMonoFloat(wav)
        assertTrue("expected Ok, got $result", result is WavPcmResult.Ok)
        val ok = result as WavPcmResult.Ok
        assertEquals(4, ok.samples.size)
        assertEquals(-1f, ok.samples[0], 0f)
        assertEquals(0.5f, ok.samples[3], 0.0001f)
    }

    @Test
    fun parsesEmptyDataAsEmptyArray() {
        val result = parsePcm16ToMonoFloat(buildWav(shortArrayOf()))
        assertTrue(result is WavPcmResult.Ok)
        assertEquals(0, (result as WavPcmResult.Ok).samples.size)
    }

    @Test
    fun rejectsInvalidFormats() {
        assertTrue(parsePcm16ToMonoFloat("not a wav file at all".toByteArray()) is WavPcmResult.Error)

        val wrongRate = buildWav(shortArrayOf(1, 2, 3), sampleRate = 44100)
        val rateResult = parsePcm16ToMonoFloat(wrongRate)
        assertTrue(rateResult is WavPcmResult.Error)
        assertTrue((rateResult as WavPcmResult.Error).message.contains("16000"))

        val stereo = buildWav(shortArrayOf(1, 2, 3), channels = 2)
        assertTrue(parsePcm16ToMonoFloat(stereo) is WavPcmResult.Error)

        val eightBit = buildWav(shortArrayOf(1, 2), bitsPerSample = 8)
        assertTrue(parsePcm16ToMonoFloat(eightBit) is WavPcmResult.Error)

        val noData = buildWav(shortArrayOf(1, 2), includeDataChunk = false)
        val noDataResult = parsePcm16ToMonoFloat(noData)
        assertTrue(noDataResult is WavPcmResult.Error)
        assertTrue((noDataResult as WavPcmResult.Error).message.contains("data"))

        val floatFormat = buildWav(shortArrayOf(1, 2), audioFormat = 3)
        assertTrue(parsePcm16ToMonoFloat(floatFormat) is WavPcmResult.Error)
    }

    @Test
    fun rejectsAudioLongerThanSixtySeconds() {
        val tooLong = ShortArray(16000 * 60 + 1)
        val result = parsePcm16ToMonoFloat(buildWav(tooLong))
        assertTrue(result is WavPcmResult.Error)
        assertTrue((result as WavPcmResult.Error).message.contains("60"))
    }

    private fun buildWav(
        samples: ShortArray,
        sampleRate: Int = 16000,
        channels: Int = 1,
        bitsPerSample: Int = 16,
        audioFormat: Int = 1,
        extraJunkSize: Int = 0,
        includeDataChunk: Boolean = true,
    ): ByteArray {
        val bytesPerSample = bitsPerSample / 8
        val dataBytes = samples.size * bytesPerSample
        val out = ByteArrayOutputStream()
        val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(0) // patched below
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        out.write(header.array())

        if (extraJunkSize > 0) {
            val junk = ByteArray(extraJunkSize) { (it + 1).toByte() }
            writeChunk(out, "JUNK", junk)
        }

        val fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        fmt.putShort(audioFormat.toShort())
        fmt.putShort(channels.toShort())
        fmt.putInt(sampleRate)
        fmt.putInt(sampleRate * channels * bytesPerSample)
        fmt.putShort((channels * bytesPerSample).toShort())
        fmt.putShort(bitsPerSample.toShort())
        writeChunk(out, "fmt ", fmt.array())

        if (includeDataChunk) {
            val data = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            if (bitsPerSample == 16) {
                samples.forEach { data.putShort(it) }
            } else if (bitsPerSample == 8) {
                samples.forEach { data.put((it.toInt() and 0xFF).toByte()) }
            }
            writeChunk(out, "data", data.array())
        }

        val all = out.toByteArray()
        val total = all.size - 8
        all[4] = (total and 0xFF).toByte()
        all[5] = ((total ushr 8) and 0xFF).toByte()
        all[6] = ((total ushr 16) and 0xFF).toByte()
        all[7] = ((total ushr 24) and 0xFF).toByte()
        return all
    }

    private fun writeChunk(out: ByteArrayOutputStream, id: String, content: ByteArray) {
        out.write(id.toByteArray(Charsets.US_ASCII))
        val size = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(content.size).array()
        out.write(size)
        out.write(content)
        if (content.size % 2 == 1) out.write(0)
    }
}
