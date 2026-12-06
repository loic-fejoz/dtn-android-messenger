package io.github.loic_fejoz.dtn_android_messenger

import com.upokecenter.cbor.CBORObject
import io.github.loic_fejoz.dtn_android_messenger.protocol.BibBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bpv7Parser
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bundle
import io.github.loic_fejoz.dtn_android_messenger.protocol.Eid
import io.github.loic_fejoz.dtn_android_messenger.protocol.HopCountBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingData
import io.github.loic_fejoz.dtn_android_messenger.protocol.PathElement
import io.github.loic_fejoz.dtn_android_messenger.protocol.PayloadBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.PreviousNodeBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.PrimaryBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.RawCanonicalBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.ReplicationControl
import io.github.loic_fejoz.dtn_android_messenger.protocol.ScopedAlias
import io.github.loic_fejoz.dtn_android_messenger.protocol.SprayPermitBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.StrictTarget
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrajectoryControl
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebData
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebHopEntry
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MeshBlocksTest {
    @Test
    fun testSprayPermitRoundtrip() {
        val encoded = MeshBlocks.encodeSprayPermit(8)
        assertEquals(8, MeshBlocks.decodeSprayPermit(encoded))
    }

    @Test
    fun testParseAndFormatAprsPath() {
        val elems = MeshBlocks.parseAprsPath("WIDE1-1, QO100-1-1, F4JXQ-9, dtn://relay1/, ipn:42.0")
        assertEquals(5, elems.size)
        assertEquals(PathElement.Alias(ScopedAlias("WIDE", 1, 1, false, null)), elems[0])
        assertEquals(PathElement.Alias(ScopedAlias("QO100", 1, 1, false, null)), elems[1])
        assertEquals(PathElement.Strict(StrictTarget("F4JXQ-9", false)), elems[2])
        assertEquals(PathElement.Strict(StrictTarget("dtn://relay1/", false)), elems[3])
        assertEquals(PathElement.Strict(StrictTarget("ipn:42.0", false)), elems[4])

        assertEquals("WIDE1-1,QO100-1-1,F4JXQ-9,dtn://relay1/,ipn:42.0", MeshBlocks.formatAprsPath(elems))

        assertThrows(IllegalArgumentException::class.java) { MeshBlocks.parseAprsPath("") }
        assertThrows(IllegalArgumentException::class.java) { MeshBlocks.parseAprsPath("WIDE0-0") }
        assertThrows(IllegalArgumentException::class.java) { MeshBlocks.parseAprsPath("WIDE8-1") }
        assertThrows(IllegalArgumentException::class.java) { MeshBlocks.parseAprsPath("WIDE2-3") }
    }

    @Test
    fun testMeshRoutingDataCborRoundtripAndStringKeyCompatibility() {
        val data =
            MeshRoutingData(
                replicationControl = ReplicationControl(quota = 6, mode = MeshBlocks.SPRAY_MODE_BINARY, phase = MeshBlocks.SPRAY_PHASE_DISSEMINATE),
                trajectoryControl =
                    TrajectoryControl(
                        pathElements = MeshBlocks.parseAprsPath("BT2-2,dtn://gw/"),
                        activeHopIndex = 0,
                        allowSubstitution = true,
                    ),
            )
        val cbor = data.encodeCbor()
        val decoded = MeshRoutingData.decodeCbor(cbor)
        assertEquals(data, decoded)

        // String-keyed CBOR map compatibility (matching dtnpm serde / JSON-style)
        val strMap = CBORObject.NewMap()
        val repMap = CBORObject.NewMap()
        repMap.Add("quota", 4)
        repMap.Add("mode", 1)
        strMap.Add("replication_control", repMap)
        val decodedStr = MeshRoutingData.decodeCbor(strMap.EncodeToBytes())
        assertEquals(4, decodedStr.replicationControl?.quota)
        assertEquals(1, decodedStr.replicationControl?.mode)
    }

    @Test
    fun testTrebRoundtrip() {
        val treb =
            TrebData(
                hops =
                    listOf(
                        TrebHopEntry("dtn://node-a/", arrivalTimeMs = 1000L, departureTimeMs = 1050L, claInfo = "bluetooth_always"),
                        TrebHopEntry("dtn://node-b/", arrivalTimeMs = 2000L),
                    ),
            )
        val encoded = treb.encodeCbor()
        assertEquals(treb, TrebData.decodeCbor(encoded))
    }

    @Test
    fun testBpv7BlockOrderingPayloadLastAndUniqueBlockNumbers() {
        val primary =
            PrimaryBlock(
                destination = Eid("dtn://node-c/chat"),
                source = Eid("dtn://node-a/chat"),
                reportTo = Eid("dtn://node-a/chat"),
                creationTimestamp = Pair(1000L, 1L),
                lifetimeMs = 60_000L,
            )
        val payload = PayloadBlock(blockNumber = 1, data = "hello mesh".toByteArray())
        val prevNode = PreviousNodeBlock(blockNumber = 6, previousNodeEid = Eid("dtn://node-b/"))
        val hopCount = HopCountBlock(blockNumber = 10, hopLimit = 32, hopCount = 2)
        val sprayPermit = SprayPermitBlock(blockNumber = 194, quota = 4)
        val meshBlock =
            MeshRoutingBlock(
                blockNumber = 200,
                data =
                    MeshRoutingData(
                        replicationControl = ReplicationControl(quota = 4, mode = 2, phase = 1),
                        trajectoryControl = TrajectoryControl(MeshBlocks.parseAprsPath("WIDE1-1,dtn://gw/")),
                    ),
            )
        val trebBlock = TrebBlock(blockNumber = 201, data = TrebData(listOf(TrebHopEntry("dtn://node-b/", 100L, 200L, "tcp"))))
        val bibBlock = BibBlock(blockNumber = 2, securitySource = Eid("dtn://node-a/"), signature = ByteArray(32) { 0x11 })
        // Unknown block occupying blockNumber 6 to test collision avoidance on PreviousNodeBlock
        val unknownBlock = RawCanonicalBlock(type = 199, blockNumber = 6, blockControlFlags = 0L, data = byteArrayOf(1, 2, 3))

        val bundle =
            Bundle(
                primaryBlock = primary,
                payloadBlock = payload,
                hopCountBlock = hopCount,
                bibBlocks = listOf(bibBlock),
                previousNodeBlock = prevNode,
                sprayPermitBlock = sprayPermit,
                meshRoutingBlock = meshBlock,
                trebBlock = trebBlock,
                unknownBlocks = listOf(unknownBlock),
            )

        val serialized = Bpv7Parser.serialize(bundle)
        val cborArray = CBORObject.DecodeFromBytes(serialized)

        // Verify PayloadBlock (type 1) is ALWAYS the last block in the bundle
        val lastBlock = cborArray[cborArray.size() - 1]
        assertEquals(1, lastBlock[0].AsInt32(), "Payload block MUST be the last block in the bundle")

        // Verify all canonical block numbers are unique and >= 1
        val blockNumbers = (1 until cborArray.size()).map { cborArray[it][1].AsInt32() }
        assertEquals(blockNumbers.size, blockNumbers.toSet().size, "All block numbers MUST be unique")
        assertTrue(blockNumbers.all { it >= 1 })

        // Verify roundtrip deserialization preserves all blocks
        val parsed = Bpv7Parser.deserialize(serialized)
        assertEquals("dtn://node-b/", parsed.previousNodeBlock?.previousNodeEid?.uri)
        assertEquals(2, parsed.hopCountBlock?.hopCount)
        assertEquals(4, parsed.sprayPermitBlock?.quota)
        assertEquals(4, parsed.meshRoutingBlock?.data?.replicationControl?.quota)
        assertEquals(1, parsed.trebBlock?.data?.hops?.size)
        assertEquals(1, parsed.unknownBlocks.size)
        assertArrayEquals("hello mesh".toByteArray(), parsed.payloadBlock.data)
    }

    @Test
    fun testBlock12RemainsStrictlyExcluded() {
        val out = java.io.ByteArrayOutputStream()
        out.write(0x9F)
        val primary =
            PrimaryBlock(
                destination = Eid("dtn://b/"),
                source = Eid("dtn://a/"),
                reportTo = Eid("dtn://a/"),
                creationTimestamp = Pair(100L, 1L),
                lifetimeMs = 1000L,
            )
        out.write(Bpv7Parser.serializePrimaryBlock(primary).EncodeToBytes())
        out.write(Bpv7Parser.serializeCanonicalBlock(12, 2, 0L, 0, byteArrayOf(1, 2)).EncodeToBytes())
        out.write(Bpv7Parser.serializeCanonicalBlock(1, 1, 0L, 0, byteArrayOf(3, 4)).EncodeToBytes())
        out.write(0xFF)

        assertThrows(IllegalArgumentException::class.java) {
            Bpv7Parser.deserialize(out.toByteArray())
        }
    }
}
