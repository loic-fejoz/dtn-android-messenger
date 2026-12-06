package io.github.loic_fejoz.dtn_android_messenger

import io.github.loic_fejoz.dtn_android_messenger.cla.CsclCodec
import io.github.loic_fejoz.dtn_android_messenger.cla.CsclSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CsclSessionTest {
    private fun createPipePair(): Pair<Pair<PipedInputStream, PipedOutputStream>, Pair<PipedInputStream, PipedOutputStream>> {
        val aOut = PipedOutputStream()
        val bIn = PipedInputStream(aOut, 65536)
        val bOut = PipedOutputStream()
        val aIn = PipedInputStream(bOut, 65536)
        return Pair(Pair(aIn, aOut), Pair(bIn, bOut))
    }

    @Test
    fun testBidirectionalHelloAndDataAck() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (a, b) = createPipePair()
            val (aIn, aOut) = a
            val (bIn, bOut) = b
            val receivedByB = Collections.synchronizedList(mutableListOf<ByteArray>())
            val bSawHello = CompletableDeferred<Pair<String?, Int>>()
            val aSawHello = CompletableDeferred<Pair<String?, Int>>()

            val sessionA =
                CsclSession(
                    input = aIn,
                    output = aOut,
                    localNodeEid = "dtn://node-a/",
                    localMru = 4096,
                    idleTimeoutMs = 0L,
                    rtoMs = 2000L,
                    onBundleReceived = { true },
                    onPeerHello = { eid, mru -> aSawHello.complete(Pair(eid, mru)) },
                )
            val sessionB =
                CsclSession(
                    input = bIn,
                    output = bOut,
                    localNodeEid = "dtn://node-b/",
                    localMru = 2048,
                    idleTimeoutMs = 0L,
                    rtoMs = 2000L,
                    onBundleReceived = { bytes ->
                        receivedByB.add(bytes)
                        true
                    },
                    onPeerHello = { eid, mru -> bSawHello.complete(Pair(eid, mru)) },
                )

            sessionB.start(scope, sendInitialHello = false)
            sessionA.start(scope, sendInitialHello = true)

            withTimeout(3000L) {
                val (eidAtB, mruAtB) = bSawHello.await()
                assertEquals("dtn://node-a/", eidAtB)
                assertEquals(4096, mruAtB)

                val (eidAtA, mruAtA) = aSawHello.await()
                assertEquals("dtn://node-b/", eidAtA)
                assertEquals(2048, mruAtA)
            }

            val payload = byteArrayOf(0x00, 0x01, 0x02, 0x00) + "cscl-payload".toByteArray()
            val acked = sessionA.sendData(payload, ackReq = true)
            assertTrue(acked)
            assertEquals(1, receivedByB.size)
            assertArrayEquals(payload, receivedByB[0])

            sessionA.close()
            sessionB.close()
            scope.cancel()
        }

    @Test
    fun testWithheldAckOnBpaRefusal() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (a, b) = createPipePair()
            val (aIn, aOut) = a
            val (bIn, bOut) = b
            val acceptNext = AtomicBoolean(false)

            val sessionA =
                CsclSession(
                    input = aIn,
                    output = aOut,
                    localNodeEid = "dtn://node-a/",
                    localMru = 2048,
                    idleTimeoutMs = 0L,
                    rtoMs = 150L,
                    maxAckRetries = 1,
                    onBundleReceived = { true },
                )
            val sessionB =
                CsclSession(
                    input = bIn,
                    output = bOut,
                    localNodeEid = "dtn://node-b/",
                    localMru = 2048,
                    idleTimeoutMs = 0L,
                    onBundleReceived = { acceptNext.get() },
                )

            sessionB.start(scope, sendInitialHello = false)
            sessionA.start(scope, sendInitialHello = true)
            delay(100L)

            val ackedWhenRefused = sessionA.sendData("reject-me".toByteArray(), ackReq = true)
            assertFalse(ackedWhenRefused, "FRAME_ACK must be withheld when BPA refuses bundle")

            sessionA.close()
            sessionB.close()
            scope.cancel()
        }

    @Test
    fun testDuplicateSuppressionAndResetOnHello() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (a, b) = createPipePair()
            val (aIn, aOut) = a
            val (bIn, bOut) = b
            val ingestCount = AtomicInteger(0)

            val sessionB =
                CsclSession(
                    input = bIn,
                    output = bOut,
                    localNodeEid = "dtn://node-b/",
                    localMru = 2048,
                    idleTimeoutMs = 0L,
                    onBundleReceived = {
                        ingestCount.incrementAndGet()
                        true
                    },
                )
            sessionB.start(scope, sendInitialHello = false)

            // Manually send two DATA frames with identical seq=7 -> B must ingest once and ACK twice.
            val dupFrame = CsclCodec.encodeFrame(CsclCodec.CsclFrame.Data(ackReq = true, seq = 7, payload = "hello".toByteArray()))
            aOut.write(dupFrame)
            aOut.flush()
            delay(100L)
            aOut.write(dupFrame)
            aOut.flush()
            delay(100L)
            assertEquals(1, ingestCount.get())

            // Send FRAME_HELLO -> clears B's 1-entry duplicate cache; seq=7 is now accepted again.
            val helloFrame = CsclCodec.encodeFrame(CsclCodec.CsclFrame.Hello(replyReq = false, localMru = 2048, nodeEid = "dtn://node-a/"))
            aOut.write(helloFrame)
            aOut.flush()
            delay(100L)
            aOut.write(dupFrame)
            aOut.flush()
            delay(100L)
            assertEquals(2, ingestCount.get())

            sessionB.close()
            aIn.close()
            aOut.close()
            scope.cancel()
        }

    @Test
    fun testKeepalivePingPongAndTimeoutDisconnect() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (a, b) = createPipePair()
            val (aIn, aOut) = a
            val (bIn, bOut) = b
            val aClosed = CompletableDeferred<Unit>()

            // B never reads/responds -> A should send PINGs and close after maxPingRetries.
            val sessionA =
                CsclSession(
                    input = aIn,
                    output = aOut,
                    localNodeEid = "dtn://node-a/",
                    localMru = 2048,
                    idleTimeoutMs = 120L,
                    maxPingRetries = 2,
                    onBundleReceived = { true },
                    onClose = { aClosed.complete(Unit) },
                )
            sessionA.start(scope, sendInitialHello = false)

            withTimeout(3000L) {
                aClosed.await()
            }

            bIn.close()
            bOut.close()
            scope.cancel()
        }

    @Test
    fun testBackpressurePauseAndImmediateCancel() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (a, b) = createPipePair()
            val (aIn, aOut) = a
            val (bIn, bOut) = b
            val receivedCount = AtomicInteger(0)

            val sessionA =
                CsclSession(
                    input = aIn,
                    output = aOut,
                    localNodeEid = "dtn://node-a/",
                    localMru = 2048,
                    idleTimeoutMs = 0L,
                    rtoMs = 2000L,
                    onBundleReceived = { true },
                )
            val sessionB =
                CsclSession(
                    input = bIn,
                    output = bOut,
                    localNodeEid = "dtn://node-b/",
                    localMru = 2048,
                    idleTimeoutMs = 0L,
                    onBundleReceived = {
                        receivedCount.incrementAndGet()
                        true
                    },
                )

            sessionB.start(scope, sendInitialHello = false)
            sessionA.start(scope, sendInitialHello = true)
            delay(100L)

            // B sends FRAME_BACKPRESSURE(pause_ms = 5000) -> A must pause TX
            val pauseWire = CsclCodec.encodeFrame(CsclCodec.CsclFrame.Backpressure(5000))
            bOut.write(pauseWire)
            bOut.flush()
            delay(80L)

            val startMs = System.currentTimeMillis()
            // Cancel pause after 120ms with pause_ms = 0
            val cancelJob =
                scope.launch(Dispatchers.IO) {
                    delay(120L)
                    bOut.write(CsclCodec.encodeFrame(CsclCodec.CsclFrame.Backpressure(0)))
                    bOut.flush()
                }
            assertTrue(sessionA.sendData("after-bp".toByteArray(), ackReq = true))
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue(elapsedMs < 2000L, "Expected backpressure(0) to resume immediately, took ${elapsedMs}ms")
            assertEquals(1, receivedCount.get())
            cancelJob.cancel()

            sessionA.close()
            sessionB.close()
            scope.cancel()
        }

    @Test
    fun testKeepalivePingPongKeepsLiveSessionOpen() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (a, b) = createPipePair()
            val (aIn, aOut) = a
            val (bIn, bOut) = b
            val aClosed = AtomicBoolean(false)

            val sessionA =
                CsclSession(
                    input = aIn,
                    output = aOut,
                    localNodeEid = "dtn://node-a/",
                    localMru = 2048,
                    idleTimeoutMs = 100L,
                    maxPingRetries = 2,
                    onBundleReceived = { true },
                    onClose = { aClosed.set(true) },
                )
            val sessionB =
                CsclSession(
                    input = bIn,
                    output = bOut,
                    localNodeEid = "dtn://node-b/",
                    localMru = 2048,
                    idleTimeoutMs = 0L,
                    onBundleReceived = { true },
                )

            sessionB.start(scope, sendInitialHello = false)
            sessionA.start(scope, sendInitialHello = false)

            // Stay idle for > 3x idleTimeoutMs: B's automatic PONGs must keep A alive.
            delay(380L)
            assertFalse(aClosed.get(), "Session A should remain open while B responds to PING with PONG")
            assertTrue(sessionA.sendData("still-alive".toByteArray(), ackReq = true))

            sessionA.close()
            sessionB.close()
            scope.cancel()
        }
}
