package io.github.loic_fejoz.dtn_android_messenger

import io.github.loic_fejoz.dtn_android_messenger.protocol.AtlasProtocol
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AtlasProtocolTest {
    @Test
    fun testCborRequestRoundtripAllKinds() {
        val kinds = AtlasProtocol.AtlasQueryKind.values()
        for (kind in kinds) {
            val req =
                AtlasProtocol.AtlasRequest(
                    kind = kind,
                    maxAgeSec = if (kind == AtlasProtocol.AtlasQueryKind.HEARD) 3600L else null,
                    filter = if (kind == AtlasProtocol.AtlasQueryKind.FIND) "f4jxq" else null,
                    limit = 25,
                )
            val wire = AtlasProtocol.encodeCborRequest(req)
            assertEquals(AtlasProtocol.AtlasWireFormat.CBOR, AtlasProtocol.detectWireFormat(wire))
            assertFalse(AtlasProtocol.isAtlasReplyPayload(wire))
            assertEquals(req, AtlasProtocol.decodeCborRequest(wire))
        }
    }

    @Test
    fun testTextRequestParsingAndAliases() {
        assertEquals(AtlasProtocol.AtlasQueryKind.SUMMARY, AtlasProtocol.parseTextRequest("").kind)
        assertEquals(AtlasProtocol.AtlasQueryKind.SUMMARY, AtlasProtocol.parseTextRequest("info").kind)
        assertEquals(AtlasProtocol.AtlasQueryKind.ALIASES, AtlasProtocol.parseTextRequest("alias").kind)
        assertEquals(AtlasProtocol.AtlasQueryKind.CONTACTS, AtlasProtocol.parseTextRequest("peers").kind)
        assertEquals(AtlasProtocol.AtlasQueryKind.GROUPS, AtlasProtocol.parseTextRequest("ansrvr").kind)
        assertEquals(AtlasProtocol.AtlasQueryKind.HELP, AtlasProtocol.parseTextRequest("?").kind)

        val heard = AtlasProtocol.parseTextRequest("HEARD 2h")
        assertEquals(AtlasProtocol.AtlasQueryKind.HEARD, heard.kind)
        assertEquals(7200L, heard.maxAgeSec)

        val find = AtlasProtocol.parseTextRequest("find F4JXQ-9")
        assertEquals(AtlasProtocol.AtlasQueryKind.FIND, find.kind)
        assertEquals("F4JXQ-9", find.filter)

        assertThrows(IllegalArgumentException::class.java) { AtlasProtocol.parseTextRequest("FIND   ") }
        assertThrows(IllegalArgumentException::class.java) { AtlasProtocol.parseTextRequest("HEARD bad") }
        assertThrows(IllegalArgumentException::class.java) { AtlasProtocol.parseTextRequest("BOGUS") }
    }

    @Test
    fun testCborResponseRoundtripAndBoundedTruncation() {
        val heard =
            (1..20).map { i ->
                AtlasProtocol.HeardObservation(
                    callsign = "F4JXQ-$i",
                    nodeId = "dtn://f4jxq-$i/",
                    claName = "Bluetooth",
                    claType = "bluetooth_cscl",
                    source = AtlasProtocol.HeardSource.SESSION,
                    verified = true,
                    firstSeenMs = 1_700_000_000_000L,
                    lastSeenMs = 1_700_000_000_000L + i,
                    heardCount = i.toLong(),
                    snrDb = 12.5f,
                    freqHz = 14_100_000L,
                    bwHz = 2400,
                    grid = "JN18EU",
                )
            }
        val snap =
            AtlasProtocol.AtlasSnapshot(
                version = 1,
                nodeEid = "dtn://node-a/",
                callsign = "F4JXQ",
                generatedAtMs = 1_700_000_050_000L,
                isDigipeater = true,
                grid = "JN18EU",
                aliases =
                    AtlasProtocol.AtlasAliasSection(
                        supportedAliases = listOf("WIDE", "BT"),
                        trappedAliases = listOf("WIDE3"),
                        claAliases = listOf(AtlasProtocol.AtlasClaAlias("bt0", "bluetooth_cscl", listOf("BT"))),
                    ),
                heard = heard,
                contacts = listOf(AtlasProtocol.AtlasContact("AA:BB:CC:DD:EE:FF", "dtn://peer/", "bt0", AtlasProtocol.AtlasContactSchedule.PERMANENT, null, "active")),
                groups = listOf(AtlasProtocol.AtlasGroupSummary("CQ", 3)),
                routes = listOf(AtlasProtocol.AtlasRouteSummary("dtn://**", "dtn://gw/", "via", "tcpclv4")),
                truncated = false,
            )

        val fullCbor = AtlasProtocol.encodeCborResponseBounded(snap, 65_536)
        assertTrue(AtlasProtocol.isAtlasReplyPayload(fullCbor))
        val decoded = AtlasProtocol.decodeCborResponse(fullCbor)
        assertEquals("dtn://node-a/", decoded.nodeEid)
        assertEquals(20, decoded.heard.size)
        assertEquals(1, decoded.routes.size)
        assertFalse(decoded.truncated)

        // Tight budget forces progressive trimming and sets truncated=true
        val boundedCbor = AtlasProtocol.encodeCborResponseBounded(snap, 350)
        assertTrue(boundedCbor.size <= 350)
        val trimmed = AtlasProtocol.decodeCborResponse(boundedCbor)
        assertTrue(trimmed.truncated)
        assertTrue(trimmed.routes.isEmpty())
        assertTrue(trimmed.heard.size < 20)
    }

    @Test
    fun testTextResponseFormattingTruncationAndReplyDetection() {
        val snap =
            AtlasProtocol.AtlasSnapshot(
                nodeEid = "dtn://node-a/",
                callsign = "F4JXQ",
                generatedAtMs = 1_700_000_050_000L,
                isDigipeater = true,
                grid = "JN18EU",
                heard =
                    (1..10).map { i ->
                        AtlasProtocol.HeardObservation(
                            callsign = "STA$i",
                            nodeId = "dtn://sta$i/",
                            claName = "bt",
                            claType = "bluetooth_cscl",
                            source = AtlasProtocol.HeardSource.SESSION,
                            verified = true,
                            firstSeenMs = 1_700_000_000_000L,
                            lastSeenMs = 1_700_000_000_000L,
                            heardCount = 1L,
                        )
                    },
            )
        val fullText = AtlasProtocol.formatTextResponse(snap, AtlasProtocol.AtlasQueryKind.HEARD, 4096)
        assertTrue(fullText.startsWith("ATLAS v1 dtn://node-a/ F4JXQ DIGI=1 GRID=JN18EU"))
        assertTrue(AtlasProtocol.isAtlasReplyPayload(fullText.toByteArray(Charsets.UTF_8)))
        assertTrue(AtlasProtocol.isAtlasReplyPayload("ERR invalid".toByteArray(Charsets.UTF_8)))
        assertFalse(AtlasProtocol.isAtlasReplyPayload("HEARD 1h".toByteArray(Charsets.UTF_8)))

        val truncated = AtlasProtocol.formatTextResponse(snap, AtlasProtocol.AtlasQueryKind.HEARD, 140)
        assertTrue(truncated.toByteArray(Charsets.UTF_8).size <= 140)
        assertTrue(truncated.endsWith("\n[TRUNCATED]"))
        assertNull(AtlasProtocol.parseDurationSecs("invalid"))
    }
}
