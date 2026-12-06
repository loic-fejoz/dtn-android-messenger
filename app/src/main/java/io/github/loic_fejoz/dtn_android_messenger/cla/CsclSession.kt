package io.github.loic_fejoz.dtn_android_messenger.cla

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Symmetric CSCL-02 (`draft-f4jxq-dtn-cscl-02`) session state machine over an arbitrary
 * bidirectional byte stream ([InputStream] / [OutputStream]).
 */
class CsclSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val localNodeEid: String?,
    private val localMru: Int = CsclCodec.DEFAULT_BT_CSCL_MRU,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val rtoMs: Long = DEFAULT_RTO_MS,
    private val maxAckRetries: Int = DEFAULT_MAX_RETRIES,
    private val maxPingRetries: Int = DEFAULT_MAX_PING_RETRIES,
    private val backpressurePauseMs: Int = DEFAULT_BACKPRESSURE_PAUSE_MS,
    private val onBundleReceived: suspend (ByteArray) -> Boolean,
    private val onPeerHello: (suspend (nodeEid: String?, peerMru: Int) -> Unit)? = null,
    private val onLog: ((String, String) -> Unit)? = null,
    private val onClose: (() -> Unit)? = null,
) {
    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 15_000L
        const val DEFAULT_RTO_MS = 15_000L
        const val DEFAULT_MAX_RETRIES = 3
        const val DEFAULT_MAX_PING_RETRIES = 3
        const val DEFAULT_BACKPRESSURE_PAUSE_MS = 2000
        private const val BACKPRESSURE_HIGH_WATER = 4
    }

    private val writeMutex = Mutex()
    private val sendDataMutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val disconnecting = AtomicBoolean(false)

    @Volatile
    var peerMru: Int? = null
        private set

    @Volatile
    var peerNodeEid: String? = null
        private set

    @Volatile
    private var lastRxActivityMs: Long = System.currentTimeMillis()

    @Volatile
    private var backpressureUntilMs: Long = 0L

    @Volatile
    private var helloSent = false

    private var lastAckedRxSeq: Int? = null
    private val nextTxSeq = AtomicInteger(SecureRandom().nextInt(128))
    private val pendingDispatches = AtomicInteger(0)

    private val inFlightLock = Any()
    private var inFlightSeq: Int? = null
    private var inFlightAck: CompletableDeferred<Boolean>? = null

    private val effectiveLocalMru: Int = localMru.coerceIn(1, 65535)

    private var pingPendingNonce: Int? = null
    private var pingRetries = 0
    private val pingRandom = SecureRandom()

    private val decoder = CsclCodec.CsclStreamDecoder(effectiveLocalMru)
    private var readerJob: Job? = null
    private var keepaliveJob: Job? = null

    fun start(
        scope: CoroutineScope,
        sendInitialHello: Boolean = true,
    ) {
        lastRxActivityMs = System.currentTimeMillis()
        readerJob =
            scope.launch(Dispatchers.IO) {
                if (sendInitialHello) {
                    sendHelloInternal(replyReq = true, emitFlushZero = true)
                }
                runReadLoop()
            }
        if (idleTimeoutMs > 0L) {
            keepaliveJob =
                scope.launch(Dispatchers.IO) {
                    runKeepaliveLoop()
                }
        }
    }

    suspend fun sendHello(replyReq: Boolean = true) {
        sendHelloInternal(replyReq = replyReq, emitFlushZero = true)
    }

    private suspend fun sendHelloInternal(
        replyReq: Boolean,
        emitFlushZero: Boolean,
    ) {
        if (closed.get() || disconnecting.get()) return
        val frameBytes =
            CsclCodec.encodeFrame(
                CsclCodec.CsclFrame.Hello(
                    version = CsclCodec.CSCL_VERSION,
                    replyReq = replyReq,
                    localMru = effectiveLocalMru,
                    nodeEid = localNodeEid?.takeIf { it.isNotBlank() && CsclCodec.isValidBpv7NodeEid(it) },
                ),
            )
        writeBytes(
            if (emitFlushZero) byteArrayOf(0x00) + frameBytes else frameBytes,
        )
        helloSent = true
    }

    private suspend fun writeBytes(bytes: ByteArray): Boolean {
        if (closed.get()) return false
        return writeMutex.withLock {
            if (closed.get()) return@withLock false
            try {
                output.write(bytes)
                output.flush()
                true
            } catch (e: IOException) {
                onLog?.invoke("WARN", "CSCL write failed: ${e.message}")
                close()
                false
            }
        }
    }

    private suspend fun runReadLoop() {
        val buf = ByteArray(4096)
        try {
            while (!closed.get()) {
                val read = input.read(buf)
                if (read == -1) {
                    onLog?.invoke("INFO", "CSCL stream closed by peer")
                    break
                }
                if (read > 0) {
                    lastRxActivityMs = System.currentTimeMillis()
                    pingPendingNonce = null
                    pingRetries = 0
                    val frames = decoder.pushBytes(buf, 0, read)
                    for (frame in frames) {
                        handleInboundFrame(frame)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!closed.get()) {
                onLog?.invoke("INFO", "CSCL read loop ended: ${e.message}")
            }
        } finally {
            close()
        }
    }

    private suspend fun handleInboundFrame(frame: CsclCodec.CsclFrame) {
        when (frame) {
            is CsclCodec.CsclFrame.Hello -> {
                // Section 5.1 & 5.3: clear 1-entry duplicate cache on valid FRAME_HELLO
                lastAckedRxSeq = null
                if (frame.localMru > 0) {
                    peerMru = frame.localMru
                }
                if (frame.nodeEid != null) {
                    peerNodeEid = frame.nodeEid
                }
                onPeerHello?.invoke(frame.nodeEid, frame.localMru)
                if (!disconnecting.get() && frame.replyReq && !helloSent) {
                    sendHelloInternal(replyReq = false, emitFlushZero = false)
                }
            }
            is CsclCodec.CsclFrame.Ping -> {
                val pong = CsclCodec.encodeFrame(CsclCodec.CsclFrame.Pong(frame.nonce))
                writeBytes(pong)
            }
            is CsclCodec.CsclFrame.Pong -> {
                if (pingPendingNonce == frame.nonce) {
                    pingPendingNonce = null
                    pingRetries = 0
                }
            }
            is CsclCodec.CsclFrame.Backpressure -> {
                backpressureUntilMs =
                    if (frame.pauseMs == 0) {
                        0L
                    } else {
                        System.currentTimeMillis() + frame.pauseMs.toLong()
                    }
            }
            is CsclCodec.CsclFrame.Ack -> {
                val deferred =
                    synchronized(inFlightLock) {
                        if (inFlightSeq == frame.seq) {
                            inFlightSeq = null
                            inFlightAck.also { inFlightAck = null }
                        } else {
                            null
                        }
                    }
                deferred?.complete(true)
            }
            is CsclCodec.CsclFrame.Data -> {
                if (frame.ackReq && lastAckedRxSeq == frame.seq) {
                    val ack = CsclCodec.encodeFrame(CsclCodec.CsclFrame.Ack(frame.seq))
                    writeBytes(ack)
                    return
                }
                if (pendingDispatches.get() >= BACKPRESSURE_HIGH_WATER) {
                    val bp = CsclCodec.encodeFrame(CsclCodec.CsclFrame.Backpressure(backpressurePauseMs))
                    writeBytes(bp)
                }
                pendingDispatches.incrementAndGet()
                val accepted =
                    try {
                        onBundleReceived(frame.payload)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onLog?.invoke("ERROR", "CSCL bundle ingestion error: ${e.message}")
                        false
                    } finally {
                        pendingDispatches.decrementAndGet()
                    }

                if (accepted) {
                    if (frame.ackReq) {
                        lastAckedRxSeq = frame.seq
                        val ack = CsclCodec.encodeFrame(CsclCodec.CsclFrame.Ack(frame.seq))
                        writeBytes(ack)
                    }
                } else {
                    onLog?.invoke("WARN", "CSCL bundle refused by BPA; withholding FRAME_ACK")
                }
            }
        }
    }

    private suspend fun runKeepaliveLoop() {
        val checkIntervalMs = minOf(idleTimeoutMs, 1000L).coerceAtLeast(100L)
        while (!closed.get()) {
            delay(checkIntervalMs)
            if (closed.get()) break
            val elapsed = System.currentTimeMillis() - lastRxActivityMs
            if (elapsed >= idleTimeoutMs) {
                if (pingRetries >= maxPingRetries) {
                    onLog?.invoke("WARN", "CSCL keepalive failed after $maxPingRetries PING retries; closing session")
                    close()
                    break
                }
                val nonce = pingRandom.nextInt(0x10000)
                pingPendingNonce = nonce
                pingRetries++
                lastRxActivityMs = System.currentTimeMillis()
                writeBytes(CsclCodec.encodeFrame(CsclCodec.CsclFrame.Ping(nonce)))
            }
        }
    }

    /**
     * Transmits [payload] in stop-and-wait acknowledged mode (or unacknowledged if [ackReq] is false).
     * Respects `FRAME_BACKPRESSURE` pauses and retries up to [maxAckRetries] times on RTO expiry.
     */
    suspend fun sendData(
        payload: ByteArray,
        ackReq: Boolean = true,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (payload.isEmpty() || closed.get() || disconnecting.get()) return@withContext false
            sendDataMutex.withLock {
                if (closed.get() || disconnecting.get()) return@withLock false
                val seq = if (ackReq) (nextTxSeq.getAndIncrement() and 0x7F) else 0
                val wire = CsclCodec.encodeFrame(CsclCodec.CsclFrame.Data(ackReq = ackReq, seq = seq, payload = payload))

                if (!ackReq) {
                    waitForBackpressure()
                    return@withLock writeBytes(wire)
                }

                var attempt = 0
                while (attempt <= maxAckRetries && !closed.get()) {
                    waitForBackpressure()
                    if (closed.get()) return@withLock false

                    val ackDeferred = CompletableDeferred<Boolean>()
                    synchronized(inFlightLock) {
                        inFlightSeq = seq
                        inFlightAck = ackDeferred
                    }

                    if (!writeBytes(wire)) {
                        synchronized(inFlightLock) {
                            inFlightSeq = null
                            inFlightAck = null
                        }
                        return@withLock false
                    }

                    // Wait for ACK or RTO, extending wait if backpressure is active
                    val acked = awaitAckWithBackpressureDeferral(ackDeferred)
                    if (acked) {
                        return@withLock true
                    }

                    synchronized(inFlightLock) {
                        if (inFlightAck === ackDeferred) {
                            inFlightSeq = null
                            inFlightAck = null
                        }
                    }
                    attempt++
                }
                false
            }
        }

    private suspend fun waitForBackpressure() {
        while (!closed.get()) {
            val remaining = backpressureUntilMs - System.currentTimeMillis()
            if (remaining <= 0L) break
            delay(minOf(remaining, 250L))
        }
    }

    private suspend fun awaitAckWithBackpressureDeferral(ackDeferred: CompletableDeferred<Boolean>): Boolean {
        val result = withTimeoutOrNull(rtoMs) { ackDeferred.await() }
        if (result == true) return true
        // Section 5.3: While FRAME_BACKPRESSURE pause is active, RTO retransmissions MUST be deferred.
        while (!closed.get() && backpressureUntilMs > System.currentTimeMillis()) {
            waitForBackpressure()
            val afterBp = withTimeoutOrNull(rtoMs) { ackDeferred.await() }
            if (afterBp == true) return true
        }
        return if (ackDeferred.isCompleted) ackDeferred.await() else false
    }

    suspend fun gracefulClose(drainTimeoutMs: Long = 1000L) {
        disconnecting.set(true)
        val deadline = System.currentTimeMillis() + drainTimeoutMs
        while (!closed.get() && System.currentTimeMillis() < deadline) {
            val hasInFlight = synchronized(inFlightLock) { inFlightAck != null }
            if (!hasInFlight && pendingDispatches.get() == 0) break
            delay(50)
        }
        close()
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(inFlightLock) {
            inFlightSeq = null
            inFlightAck?.complete(false)
            inFlightAck = null
        }
        keepaliveJob?.cancel()
        readerJob?.cancel()
        runCatching { input.close() }
        runCatching { output.close() }
        onClose?.invoke()
    }
}
