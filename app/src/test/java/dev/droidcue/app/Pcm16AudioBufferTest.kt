package dev.droidcue.app

import dev.droidcue.app.voice.Pcm16AudioBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Pcm16AudioBufferTest {
    private fun assertSamples(expected: FloatArray, actual: FloatArray) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("sample[$i]", expected[i], actual[i], 1e-6f)
        }
    }

    @Test
    fun emptyInputProducesNoSamples() {
        val buffer = Pcm16AudioBuffer()
        assertEquals(0, buffer.append(ByteArray(0)).size)
        assertEquals(0, buffer.append(byteArrayOf(1), 0, 0).size)
    }

    @Test
    fun decodesLittleEndian16BitToNormalizedFloats() {
        val buffer = Pcm16AudioBuffer()
        val bytes = byteArrayOf(
            0x00, 0x00, // 0
            0xFF.toByte(), 0x7F, // 32767
            0x00, 0x80.toByte(), // -32768
            0xFF.toByte(), 0xFF.toByte(), // -1
            0x00, 0x40, // 16384 -> 0.5
        )
        assertSamples(
            floatArrayOf(0f, 32767f / 32768f, -1f, -1f / 32768f, 0.5f),
            buffer.append(bytes),
        )
    }

    @Test
    fun carriesOddByteAcrossAppends() {
        val buffer = Pcm16AudioBuffer()
        assertEquals(0, buffer.append(byteArrayOf(0x34)).size)
        val first = buffer.append(byteArrayOf(0x12))
        assertSamples(floatArrayOf(0x1234 / 32768f), first)

        val second = buffer.append(byteArrayOf(0x78, 0x56, 0x01))
        assertSamples(floatArrayOf(0x5678 / 32768f), second)
        val third = buffer.append(byteArrayOf(0x00))
        assertSamples(floatArrayOf(0x0001 / 32768f), third)
    }

    @Test
    fun supportsOffsetAndLength() {
        val buffer = Pcm16AudioBuffer()
        val source = byteArrayOf(9, 0x00, 0x40, 0xAA.toByte(), 9)
        val samples = buffer.append(source, offset = 1, length = 2)
        assertSamples(floatArrayOf(0.5f), samples)
    }

    @Test
    fun resetClearsPendingOddByte() {
        val buffer = Pcm16AudioBuffer()
        assertEquals(0, buffer.append(byteArrayOf(0x34)).size)
        buffer.reset()
        val samples = buffer.append(byteArrayOf(0x01, 0x00))
        assertSamples(floatArrayOf(1f / 32768f), samples)
    }

    @Test
    fun rejectsAbnormallyLargeAppend() {
        val buffer = Pcm16AudioBuffer(maxBytesPerAppend = 4)
        assertSamples(floatArrayOf(0f, 0f), buffer.append(ByteArray(4)))
        try {
            buffer.append(ByteArray(5))
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        val defaultBuffer = Pcm16AudioBuffer()
        val max = Pcm16AudioBuffer.DEFAULT_MAX_BYTES_PER_APPEND
        assertEquals(max / 2, defaultBuffer.append(ByteArray(max)).size)
        try {
            defaultBuffer.append(ByteArray(max + 1))
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun allOutputsStayWithinNormalizedRange() {
        val buffer = Pcm16AudioBuffer()
        val bytes = ByteArray(256) { i ->
            when (i % 4) {
                0 -> 0xFF.toByte()
                1 -> 0x7F
                2 -> 0x00
                else -> 0x80.toByte()
            }
        }
        val samples = buffer.append(bytes)
        assertEquals(128, samples.size)
        assertTrue(samples.all { it >= -1f && it <= 1f })
    }
}
