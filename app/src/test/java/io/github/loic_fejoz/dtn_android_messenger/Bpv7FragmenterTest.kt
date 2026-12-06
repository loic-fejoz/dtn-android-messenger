package io.github.loic_fejoz.dtn_android_messenger

import io.github.loic_fejoz.dtn_android_messenger.cla.CsclSession
import io.github.loic_fejoz.dtn_android_messenger.protocol.BibBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bpv7Fragmenter
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bpv7Parser
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bundle
import io.github.loic_fejoz.dtn_android_messenger.protocol.BundleCannotBeFragmentedException
import io.github.loic_fejoz.dtn_android_messenger.protocol.Eid
import io.github.loic_fejoz.dtn_android_messenger.protocol.HopCountBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingData
import io.github.loic_fejoz.dtn_android_messenger.protocol.PayloadBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.PrimaryBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.ReplicationControl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Collections

class Bpv7FragmenterTest {
    private fun makeLargeBundle(
        payloadSize: Int,
        flags: Long = 0L,
    ): Bundle {
        val payload = ByteArray(payloadSize) { (it % 251).toByte() }
        return Bundle(
            primaryBlock =
                PrimaryBlock(
                    bundleControlFlags = flags,
                    destination = Eid("dtn://dest/chat"),
                    source = Eid("dtn://src/chat"),
                    reportTo = Eid("dtn://src/chat"),
                    creationTimestamp = Pair(5000L, 42L),
                    lifetimeMs = 60_000L,
                ),
            payloadBlock = PayloadBlock(data = payload),
            hopCountBlock = HopCountBlock(blockControlFlags = MeshBlocks.BLOCK_FLAG_MUST_REPLICATE, hopLimit = 16, hopCount = 1),
            bibBlocks = listOf(BibBlock(blockControlFlags = 0L, securitySource = Eid("dtn://src/"), signature = ByteArray(32) { 7 })),
            meshRoutingBlock =
                MeshRoutingBlock(
                    blockControlFlags = MeshBlocks.BLOCK_FLAG_MUST_REPLICATE,
                    data = MeshRoutingData(replicationControl = ReplicationControl(quota = 4, mode = 2, phase = 1)),
                ),
        )
    }

    @Test
    fun testProactiveFragmentationAndReassembly() {
        val bundle = makeLargeBundle(1200)
        val mEff = 300
        val fragments = Bpv7Fragmenter.fragmentBundle(bundle, mEff)
        assertTrue(fragments.size >= 4)
        for (fragBytes in fragments) {
            assertTrue(fragBytes.size <= mEff, "Fragment ${fragBytes.size}B exceeds M_eff $mEff B")
        }

        val parsedFragments = fragments.map { Bpv7Parser.deserialize(it) }
        // Replicated blocks appear on every fragment; non-replicated BIB only on fragment 0
        for ((idx, f) in parsedFragments.withIndex()) {
            assertTrue(f.primaryBlock.isFragment)
            assertEquals(1200L, f.primaryBlock.totalApplicationDataLength)
            assertNotNull(f.hopCountBlock)
            assertNotNull(f.meshRoutingBlock)
            if (idx == 0) {
                assertEquals(1, f.bibBlocks.size)
            } else {
                assertEquals(0, f.bibBlocks.size)
            }
        }

        // Reassemble out-of-order + with duplicate slice
        val slices =
            parsedFragments
                .reversed()
                .map { Bpv7Fragmenter.FragmentSlice(it.primaryBlock.fragmentOffset!!, it.payloadBlock.data) } +
                listOf(Bpv7Fragmenter.FragmentSlice(0L, parsedFragments[0].payloadBlock.data))

        // Missing slice -> returns null
        assertNull(Bpv7Fragmenter.reassembleFragments(slices.drop(1), 1200L))

        val reassembled = Bpv7Fragmenter.reassembleFragments(slices, 1200L)
        assertNotNull(reassembled)
        assertArrayEquals(bundle.payloadBlock.data, reassembled)
    }

    @Test
    fun testRejectsMustNotFragmentBundle() {
        val bundle = makeLargeBundle(800, flags = PrimaryBlock.FLAG_MUST_NOT_FRAGMENT)
        assertThrows(BundleCannotBeFragmentedException::class.java) {
            Bpv7Fragmenter.fragmentBundle(bundle, 250)
        }
    }

    @Test
    fun testSubFragmentationAndPayloadLastInvariant() {
        val original = makeLargeBundle(900)
        val firstPass = Bpv7Fragmenter.fragmentBundle(original, 450)
        assertTrue(firstPass.size >= 2)

        // Sub-fragment each first-pass fragment into smaller <= 260B chunks
        val secondPassParsed = mutableListOf<Bundle>()
        for (fragBytes in firstPass) {
            val fragBundle = Bpv7Parser.deserialize(fragBytes)
            val subFrags = Bpv7Fragmenter.fragmentBundle(fragBundle, 260)
            for (subBytes in subFrags) {
                assertTrue(subBytes.size <= 260)
                val cborArr = com.upokecenter.cbor.CBORObject.DecodeFromBytes(subBytes)
                assertEquals(1, cborArr[cborArr.size() - 1][0].AsInt32(), "Payload block MUST be last in every sub-fragment")
                secondPassParsed.add(Bpv7Parser.deserialize(subBytes))
            }
        }

        val slices = secondPassParsed.map { Bpv7Fragmenter.FragmentSlice(it.primaryBlock.fragmentOffset!!, it.payloadBlock.data) }
        val reassembled = Bpv7Fragmenter.reassembleFragments(slices, 900L)
        assertNotNull(reassembled)
        assertArrayEquals(original.payloadBlock.data, reassembled)
    }

    @Test
    fun testEndToEndCsclFragmentTransferAndReassembly() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val aOut = PipedOutputStream()
            val bIn = PipedInputStream(aOut, 65536)
            val bOut = PipedOutputStream()
            val aIn = PipedInputStream(bOut, 65536)

            val receivedSlices = Collections.synchronizedList(mutableListOf<Bpv7Fragmenter.FragmentSlice>())
            val allDone = CompletableDeferred<Unit>()
            val bundle = makeLargeBundle(1500)
            val mEff = 320
            val fragments = Bpv7Fragmenter.fragmentBundle(bundle, mEff)

            val sessionA =
                CsclSession(
                    input = aIn,
                    output = aOut,
                    localNodeEid = "dtn://src/",
                    localMru = 512,
                    idleTimeoutMs = 0L,
                    onBundleReceived = { true },
                )
            val sessionB =
                CsclSession(
                    input = bIn,
                    output = bOut,
                    localNodeEid = "dtn://dest/",
                    localMru = mEff,
                    idleTimeoutMs = 0L,
                    onBundleReceived = { bytes ->
                        val parsed = Bpv7Parser.deserialize(bytes)
                        receivedSlices.add(
                            Bpv7Fragmenter.FragmentSlice(
                                parsed.primaryBlock.fragmentOffset ?: 0L,
                                parsed.payloadBlock.data,
                            ),
                        )
                        if (receivedSlices.size == fragments.size) {
                            allDone.complete(Unit)
                        }
                        true
                    },
                )

            sessionB.start(scope, sendInitialHello = false)
            sessionA.start(scope, sendInitialHello = true)

            for (frag in fragments) {
                assertTrue(sessionA.sendData(frag, ackReq = true))
            }
            withTimeout(3000L) { allDone.await() }

            val reassembled = Bpv7Fragmenter.reassembleFragments(receivedSlices, 1500L)
            assertArrayEquals(bundle.payloadBlock.data, reassembled)

            sessionA.close()
            sessionB.close()
            scope.cancel()
        }
}
