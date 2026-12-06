package io.github.loic_fejoz.dtn_android_messenger

import io.github.loic_fejoz.dtn_android_messenger.cla.CsclCodec
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CsclCodecTest {
    @Test
    fun testCrc16CcittFalseCheckValue() {
        assertEquals(0x29B1, CsclCodec.crc16CcittFalse("123456789".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun testCobsRoundtripEdgeCases() {
        val cases =
            listOf(
                byteArrayOf(),
                byteArrayOf(0x00),
                byteArrayOf(0x00, 0x00, 0x00),
                byteArrayOf(0x11, 0x22, 0x00, 0x33),
                ByteArray(253) { 0xAA.toByte() },
                ByteArray(254) { 0xAA.toByte() },
                ByteArray(255) { 0xAA.toByte() },
                ByteArray(254) { 0xAA.toByte() } + byteArrayOf(0x00) + ByteArray(254) { 0xBB.toByte() },
            )

        for (input in cases) {
            val enc = CsclCodec.cobsEncode(input)
            assertFalse(enc.any { it == 0.toByte() }, "COBS output must contain no 0x00")
            val dec = CsclCodec.cobsDecode(enc)
            assertArrayEquals(input, dec)
        }

        val emptyErr =
            assertThrows(CsclCodec.CobsDecodeException::class.java) {
                CsclCodec.cobsDecode(byteArrayOf())
            }
        assertEquals(CsclCodec.CobsError.EMPTY_INPUT, emptyErr.error)

        val zeroErr =
            assertThrows(CsclCodec.CobsDecodeException::class.java) {
                CsclCodec.cobsDecode(byteArrayOf(0x00))
            }
        assertEquals(CsclCodec.CobsError.UNEXPECTED_ZERO, zeroErr.error)

        val truncErr =
            assertThrows(CsclCodec.CobsDecodeException::class.java) {
                CsclCodec.cobsDecode(byteArrayOf(0x05, 0x01))
            }
        assertEquals(CsclCodec.CobsError.TRUNCATED, truncErr.error)
    }

    @Test
    fun testAllSixFrameTypesRoundtrip() {
        val frames =
            listOf(
                CsclCodec.CsclFrame.Data(
                    ackReq = false,
                    seq = 0,
                    payload = byteArrayOf(0x00, 0x01, 0x02, 0x00) + "hello".toByteArray(),
                ),
                CsclCodec.CsclFrame.Data(
                    ackReq = true,
                    seq = 127,
                    payload = ByteArray(2048) { 0x55 },
                ),
                CsclCodec.CsclFrame.Ping(nonce = 0xBEEF),
                CsclCodec.CsclFrame.Pong(nonce = 0xCAFE),
                CsclCodec.CsclFrame.Backpressure(pauseMs = 5000),
                CsclCodec.CsclFrame.Backpressure(pauseMs = 0),
                CsclCodec.CsclFrame.Ack(seq = 42),
                CsclCodec.CsclFrame.Hello(
                    version = CsclCodec.CSCL_VERSION,
                    replyReq = true,
                    localMru = 2048,
                    nodeEid = "dtn://f4jxq/",
                ),
                CsclCodec.CsclFrame.Hello(
                    version = CsclCodec.CSCL_VERSION,
                    replyReq = false,
                    localMru = 0,
                    nodeEid = null,
                ),
            )

        val decoder = CsclCodec.CsclStreamDecoder(2048)
        for (frame in frames) {
            val wire = CsclCodec.encodeFrame(frame)
            assertEquals(0.toByte(), wire.last())
            assertFalse(wire.copyOfRange(0, wire.size - 1).any { it == 0.toByte() })
            val decoded = decoder.pushBytes(wire)
            assertEquals(listOf(frame), decoded)
        }
        assertEquals(CsclCodec.CsclDecoderStats(), decoder.stats)
    }

    @Test
    fun testStreamResyncAndValidation() {
        val decoder = CsclCodec.CsclStreamDecoder(64)

        // Leading and consecutive 0x00 delimiters are silently ignored.
        assertTrue(decoder.pushBytes(byteArrayOf(0x00, 0x00, 0x00)).isEmpty())
        assertEquals(CsclCodec.CsclDecoderStats(), decoder.stats)

        // Valid envelope with unknown frame type 0x7F -> silently discarded
        val unknown = CsclCodec.encodeRawEnvelope(0x7F, byteArrayOf(1, 2, 3, 4))
        assertTrue(decoder.pushBytes(unknown).isEmpty())
        assertEquals(1L, decoder.stats.unknownFrames)

        // Valid envelope with FRAME_ACK bit 7 set -> malformedFrames == 1
        val badAck = CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_ACK, byteArrayOf(0x85.toByte()))
        assertTrue(decoder.pushBytes(badAck).isEmpty())
        assertEquals(1L, decoder.stats.malformedFrames)

        // Valid envelope with FRAME_HELLO bad version -> malformedFrames == 2
        val badHello = CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_HELLO, byteArrayOf(0x02, 0x00, 0x00, 0x08, 0x00))
        assertTrue(decoder.pushBytes(badHello).isEmpty())
        assertEquals(2L, decoder.stats.malformedFrames)

        // Overrun followed by 0x00 delimiter and a valid PING -> resynchronizes cleanly
        val big = ByteArray(500) { 0x42 }
        assertTrue(decoder.pushBytes(big).isEmpty())
        assertEquals(1L, decoder.stats.overruns)
        assertTrue(decoder.pushBytes(byteArrayOf(0x00)).isEmpty())

        val ping = CsclCodec.encodeFrame(CsclCodec.CsclFrame.Ping(0x1234))
        assertEquals(listOf(CsclCodec.CsclFrame.Ping(0x1234)), decoder.pushBytes(ping))
    }

    @Test
    fun testSmallMruStillDecodesMaxSizeHello() {
        val decoder = CsclCodec.CsclStreamDecoder(64)
        val maxEid = "dtn://" + "a".repeat(248) + "/"
        assertEquals(255, maxEid.length)

        val hello =
            CsclCodec.CsclFrame.Hello(
                version = CsclCodec.CSCL_VERSION,
                replyReq = true,
                localMru = 64,
                nodeEid = maxEid,
            )
        val wire = CsclCodec.encodeFrame(hello)
        assertEquals(listOf(hello), decoder.pushBytes(wire))
        assertEquals(CsclCodec.CsclDecoderStats(), decoder.stats)
    }

    @Test
    fun testStrictFrameLengthAndHelloEidValidation() {
        val decoder = CsclCodec.CsclStreamDecoder(32)

        val invalidEnvelopes =
            listOf(
                // FRAME_DATA: 0-byte payload or > local_mru (33 bytes)
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_DATA, byteArrayOf(0x00)),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_DATA, byteArrayOf(0x00) + ByteArray(33) { 0x41 }),
                // FRAME_PING / PONG / BACKPRESSURE: body != 2 octets
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_PING, byteArrayOf()),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_PING, byteArrayOf(0x01)),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_PING, byteArrayOf(0x01, 0x02, 0x03)),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_PONG, byteArrayOf(0x01)),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_BACKPRESSURE, byteArrayOf(0x01, 0x02, 0x03)),
                // FRAME_ACK: body != 1 octet or bit 7 set
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_ACK, byteArrayOf()),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_ACK, byteArrayOf(0x01, 0x02)),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_ACK, byteArrayOf(0x80.toByte())),
                // FRAME_HELLO: truncated, wrong version, mismatched eid_len, invalid UTF-8, invalid EID
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_HELLO, byteArrayOf(0x01, 0x00, 0x00, 0x08)),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_HELLO, byteArrayOf(0x02, 0x00, 0x00, 0x08, 0x00)),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_HELLO, byteArrayOf(0x01, 0x00, 0x05, 0x08, 0x00, 'a'.code.toByte())),
                CsclCodec.encodeRawEnvelope(CsclCodec.FRAME_TYPE_HELLO, byteArrayOf(0x01, 0x00, 0x02, 0x08, 0x00, 0xFF.toByte(), 0xFE.toByte())),
                CsclCodec.encodeRawEnvelope(
                    CsclCodec.FRAME_TYPE_HELLO,
                    byteArrayOf(0x01, 0x00, 15, 0x08, 0x00) + "not-a-valid-eid".toByteArray(),
                ),
            )

        for (wire in invalidEnvelopes) {
            assertTrue(decoder.pushBytes(wire).isEmpty(), "invalid envelope should be discarded")
        }
        assertEquals(invalidEnvelopes.size.toLong(), decoder.stats.malformedFrames)
    }
}
