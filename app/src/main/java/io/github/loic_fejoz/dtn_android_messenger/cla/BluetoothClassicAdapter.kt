package io.github.loic_fejoz.dtn_android_messenger.cla

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import io.github.loic_fejoz.dtn_android_messenger.data.dao.SystemLogDao
import io.github.loic_fejoz.dtn_android_messenger.data.model.SystemLog
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bpv7Fragmenter
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bpv7Parser
import io.github.loic_fejoz.dtn_android_messenger.protocol.BundleCannotBeFragmentedException
import io.github.loic_fejoz.dtn_android_messenger.util.PreferencesHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BluetoothClassicAdapter(
    private val context: Context,
    private val logDao: SystemLogDao,
) : ConvergenceLayerAdapter {
    data class DiscoveredBtPeer(
        val macAddress: String,
        val nodeEid: String?,
        val peerMru: Int,
        val lastSeenMs: Long,
    )

    override val name = "Bluetooth"
    private val sppUuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private var serverJob: Job? = null
    private var serverSocket: BluetoothServerSocket? = null
    private val bluetoothAdapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter
    private var listener: (suspend (ByteArray) -> Boolean)? = null

    private val activeSockets = Collections.synchronizedList(mutableListOf<BluetoothSocket>())
    private val activeSessions = Collections.synchronizedList(mutableListOf<CsclSession>())
    private val peerLocks = HashMap<String, Mutex>()
    private val discoveredPeers = ConcurrentHashMap<String, DiscoveredBtPeer>()
    private var adapterScope: CoroutineScope? = null

    @Volatile
    var onPeerHeard: ((nodeEid: String?, address: String, claName: String, claType: String, source: io.github.loic_fejoz.dtn_android_messenger.protocol.AtlasProtocol.HeardSource) -> Unit)? = null

    fun getDiscoveredPeers(): Map<String, DiscoveredBtPeer> = discoveredPeers.toMap()

    private fun getLocalNodeEid(): String? =
        runCatching {
            PreferencesHelper
                .getEncryptedSharedPreferences(context)
                .getString("local_node_name", "dtn://my-node")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()

    private fun getPeerLock(targetAddress: String): Mutex {
        synchronized(peerLocks) {
            return peerLocks.getOrPut(targetAddress) { Mutex() }
        }
    }

    private fun log(
        level: String,
        msg: String,
    ) {
        adapterScope?.launch(Dispatchers.IO) {
            logDao.insert(SystemLog(timestamp = System.currentTimeMillis(), level = level, message = "[Bluetooth/CSCL] $msg"))
        }
    }

    override fun start(
        scope: CoroutineScope,
        listener: suspend (ByteArray) -> Boolean,
    ) {
        this.adapterScope = scope
        this.listener = listener
        if (bluetoothAdapter == null) {
            log("WARN", "Bluetooth is not supported on this device")
            return
        }

        serverJob =
            scope.launch(Dispatchers.IO) {
                var wasDisabledLogged = false
                while (isActive) {
                    try {
                        if (!bluetoothAdapter.isEnabled) {
                            if (!wasDisabledLogged) {
                                log("WARN", "Bluetooth is currently disabled. Waiting for activation...")
                                wasDisabledLogged = true
                            }
                            delay(15000)
                            continue
                        }
                        wasDisabledLogged = false

                        var serverSock: BluetoothServerSocket? = null
                        try {
                            // In Android 12+, we need BLUETOOTH_CONNECT.
                            serverSock = bluetoothAdapter.listenUsingRfcommWithServiceRecord("DtnMessenger", sppUuid)
                            serverSocket = serverSock
                            log("INFO", "RFCOMM CSCL-02 server socket opened")
                            while (isActive && bluetoothAdapter.isEnabled) {
                                val socket = serverSock.accept()
                                launch { handleIncomingRfcomm(socket) }
                            }
                        } catch (e: SecurityException) {
                            log("ERROR", "Bluetooth permission denied: ${e.message}")
                            break
                        } catch (e: Exception) {
                            if (isActive) {
                                log("WARN", "RFCOMM listener error, restarting in 5s: ${e.message}")
                                delay(5000)
                            }
                        } finally {
                            runCatching { serverSock?.close() }
                        }
                    } catch (e: SecurityException) {
                        log("ERROR", "Bluetooth permission check denied: ${e.message}")
                        break
                    }
                }
            }
    }

    private suspend fun handleIncomingRfcomm(socket: BluetoothSocket) {
        activeSockets.add(socket)
        val remoteAddress = runCatching { socket.remoteDevice?.address }.getOrNull() ?: "unknown"
        log("INFO", "Bluetooth device connected ($remoteAddress) - starting CSCL-02 session")

        val sessionClosed = kotlinx.coroutines.CompletableDeferred<Unit>()
        val session =
            CsclSession(
                input = socket.inputStream,
                output = socket.outputStream,
                localNodeEid = getLocalNodeEid(),
                localMru = CsclCodec.DEFAULT_BT_CSCL_MRU,
                onBundleReceived = { bundleBytes ->
                    log("INFO", "Received CSCL DATA frame (${bundleBytes.size} bytes) from $remoteAddress")
                    listener?.invoke(bundleBytes) ?: false
                },
                onPeerHello = { nodeEid, peerMru ->
                    val effectiveMru = if (peerMru > 0) peerMru else CsclCodec.DEFAULT_BT_CSCL_MRU
                    discoveredPeers[remoteAddress] =
                        DiscoveredBtPeer(
                            macAddress = remoteAddress,
                            nodeEid = nodeEid,
                            peerMru = effectiveMru,
                            lastSeenMs = System.currentTimeMillis(),
                        )
                    onPeerHeard?.invoke(nodeEid, remoteAddress, name, "bluetooth_cscl", io.github.loic_fejoz.dtn_android_messenger.protocol.AtlasProtocol.HeardSource.SESSION)
                    log("INFO", "CSCL HELLO from $remoteAddress: eid=${nodeEid ?: "<none>"}, peerMru=$effectiveMru")
                },
                onLog = { lvl, msg -> log(lvl, msg) },
                onClose = { sessionClosed.complete(Unit) },
            )
        activeSessions.add(session)
        try {
            coroutineScope {
                session.start(this, sendInitialHello = true)
                sessionClosed.await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("INFO", "RFCOMM CSCL session finished or failed: ${e.message}")
        } finally {
            activeSessions.remove(session)
            session.close()
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    override suspend fun sendBundles(
        bundles: List<Pair<ByteArray, (suspend () -> Unit)?>>,
        targetAddress: String,
    ): Boolean = sendBundlesWithMru(bundles, targetAddress, CsclCodec.DEFAULT_BT_CSCL_MRU)

    suspend fun sendBundlesWithMru(
        bundles: List<Pair<ByteArray, (suspend () -> Unit)?>>,
        targetAddress: String,
        localConfiguredMru: Int = CsclCodec.DEFAULT_BT_CSCL_MRU,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val nonEmpty = bundles.filter { it.first.isNotEmpty() }
            if (nonEmpty.isEmpty()) return@withContext true
            if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
                log("WARN", "Bluetooth is not supported or currently disabled")
                return@withContext false
            }

            val localMaxTx =
                if (localConfiguredMru > 0) localConfiguredMru else CsclCodec.DEFAULT_BT_CSCL_MRU

            getPeerLock(targetAddress).withLock {
                var socket: BluetoothSocket? = null
                var session: CsclSession? = null
                var allSuccess = true
                try {
                    val device = bluetoothAdapter.getRemoteDevice(targetAddress)
                    log("INFO", "Attempting RFCOMM CSCL-02 connection to ${device.name ?: targetAddress} for ${nonEmpty.size} bundle(s)")
                    socket = device.createRfcommSocketToServiceRecord(sppUuid)
                    socket.connect()

                    val helloReceived = kotlinx.coroutines.CompletableDeferred<Unit>()
                    val createdSession =
                        CsclSession(
                            input = socket.inputStream,
                            output = socket.outputStream,
                            localNodeEid = getLocalNodeEid(),
                            localMru = localMaxTx,
                            onBundleReceived = { bundleBytes ->
                                listener?.invoke(bundleBytes) ?: false
                            },
                            onPeerHello = { nodeEid, peerMru ->
                                val effectiveMru = if (peerMru > 0) peerMru else CsclCodec.DEFAULT_BT_CSCL_MRU
                                discoveredPeers[targetAddress] =
                                    DiscoveredBtPeer(
                                        macAddress = targetAddress,
                                        nodeEid = nodeEid,
                                        peerMru = effectiveMru,
                                        lastSeenMs = System.currentTimeMillis(),
                                    )
                                onPeerHeard?.invoke(nodeEid, targetAddress, name, "bluetooth_cscl", io.github.loic_fejoz.dtn_android_messenger.protocol.AtlasProtocol.HeardSource.SESSION)
                                helloReceived.complete(Unit)
                            },
                            onLog = { lvl, msg -> log(lvl, msg) },
                        )
                    session = createdSession
                    activeSessions.add(createdSession)
                    val scope = adapterScope ?: this
                    createdSession.start(scope, sendInitialHello = true)

                    // Brief non-blocking wait (250ms) for peer's FRAME_HELLO so M_eff can adapt immediately if available.
                    kotlinx.coroutines.withTimeoutOrNull(250L) { helloReceived.await() }

                    for ((bundleBytes, onAcknowledged) in nonEmpty) {
                        val peerMru = createdSession.peerMru ?: discoveredPeers[targetAddress]?.peerMru
                        val mEff = minOf(localMaxTx, peerMru ?: localMaxTx)

                        val framesToSend: List<ByteArray> =
                            if (bundleBytes.size <= mEff) {
                                listOf(bundleBytes)
                            } else {
                                try {
                                    val parsedBundle = Bpv7Parser.deserialize(bundleBytes)
                                    val frags = Bpv7Fragmenter.fragmentBundle(parsedBundle, mEff)
                                    log("INFO", "Proactively fragmented bundle (${bundleBytes.size}B) into ${frags.size} fragment(s) for M_eff=$mEff B")
                                    frags
                                } catch (e: BundleCannotBeFragmentedException) {
                                    log("WARN", "Rejecting oversized bundle (${bundleBytes.size}B > $mEff B) with FLAG_MUST_NOT_FRAGMENT: ${e.message}")
                                    allSuccess = false
                                    continue
                                } catch (e: Exception) {
                                    log("ERROR", "Failed to fragment bundle for CSCL M_eff=$mEff B: ${e.message}")
                                    allSuccess = false
                                    continue
                                }
                            }

                        var bundleAcked = true
                        for ((idx, fragmentBytes) in framesToSend.withIndex()) {
                            val sent = createdSession.sendData(fragmentBytes, ackReq = true)
                            if (!sent) {
                                log("WARN", "CSCL fragment ${idx + 1}/${framesToSend.size} failed or unacknowledged to $targetAddress")
                                bundleAcked = false
                                break
                            }
                        }

                        if (!bundleAcked) {
                            allSuccess = false
                            break
                        }

                        try {
                            onAcknowledged?.invoke()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log("ERROR", "Error executing onAcknowledged callback: ${e.message}")
                        }
                        log("INFO", "Successfully sent and CSCL-acknowledged bundle (${bundleBytes.size}B, ${framesToSend.size} frame(s)) to $targetAddress")
                    }
                    createdSession.gracefulClose(500L)
                    allSuccess
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    log("ERROR", "Bluetooth permission denied for outbound connection: ${e.message}")
                    false
                } catch (e: Exception) {
                    log("ERROR", "Failed to send bundle(s) to $targetAddress: ${e.message}")
                    false
                } finally {
                    session?.let {
                        activeSessions.remove(it)
                        it.close()
                    }
                    runCatching { socket?.close() }
                }
            }
        }

    override suspend fun sendBundle(
        bundleBytes: ByteArray,
        targetAddress: String,
        onAcknowledged: (suspend () -> Unit)?,
    ): Boolean {
        if (bundleBytes.isEmpty()) return true
        return sendBundles(listOf(Pair(bundleBytes, onAcknowledged)), targetAddress)
    }

    override fun stop() {
        runCatching { serverSocket?.close() }
        synchronized(activeSessions) {
            for (s in activeSessions) {
                s.close()
            }
            activeSessions.clear()
        }
        synchronized(activeSockets) {
            for (socket in activeSockets) {
                runCatching { socket.close() }
            }
            activeSockets.clear()
        }
        serverJob?.cancel()
    }
}
