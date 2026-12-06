package io.github.loic_fejoz.dtn_android_messenger.cla

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * CSCL (`draft-f4jxq-dtn-cscl-02`) wire framing, COBS codec, and CRC-16/CCITT-FALSE.
 * Ported from `dtnpm-cla-mercury-arq/src/cscl.rs`.
 */
object CsclCodec {
    const val CSCL_VERSION = 0x01
    const val DEFAULT_BT_CSCL_MRU = 16384
    const val MAX_CSCL_HELLO_UNENCODED = 1 + 5 + 255 + 2 // 263 octets

    const val FRAME_TYPE_RESERVED = 0x00
    const val FRAME_TYPE_DATA = 0x01
    const val FRAME_TYPE_PING = 0x02
    const val FRAME_TYPE_PONG = 0x03
    const val FRAME_TYPE_BACKPRESSURE = 0x04
    const val FRAME_TYPE_ACK = 0x05
    const val FRAME_TYPE_HELLO = 0x06

    enum class CobsError {
        EMPTY_INPUT,
        UNEXPECTED_ZERO,
        TRUNCATED,
    }

    class CobsDecodeException(val error: CobsError) : IllegalArgumentException("COBS decode error: $error")

    sealed class CsclFrame {
        data class Data(
            val ackReq: Boolean,
            val seq: Int,
            val payload: ByteArray,
        ) : CsclFrame() {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (javaClass != other?.javaClass) return false
                other as Data
                return ackReq == other.ackReq && seq == other.seq && payload.contentEquals(other.payload)
            }

            override fun hashCode(): Int {
                var result = ackReq.hashCode()
                result = 31 * result + seq
                result = 31 * result + payload.contentHashCode()
                return result
            }
        }

        data class Ping(val nonce: Int) : CsclFrame()

        data class Pong(val nonce: Int) : CsclFrame()

        data class Backpressure(val pauseMs: Int) : CsclFrame()

        data class Ack(val seq: Int) : CsclFrame()

        data class Hello(
            val version: Int = CSCL_VERSION,
            val replyReq: Boolean,
            val localMru: Int,
            val nodeEid: String?,
        ) : CsclFrame()
    }

    data class CsclDecoderStats(
        var crcErrors: Long = 0,
        var decodeErrors: Long = 0,
        var overruns: Long = 0,
        var unknownFrames: Long = 0,
        var malformedFrames: Long = 0,
    )

    /**
     * Computes CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF, no reflection, xorout 0x0000).
     * Check value for `"123456789"` is `0x29B1`.
     */
    fun crc16CcittFalse(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 8)
            for (bit in 0 until 8) {
                crc =
                    if ((crc and 0x8000) != 0) {
                        ((crc shl 1) xor 0x1021) and 0xFFFF
                    } else {
                        (crc shl 1) and 0xFFFF
                    }
            }
        }
        return crc and 0xFFFF
    }

    fun maxCobsWireLen(unencodedLen: Int): Int =
        if (unencodedLen == 0) {
            2
        } else {
            unencodedLen + ((unencodedLen + 253) / 254) + 1
        }

    fun cobsEncode(input: ByteArray): ByteArray {
        val out = ByteArray(input.size + (input.size / 254) + 2)
        var codeIdx = 0
        var outIdx = 1
        var code = 1

        for (b in input) {
            if (b == 0.toByte()) {
                out[codeIdx] = code.toByte()
                codeIdx = outIdx++
                code = 1
            } else {
                out[outIdx++] = b
                code++
                if (code == 0xFF) {
                    out[codeIdx] = code.toByte()
                    codeIdx = outIdx++
                    code = 1
                }
            }
        }
        out[codeIdx] = code.toByte()
        return out.copyOf(outIdx)
    }

    fun cobsDecode(input: ByteArray): ByteArray {
        if (input.isEmpty()) throw CobsDecodeException(CobsError.EMPTY_INPUT)
        val out = ByteArrayOutputStream(input.size)
        var idx = 0
        while (idx < input.size) {
            val code = input[idx].toInt() and 0xFF
            if (code == 0) throw CobsDecodeException(CobsError.UNEXPECTED_ZERO)
            idx++
            val dataLen = code - 1
            if (idx + dataLen > input.size) throw CobsDecodeException(CobsError.TRUNCATED)
            out.write(input, idx, dataLen)
            idx += dataLen
            if (code < 0xFF && idx < input.size) {
                out.write(0)
            }
        }
        return out.toByteArray()
    }

    fun encodeRawEnvelope(
        typeByte: Int,
        body: ByteArray,
    ): ByteArray {
        val unencoded = ByteArray(1 + body.size + 2)
        unencoded[0] = (typeByte and 0xFF).toByte()
        System.arraycopy(body, 0, unencoded, 1, body.size)
        val crc = crc16CcittFalse(unencoded.copyOfRange(0, 1 + body.size))
        unencoded[1 + body.size] = ((crc ushr 8) and 0xFF).toByte()
        unencoded[2 + body.size] = (crc and 0xFF).toByte()

        val encoded = cobsEncode(unencoded)
        val wire = ByteArray(encoded.size + 1)
        System.arraycopy(encoded, 0, wire, 0, encoded.size)
        wire[encoded.size] = 0x00
        return wire
    }

    fun encodeFrame(frame: CsclFrame): ByteArray =
        when (frame) {
            is CsclFrame.Data -> {
                val flagsSeq = if (frame.ackReq) (0x80 or (frame.seq and 0x7F)) else 0x00
                val body = ByteArray(1 + frame.payload.size)
                body[0] = flagsSeq.toByte()
                System.arraycopy(frame.payload, 0, body, 1, frame.payload.size)
                encodeRawEnvelope(FRAME_TYPE_DATA, body)
            }
            is CsclFrame.Ping ->
                encodeRawEnvelope(
                    FRAME_TYPE_PING,
                    byteArrayOf(((frame.nonce ushr 8) and 0xFF).toByte(), (frame.nonce and 0xFF).toByte()),
                )
            is CsclFrame.Pong ->
                encodeRawEnvelope(
                    FRAME_TYPE_PONG,
                    byteArrayOf(((frame.nonce ushr 8) and 0xFF).toByte(), (frame.nonce and 0xFF).toByte()),
                )
            is CsclFrame.Backpressure ->
                encodeRawEnvelope(
                    FRAME_TYPE_BACKPRESSURE,
                    byteArrayOf(((frame.pauseMs ushr 8) and 0xFF).toByte(), (frame.pauseMs and 0xFF).toByte()),
                )
            is CsclFrame.Ack ->
                encodeRawEnvelope(FRAME_TYPE_ACK, byteArrayOf((frame.seq and 0x7F).toByte()))
            is CsclFrame.Hello -> {
                val rawEid = frame.nodeEid?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
                val eidLen = minOf(rawEid.size, 255)
                val body = ByteArray(5 + eidLen)
                body[0] = (frame.version and 0xFF).toByte()
                body[1] = if (frame.replyReq) 0x80.toByte() else 0x00
                body[2] = (eidLen and 0xFF).toByte()
                body[3] = ((frame.localMru ushr 8) and 0xFF).toByte()
                body[4] = (frame.localMru and 0xFF).toByte()
                if (eidLen > 0) {
                    System.arraycopy(rawEid, 0, body, 5, eidLen)
                }
                encodeRawEnvelope(FRAME_TYPE_HELLO, body)
            }
        }

    internal fun isValidBpv7NodeEid(eid: String): Boolean {
        val trimmed = eid.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 }) return false
        if (trimmed.startsWith("dtn://")) {
            val node = trimmed.removePrefix("dtn://").substringBefore('/')
            return node.isNotEmpty()
        }
        if (trimmed.startsWith("ipn:")) {
            val parts = trimmed.removePrefix("ipn:").split('.')
            if (parts.size !in 2..3) return false
            return parts.all { p -> p.isNotEmpty() && p.toLongOrNull()?.let { it >= 0L } == true }
        }
        return false
    }

    class CsclStreamDecoder(localMru: Int = DEFAULT_BT_CSCL_MRU) {
        val maxPayloadLen: Int = if (localMru <= 0) DEFAULT_BT_CSCL_MRU else localMru
        private val maxUnencoded: Int = maxOf(maxPayloadLen + 4, MAX_CSCL_HELLO_UNENCODED)
        private val maxEncodedBody: Int = maxCobsWireLen(maxUnencoded) - 1
        private val buf = ByteArrayOutputStream(minOf(maxEncodedBody, 4096))
        private var overflowed = false
        val stats = CsclDecoderStats()

        fun reset() {
            buf.reset()
            overflowed = false
        }

        fun pushBytes(
            chunk: ByteArray,
            offset: Int = 0,
            length: Int = chunk.size,
        ): List<CsclFrame> {
            val frames = mutableListOf<CsclFrame>()
            for (i in offset until (offset + length)) {
                val byte = chunk[i]
                if (byte == 0.toByte()) {
                    if (overflowed) {
                        overflowed = false
                        buf.reset()
                        continue
                    }
                    if (buf.size() == 0) {
                        // Empty frame (0x00 following 0x00): silently discard (Section 3.2).
                        continue
                    }
                    decodeCurrentBuf()?.let { frames.add(it) }
                    buf.reset()
                } else if (overflowed) {
                    continue
                } else if (buf.size() >= maxEncodedBody) {
                    overflowed = true
                    buf.reset()
                    stats.overruns++
                } else {
                    buf.write(byte.toInt() and 0xFF)
                }
            }
            return frames
        }

        private fun decodeCurrentBuf(): CsclFrame? {
            val decoded =
                try {
                    cobsDecode(buf.toByteArray())
                } catch (_: CobsDecodeException) {
                    stats.decodeErrors++
                    return null
                }

            if (decoded.size < 3) {
                stats.decodeErrors++
                return null
            }

            val crcOffset = decoded.size - 2
            val rxCrc = ((decoded[crcOffset].toInt() and 0xFF) shl 8) or (decoded[crcOffset + 1].toInt() and 0xFF)
            val frameBytes = decoded.copyOfRange(0, crcOffset)
            val calcCrc = crc16CcittFalse(frameBytes)
            if (rxCrc != calcCrc) {
                stats.crcErrors++
                return null
            }

            val frameType = frameBytes[0].toInt() and 0xFF
            val body = frameBytes.copyOfRange(1, frameBytes.size)
            return parseFrame(frameType, body)
        }

        private fun parseFrame(
            frameType: Int,
            body: ByteArray,
        ): CsclFrame? {
            return when (frameType) {
                FRAME_TYPE_RESERVED -> {
                    stats.malformedFrames++
                    null
                }
                FRAME_TYPE_DATA -> {
                    if (body.isEmpty()) {
                        stats.malformedFrames++
                        null
                    } else {
                        val flagsSeq = body[0].toInt() and 0xFF
                        val payload = body.copyOfRange(1, body.size)
                        if (payload.isEmpty() || payload.size > maxPayloadLen) {
                            stats.malformedFrames++
                            null
                        } else {
                            val ackReq = (flagsSeq and 0x80) != 0
                            val seq = if (ackReq) (flagsSeq and 0x7F) else 0
                            CsclFrame.Data(ackReq = ackReq, seq = seq, payload = payload)
                        }
                    }
                }
                FRAME_TYPE_PING -> {
                    if (body.size != 2) {
                        stats.malformedFrames++
                        null
                    } else {
                        CsclFrame.Ping(((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF))
                    }
                }
                FRAME_TYPE_PONG -> {
                    if (body.size != 2) {
                        stats.malformedFrames++
                        null
                    } else {
                        CsclFrame.Pong(((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF))
                    }
                }
                FRAME_TYPE_BACKPRESSURE -> {
                    if (body.size != 2) {
                        stats.malformedFrames++
                        null
                    } else {
                        CsclFrame.Backpressure(((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF))
                    }
                }
                FRAME_TYPE_ACK -> {
                    if (body.size != 1 || (body[0].toInt() and 0x80) != 0) {
                        stats.malformedFrames++
                        null
                    } else {
                        CsclFrame.Ack(body[0].toInt() and 0x7F)
                    }
                }
                FRAME_TYPE_HELLO -> {
                    if (body.size < 5) {
                        stats.malformedFrames++
                        null
                    } else {
                        val version = body[0].toInt() and 0xFF
                        val flags = body[1].toInt() and 0xFF
                        val eidLen = body[2].toInt() and 0xFF
                        val mru = ((body[3].toInt() and 0xFF) shl 8) or (body[4].toInt() and 0xFF)
                        if (version != CSCL_VERSION || body.size != 5 + eidLen) {
                            stats.malformedFrames++
                            null
                        } else {
                            val nodeEid =
                                if (eidLen == 0) {
                                    null
                                } else {
                                    val eidStr = decodeStrictUtf8(body, 5, eidLen)
                                    if (eidStr == null || !isValidBpv7NodeEid(eidStr)) {
                                        stats.malformedFrames++
                                        return null
                                    }
                                    eidStr
                                }
                            CsclFrame.Hello(
                                version = version,
                                replyReq = (flags and 0x80) != 0,
                                localMru = mru,
                                nodeEid = nodeEid,
                            )
                        }
                    }
                }
                else -> {
                    // Unknown frame types with valid CRC-16 MUST be silently discarded (Section 5.6).
                    stats.unknownFrames++
                    null
                }
            }
        }

        private fun decodeStrictUtf8(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ): String? =
            try {
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, length))
                    .toString()
            } catch (_: Exception) {
                null
            }
    }
}
