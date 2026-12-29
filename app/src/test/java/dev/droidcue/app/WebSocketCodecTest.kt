package dev.droidcue.app

import dev.droidcue.app.web.WebSocketCodec
import dev.droidcue.app.web.WebSocketFrameParser
import dev.droidcue.app.web.WebSocketMessage
import dev.droidcue.app.web.WebSocketMessageAssembler
import dev.droidcue.app.web.WebSocketProtocolException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

class WebSocketCodecTest {
    private val maskKey = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)

    private fun maskedFrame(
        opcode: Int,
        payload: ByteArray,
        fin: Boolean = true,
        masked: Boolean = true,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((if (fin) 0x80 else 0) or (opcode and 0x0F))
        val len = payload.size
        val maskBit = if (masked) 0x80 else 0
        when {
            len < 126 -> out.write(maskBit or len)
            len <= 0xFFFF -> {
                out.write(maskBit or 126)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(maskBit or 127)
                val l = len.toLong()
                for (i in 0 until 8) out.write(((l ushr (56 - i * 8)) and 0xFF).toInt())
            }
        }
        if (masked) {
            for (b in maskKey) out.write(b.toInt() and 0xFF)
            for (i in payload.indices) {
                out.write((payload[i].toInt() xor (maskKey[i and 3].toInt() and 0xFF)) and 0xFF)
            }
        } else {
            out.write(payload)
        }
        return out.toByteArray()
    }

    private fun assertProtocolError(expectedCode: Int, block: () -> Unit) {
        try {
            block()
            fail("expected WebSocketProtocolException($expectedCode)")
        } catch (e: WebSocketProtocolException) {
            assertEquals(expectedCode, e.closeCode)
        }
    }

    @Test
    fun acceptKeyMatchesRfc6455Example() {
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            WebSocketCodec.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="),
        )
    }

    @Test
    fun encodeTextFrameUsesCorrectLengthFormsAndIsUnmasked() {
        val short = WebSocketCodec.encodeTextFrame("hi")
        assertArrayEquals(byteArrayOf(0x81.toByte(), 0x02, 'h'.code.toByte(), 'i'.code.toByte()), short)

        val mediumText = "a".repeat(200)
        val medium = WebSocketCodec.encodeTextFrame(mediumText)
        assertEquals(0x81, medium[0].toInt() and 0xFF)
        assertEquals(126, medium[1].toInt() and 0xFF)
        assertEquals(0, medium[2].toInt() and 0xFF)
        assertEquals(200, medium[3].toInt() and 0xFF)
        assertEquals(mediumText, String(medium.copyOfRange(4, medium.size), Charsets.UTF_8))

        val largeText = "b".repeat(70_000)
        val large = WebSocketCodec.encodeTextFrame(largeText)
        assertEquals(0x81, large[0].toInt() and 0xFF)
        assertEquals(127, large[1].toInt() and 0xFF)
        var len = 0L
        for (i in 0 until 8) len = (len shl 8) or (large[2 + i].toLong() and 0xFF)
        assertEquals(70_000L, len)
        assertEquals(10 + 70_000, large.size)

        val chinese = WebSocketCodec.encodeTextFrame("你好")
        assertEquals(0x81, chinese[0].toInt() and 0xFF)
        assertEquals(6, chinese[1].toInt() and 0xFF)
        assertEquals("你好", String(chinese.copyOfRange(2, chinese.size), Charsets.UTF_8))
    }

    @Test
    fun encodeClosePongAndPingFrames() {
        assertArrayEquals(byteArrayOf(0x88.toByte(), 0x02, 0x03, 0xE8.toByte()), WebSocketCodec.encodeCloseFrame(1000))
        assertArrayEquals(byteArrayOf(0x88.toByte(), 0x02, 0x03, 0xF1.toByte()), WebSocketCodec.encodeCloseFrame(1009))
        assertArrayEquals(byteArrayOf(0x8A.toByte(), 0x03, 1, 2, 3), WebSocketCodec.encodePong(byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(0x8A.toByte(), 0x00), WebSocketCodec.encodePong(ByteArray(0)))
    }

    @Test
    fun decodesMaskedBinaryAndControlFrames() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val frame = WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_BINARY, payload))
        assertEquals(true, frame?.fin)
        assertEquals(WebSocketCodec.OPCODE_BINARY, frame?.opcode)
        assertArrayEquals(payload, frame?.payload)

        val mediumPayload = ByteArray(300) { it.toByte() }
        val medium = WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_BINARY, mediumPayload))
        assertArrayEquals(mediumPayload, medium?.payload)

        val pingPayload = byteArrayOf(9, 8, 7)
        val ping = WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_PING, pingPayload))
        assertEquals(WebSocketCodec.OPCODE_PING, ping?.opcode)
        assertArrayEquals(pingPayload, ping?.payload)

        assertNull(WebSocketCodec.decodeClientFrame(byteArrayOf(0x82.toByte(), 0x80.toByte())))
    }

    @Test
    fun decodes64BitLengthWhenAllowedByLimit() {
        val payload = ByteArray(66_000) { (it % 251).toByte() }
        val raw = maskedFrame(WebSocketCodec.OPCODE_BINARY, payload)
        assertProtocolError(WebSocketCodec.CLOSE_MESSAGE_TOO_BIG) {
            WebSocketCodec.decodeClientFrame(raw)
        }
        val parser = WebSocketFrameParser(maxFramePayloadBytes = 100_000)
        val frames = parser.feed(raw)
        assertEquals(1, frames.size)
        assertArrayEquals(payload, frames[0].payload)
    }

    @Test
    fun parserHandlesIncrementalAndMultipleFrames() {
        val parser = WebSocketFrameParser()
        val first = maskedFrame(WebSocketCodec.OPCODE_BINARY, byteArrayOf(1, 2, 3))
        val second = maskedFrame(WebSocketCodec.OPCODE_PING, byteArrayOf(4, 5))
        val combined = first + second

        assertTrue(parser.feed(combined.copyOfRange(0, 1)).isEmpty())
        assertEquals(1, parser.pendingBytes())
        val out = ArrayList<dev.droidcue.app.web.WebSocketFrame>()
        for (i in 1 until combined.size) {
            out += parser.feed(combined.copyOfRange(i, i + 1))
        }
        assertEquals(2, out.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), out[0].payload)
        assertEquals(WebSocketCodec.OPCODE_PING, out[1].opcode)
        assertArrayEquals(byteArrayOf(4, 5), out[1].payload)
        assertEquals(0, parser.pendingBytes())
    }

    @Test
    fun assemblerReassemblesFragmentedBinaryAndTextAroundControlFrames() {
        val assembler = WebSocketMessageAssembler()
        val first = maskedFrame(WebSocketCodec.OPCODE_BINARY, byteArrayOf(1, 2, 3), fin = false)
        val cont1 = maskedFrame(WebSocketCodec.OPCODE_CONTINUATION, byteArrayOf(4, 5), fin = false)
        val ping = maskedFrame(WebSocketCodec.OPCODE_PING, byteArrayOf(0x42))
        val cont2 = maskedFrame(WebSocketCodec.OPCODE_CONTINUATION, byteArrayOf(6), fin = true)
        assertTrue(assembler.accept(WebSocketCodec.decodeClientFrame(first)!!).isEmpty())
        assertTrue(assembler.accept(WebSocketCodec.decodeClientFrame(cont1)!!).isEmpty())
        val pingMessages = assembler.accept(WebSocketCodec.decodeClientFrame(ping)!!)
        assertEquals(1, pingMessages.size)
        assertTrue(pingMessages[0] is WebSocketMessage.Ping)
        assertArrayEquals(byteArrayOf(0x42), (pingMessages[0] as WebSocketMessage.Ping).payload)
        val done = assembler.accept(WebSocketCodec.decodeClientFrame(cont2)!!)
        assertEquals(1, done.size)
        val binary = done[0] as WebSocketMessage.Binary
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), binary.payload)

        val text1 = maskedFrame(WebSocketCodec.OPCODE_TEXT, "你好".toByteArray(Charsets.UTF_8), fin = false)
        val text2 = maskedFrame(WebSocketCodec.OPCODE_CONTINUATION, "世界".toByteArray(Charsets.UTF_8), fin = true)
        assertTrue(assembler.accept(WebSocketCodec.decodeClientFrame(text1)!!).isEmpty())
        val textMessages = assembler.accept(WebSocketCodec.decodeClientFrame(text2)!!)
        assertEquals(1, textMessages.size)
        assertEquals("你好世界", (textMessages[0] as WebSocketMessage.Text).text)
    }

    @Test
    fun assemblerDecodesCloseAndPong() {
        val assembler = WebSocketMessageAssembler()
        val closePayload = byteArrayOf(0x03, 0xE8.toByte()) + "bye".toByteArray(Charsets.UTF_8)
        val closeMsg = assembler.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_CLOSE, closePayload))!!)
        val close = closeMsg.single() as WebSocketMessage.Close
        assertEquals(1000, close.code)
        assertEquals("bye", close.reason)

        val emptyClose = assembler.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_CLOSE, ByteArray(0)))!!)
        assertNull((emptyClose.single() as WebSocketMessage.Close).code)

        val pong = assembler.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_PONG, byteArrayOf(7)))!!)
        assertArrayEquals(byteArrayOf(7), (pong.single() as WebSocketMessage.Pong).payload)
    }

    @Test
    fun rejectsInvalidFramesWithProtocolCloseCodes() {
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_BINARY, byteArrayOf(1), masked = false))
        }
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_BINARY, byteArrayOf(1)).also { it[0] = (it[0].toInt() or 0x40).toByte() })
        }
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            WebSocketCodec.decodeClientFrame(maskedFrame(0x3, byteArrayOf(1)))
        }
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_PING, byteArrayOf(1), fin = false))
        }
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_PING, ByteArray(126)))
        }
        // Declared 65537-byte payload exceeds the 64 KiB frame cap before any payload bytes arrive.
        val headerOnly = byteArrayOf(
            0x82.toByte(), 0xFF.toByte(),
            0, 0, 0, 0, 0, 1, 0, 1,
            1, 2, 3, 4,
        )
        assertProtocolError(WebSocketCodec.CLOSE_MESSAGE_TOO_BIG) {
            WebSocketCodec.decodeClientFrame(headerOnly)
        }
    }

    @Test
    fun exactly64KiBPayloadIsAccepted() {
        val payload = ByteArray(64 * 1024) { 1 }
        val decoded = WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_BINARY, payload))
        assertEquals(64 * 1024, decoded?.payload?.size)
    }

    @Test
    fun assemblerRejectsProtocolViolations() {
        val assembler = WebSocketMessageAssembler()
        val first = WebSocketCodec.decodeClientFrame(
            maskedFrame(WebSocketCodec.OPCODE_BINARY, byteArrayOf(1, 2), fin = false),
        )!!
        assertTrue(assembler.accept(first).isEmpty())
        // A new data frame while a fragmented message is open is invalid.
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            assembler.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_BINARY, byteArrayOf(1)))!!)
        }

        val fresh = WebSocketMessageAssembler()
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            fresh.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_CONTINUATION, byteArrayOf(1)))!!)
        }
        // Valid continuation completes a fragment; a following continuation with no open fragment is invalid.
        val completed = fresh.accept(
            WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_BINARY, byteArrayOf(1), fin = false))!!,
        )
        assertTrue(completed.isEmpty())
        val done = fresh.accept(
            WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_CONTINUATION, byteArrayOf(2)))!!,
        )
        assertArrayEquals(byteArrayOf(1, 2), (done.single() as WebSocketMessage.Binary).payload)
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            fresh.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_CONTINUATION, byteArrayOf(3)))!!)
        }

        val tiny = WebSocketMessageAssembler(maxMessageBytes = 4)
        assertTrue(tiny.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_BINARY, ByteArray(3), fin = false))!!).isEmpty())
        assertProtocolError(WebSocketCodec.CLOSE_MESSAGE_TOO_BIG) {
            tiny.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_CONTINUATION, ByteArray(2), fin = true))!!)
        }

        val closeAssembler = WebSocketMessageAssembler()
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            closeAssembler.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_CLOSE, byteArrayOf(1)))!!)
        }
        assertProtocolError(WebSocketCodec.CLOSE_PROTOCOL_ERROR) {
            closeAssembler.accept(WebSocketCodec.decodeClientFrame(maskedFrame(WebSocketCodec.OPCODE_CLOSE, byteArrayOf(0x03, 0xED.toByte())))!!)
        }
    }
}
