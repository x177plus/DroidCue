package dev.droidcue.app.web

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

data class WebSocketFrame(
    val fin: Boolean,
    val opcode: Int,
    val payload: ByteArray,
)

data class DecodedWebSocketFrame(
    val frame: WebSocketFrame,
    val consumed: Int,
)

class WebSocketProtocolException(
    val closeCode: Int,
    message: String,
) : Exception(message)

sealed interface WebSocketMessage {
    data class Text(val text: String) : WebSocketMessage
    data class Binary(val payload: ByteArray) : WebSocketMessage
    data class Ping(val payload: ByteArray) : WebSocketMessage
    data class Pong(val payload: ByteArray) : WebSocketMessage
    data class Close(val code: Int?, val reason: String) : WebSocketMessage
}

/** RFC 6455 framing helpers for the server side of `/ws/live`. Pure JVM. */
object WebSocketCodec {
    const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    const val MAX_FRAME_PAYLOAD = 64 * 1024

    const val OPCODE_CONTINUATION = 0x0
    const val OPCODE_TEXT = 0x1
    const val OPCODE_BINARY = 0x2
    const val OPCODE_CLOSE = 0x8
    const val OPCODE_PING = 0x9
    const val OPCODE_PONG = 0xA

    const val CLOSE_NORMAL = 1000
    const val CLOSE_GOING_AWAY = 1001
    const val CLOSE_PROTOCOL_ERROR = 1002
    const val CLOSE_POLICY_VIOLATION = 1008
    const val CLOSE_MESSAGE_TOO_BIG = 1009

    fun acceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((clientKey + GUID).toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun encodeTextFrame(text: String): ByteArray =
        encodeFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))

    fun encodeCloseFrame(code: Int): ByteArray =
        encodeFrame(OPCODE_CLOSE, byteArrayOf((code ushr 8).toByte(), code.toByte()))

    fun encodePong(payload: ByteArray): ByteArray = encodeFrame(OPCODE_PONG, payload)

    /** Builds an unmasked server-to-client frame (FIN=1). */
    fun encodeFrame(opcode: Int, payload: ByteArray): ByteArray {
        val length = payload.size
        val headerSize = when {
            length < 126 -> 2
            length <= 0xFFFF -> 4
            else -> 10
        }
        val out = ByteArray(headerSize + length)
        out[0] = (0x80 or (opcode and 0x0F)).toByte()
        when {
            length < 126 -> out[1] = length.toByte()
            length <= 0xFFFF -> {
                out[1] = 126
                out[2] = (length ushr 8).toByte()
                out[3] = length.toByte()
            }
            else -> {
                out[1] = 127
                val lenLong = length.toLong()
                for (i in 0 until 8) {
                    out[2 + i] = (lenLong ushr (56 - i * 8)).toByte()
                }
            }
        }
        System.arraycopy(payload, 0, out, headerSize, length)
        return out
    }

    /** Parses one complete masked client frame from [bytes] at [offset]; returns null if incomplete. */
    fun decodeClientFrame(bytes: ByteArray, offset: Int = 0): WebSocketFrame? =
        decodeClientFrame(bytes, offset, bytes.size)?.frame

    internal fun decodeClientFrame(
        bytes: ByteArray,
        offset: Int,
        end: Int,
        maxPayloadBytes: Int = MAX_FRAME_PAYLOAD,
    ): DecodedWebSocketFrame? {
        if (offset < 0 || offset > end || end > bytes.size) {
            throw WebSocketProtocolException(CLOSE_PROTOCOL_ERROR, "帧读取范围不合法")
        }
        if (end - offset < 2) return null
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val fin = (b0 and 0x80) != 0
        if ((b0 and 0x70) != 0) {
            throw WebSocketProtocolException(CLOSE_PROTOCOL_ERROR, "不支持保留位")
        }
        val opcode = b0 and 0x0F
        if (opcode != OPCODE_CONTINUATION && opcode != OPCODE_TEXT && opcode != OPCODE_BINARY &&
            opcode != OPCODE_CLOSE && opcode != OPCODE_PING && opcode != OPCODE_PONG
        ) {
            throw WebSocketProtocolException(CLOSE_PROTOCOL_ERROR, "不支持的帧类型")
        }
        if ((b1 and 0x80) == 0) {
            throw WebSocketProtocolException(CLOSE_PROTOCOL_ERROR, "客户端帧必须使用掩码")
        }
        val len7 = b1 and 0x7F
        var pos = offset + 2
        val payloadLength: Long = when (len7) {
            126 -> {
                if (end - pos < 2) return null
                val value = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
                pos += 2
                value.toLong()
            }
            127 -> {
                if (end - pos < 8) return null
                var value = 0L
                for (i in 0 until 8) {
                    value = (value shl 8) or (bytes[pos + i].toLong() and 0xFF)
                }
                if (value < 0) throw WebSocketProtocolException(CLOSE_PROTOCOL_ERROR, "帧长度不合法")
                pos += 8
                value
            }
            else -> len7.toLong()
        }
        if (opcode >= 0x8) {
            if (!fin) throw WebSocketProtocolException(CLOSE_PROTOCOL_ERROR, "控制帧不能分片")
            if (payloadLength > 125L) throw WebSocketProtocolException(CLOSE_PROTOCOL_ERROR, "控制帧过长")
        }
        if (payloadLength > maxPayloadBytes.toLong()) {
            throw WebSocketProtocolException(CLOSE_MESSAGE_TOO_BIG, "帧超过 ${maxPayloadBytes / 1024} KB 上限")
        }
        if (end - pos < 4) return null
        val mask = ByteArray(4) { bytes[pos + it] }
        pos += 4
        val length = payloadLength.toInt()
        if (end - pos < length) return null
        val payload = ByteArray(length)
        for (i in 0 until length) {
            payload[i] = (bytes[pos + i].toInt() xor (mask[i and 3].toInt() and 0xFF)).toByte()
        }
        return DecodedWebSocketFrame(WebSocketFrame(fin, opcode, payload), (pos + length) - offset)
    }
}

/** Incrementally extracts complete client frames from arbitrary read chunks. */
class WebSocketFrameParser(
    private val maxFramePayloadBytes: Int = WebSocketCodec.MAX_FRAME_PAYLOAD,
) {
    private var buffer = ByteArray(8 * 1024)
    private var size = 0

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): List<WebSocketFrame> {
        if (length == 0) return emptyList()
        require(offset >= 0 && length > 0 && offset + length <= data.size) { "读取范围不合法" }
        ensureCapacity(size + length)
        System.arraycopy(data, offset, buffer, size, length)
        size += length
        val frames = ArrayList<WebSocketFrame>(2)
        var pos = 0
        while (pos < size) {
            val decoded = WebSocketCodec.decodeClientFrame(buffer, pos, size, maxFramePayloadBytes) ?: break
            frames += decoded.frame
            pos += decoded.consumed
        }
        if (pos > 0) {
            val remain = size - pos
            if (remain > 0) System.arraycopy(buffer, pos, buffer, 0, remain)
            size = remain
        }
        return frames
    }

    fun pendingBytes(): Int = size

    private fun ensureCapacity(required: Int) {
        if (required <= buffer.size) return
        var next = buffer.size
        while (next < required) next *= 2
        buffer = buffer.copyOf(next)
    }
}

/** Reassembles fragmented data frames and decodes control frames (RFC 6455 section 5.5). */
class WebSocketMessageAssembler(
    private val maxMessageBytes: Int = WebSocketCodec.MAX_FRAME_PAYLOAD,
) {
    private var fragmentOpcode = -1
    private var fragmentBuffer: ByteArrayOutputStream? = null

    fun accept(frame: WebSocketFrame): List<WebSocketMessage> {
        val opcode = frame.opcode
        if (opcode == WebSocketCodec.OPCODE_CLOSE || opcode == WebSocketCodec.OPCODE_PING || opcode == WebSocketCodec.OPCODE_PONG) {
            if (!frame.fin) throw WebSocketProtocolException(WebSocketCodec.CLOSE_PROTOCOL_ERROR, "控制帧不能分片")
            if (frame.payload.size > 125) throw WebSocketProtocolException(WebSocketCodec.CLOSE_PROTOCOL_ERROR, "控制帧过长")
            return listOf(
                when (opcode) {
                    WebSocketCodec.OPCODE_CLOSE -> decodeClose(frame.payload)
                    WebSocketCodec.OPCODE_PING -> WebSocketMessage.Ping(frame.payload)
                    else -> WebSocketMessage.Pong(frame.payload)
                },
            )
        }
        if (opcode == WebSocketCodec.OPCODE_CONTINUATION) {
            val currentOpcode = fragmentOpcode
            if (currentOpcode == -1) {
                throw WebSocketProtocolException(WebSocketCodec.CLOSE_PROTOCOL_ERROR, "没有待续接的分片消息")
            }
            val buffer = fragmentBuffer ?: ByteArrayOutputStream()
            appendFragment(buffer, frame.payload)
            if (!frame.fin) {
                fragmentBuffer = buffer
                return emptyList()
            }
            fragmentOpcode = -1
            fragmentBuffer = null
            return listOf(buildDataMessage(currentOpcode, buffer.toByteArray()))
        }
        if (opcode != WebSocketCodec.OPCODE_TEXT && opcode != WebSocketCodec.OPCODE_BINARY) {
            throw WebSocketProtocolException(WebSocketCodec.CLOSE_PROTOCOL_ERROR, "不支持的帧类型")
        }
        if (fragmentOpcode != -1) {
            throw WebSocketProtocolException(WebSocketCodec.CLOSE_PROTOCOL_ERROR, "上一条分片消息尚未结束")
        }
        if (frame.fin) {
            if (frame.payload.size > maxMessageBytes) {
                throw WebSocketProtocolException(WebSocketCodec.CLOSE_MESSAGE_TOO_BIG, "消息超过上限")
            }
            return listOf(buildDataMessage(opcode, frame.payload))
        }
        val buffer = ByteArrayOutputStream()
        appendFragment(buffer, frame.payload)
        fragmentOpcode = opcode
        fragmentBuffer = buffer
        return emptyList()
    }

    fun reset() {
        fragmentOpcode = -1
        fragmentBuffer = null
    }

    private fun appendFragment(buffer: ByteArrayOutputStream, payload: ByteArray) {
        if (buffer.size().toLong() + payload.size > maxMessageBytes) {
            reset()
            throw WebSocketProtocolException(WebSocketCodec.CLOSE_MESSAGE_TOO_BIG, "消息超过上限")
        }
        buffer.write(payload)
    }

    private fun buildDataMessage(opcode: Int, payload: ByteArray): WebSocketMessage =
        if (opcode == WebSocketCodec.OPCODE_TEXT) {
            WebSocketMessage.Text(String(payload, Charsets.UTF_8))
        } else {
            WebSocketMessage.Binary(payload)
        }

    private fun decodeClose(payload: ByteArray): WebSocketMessage.Close {
        if (payload.isEmpty()) return WebSocketMessage.Close(null, "")
        if (payload.size == 1) {
            throw WebSocketProtocolException(WebSocketCodec.CLOSE_PROTOCOL_ERROR, "关闭帧不完整")
        }
        val code = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        if (!isValidCloseCode(code)) {
            throw WebSocketProtocolException(WebSocketCodec.CLOSE_PROTOCOL_ERROR, "关闭码不合法")
        }
        val reason = if (payload.size > 2) String(payload, 2, payload.size - 2, Charsets.UTF_8) else ""
        return WebSocketMessage.Close(code, reason)
    }

    private fun isValidCloseCode(code: Int): Boolean {
        if (code in 3000..4999) return true
        if (code !in 1000..1014) return false
        return code != 1004 && code != 1005 && code != 1006
    }
}
