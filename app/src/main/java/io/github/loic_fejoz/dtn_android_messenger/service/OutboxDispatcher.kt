package io.github.loic_fejoz.dtn_android_messenger.service

import android.content.Context
import io.github.loic_fejoz.dtn_android_messenger.cla.BluetoothClassicAdapter
import io.github.loic_fejoz.dtn_android_messenger.cla.ConvergenceLayerAdapter
import io.github.loic_fejoz.dtn_android_messenger.cla.FileClaAdapter
import io.github.loic_fejoz.dtn_android_messenger.data.dao.BpsecKeyDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.BundleRecordDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.ConvergenceProfileDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.LocalServiceDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.RoutingRuleDao
import io.github.loic_fejoz.dtn_android_messenger.data.model.BpsecKey
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleRecord
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleState
import io.github.loic_fejoz.dtn_android_messenger.data.model.ConvergenceProfile
import io.github.loic_fejoz.dtn_android_messenger.data.model.RoutingRule
import io.github.loic_fejoz.dtn_android_messenger.data.model.TriggerType
import io.github.loic_fejoz.dtn_android_messenger.data.repository.BundleOutboxRepository
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bpv7Parser
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bundle
import io.github.loic_fejoz.dtn_android_messenger.protocol.Eid
import io.github.loic_fejoz.dtn_android_messenger.protocol.HopCountBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingData
import io.github.loic_fejoz.dtn_android_messenger.protocol.PayloadBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.PrimaryBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.ReplicationControl
import io.github.loic_fejoz.dtn_android_messenger.protocol.SprayPermitBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebData
import io.github.loic_fejoz.dtn_android_messenger.util.PayloadFileHelper
import io.github.loic_fejoz.dtn_android_messenger.util.PayloadUtils
import io.github.loic_fejoz.dtn_android_messenger.util.PreferencesHelper
import io.github.loic_fejoz.dtn_android_messenger.util.TimeProvider
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

internal class OutboxDispatcher(
    private val context: Context,
    private val bundleRecordDao: BundleRecordDao,
    private val routingRuleDao: RoutingRuleDao,
    private val convergenceProfileDao: ConvergenceProfileDao,
    private val bpsecKeyDao: BpsecKeyDao,
    private val localServiceDao: LocalServiceDao? = null,
    private val outboxRepository: BundleOutboxRepository,
    private val timeProvider: TimeProvider,
    private val fileClaAdapter: FileClaAdapter,
    private val adapters: List<ConvergenceLayerAdapter>,
    private val log: (String, String) -> Unit,
    private val onBundleUpdated: suspend () -> Unit,
) {
    private val flushMutex = Mutex()

    private class OutgoingBatchItem(
        val record: BundleRecord,
        val bundleBytes: ByteArray,
        val profile: ConvergenceProfile,
        val retain: Boolean = false,
        val deliveredPeerEid: String? = null,
        val keepQuota: Int? = null,
        val localMeshData: MeshRoutingData? = null,
    )

    suspend fun flushQueue(forceProfileId: String? = null): Boolean =
        flushMutex.withLock {
            val outbox = bundleRecordDao.getByState(BundleState.OUTBOX)
            val transit = bundleRecordDao.getByState(BundleState.TRANSIT)
            val allOutgoing = outbox + transit

            if (allOutgoing.isEmpty()) {
                if (forceProfileId == null) {
                    triggerEmptyQueuePulls()
                }
                return@withLock false
            }

            log("INFO", "Flushing queue, ${allOutgoing.size} outgoing bundle(s)")
            val maxSizeBytes = PreferencesHelper.getMaxBundleSizeBytes(context)
            val prefs = PreferencesHelper.getEncryptedSharedPreferences(context)
            val localNodeBase = (prefs.getString("local_node_name", "dtn://my-node") ?: "dtn://my-node").trim()
            val routingRules = routingRuleDao.getAllList()
            val allProfiles = convergenceProfileDao.getAllList()
            val allBpsecKeys = bpsecKeyDao.getAllList()
            val localServices = localServiceDao?.getAllList().orEmpty()

            val routingConfig =
                MeshRoutingEngine.NodeRoutingConfig(
                    localNodeBase = localNodeBase,
                    localServices = localServices,
                    callsign = PreferencesHelper.getAprsCallsign(context),
                    supportedAliases = PreferencesHelper.getAprsSupportedAliases(context),
                    trappedAliases = PreferencesHelper.getAprsTrappedAliases(context),
                    recordTreb = PreferencesHelper.isRecordTrebEnabled(context),
                )

            val btAdapter = adapters.filterIsInstance<BluetoothClassicAdapter>().firstOrNull()
            val btDiscovered = btAdapter?.getDiscoveredPeers().orEmpty()

            val connectedPeers =
                allProfiles
                    .filter { (forceProfileId != null && it.profileId == forceProfileId) || RoutingPolicy.isProfileEligible(context, it) }
                    .map { profile ->
                        val discoveredEid =
                            if (profile.triggerType == TriggerType.BLUETOOTH_ALWAYS) {
                                btDiscovered[profile.targetAddress]?.nodeEid
                            } else {
                                null
                            }
                        val peerNodeEid =
                            when {
                                !discoveredEid.isNullOrBlank() -> discoveredEid
                                PayloadUtils.isValidEid(profile.name) -> profile.name
                                PayloadUtils.isValidEid(profile.profileId) -> profile.profileId
                                else -> profile.name.ifBlank { profile.profileId }
                            }
                        MeshRoutingEngine.PeerCandidate(
                            nodeEid = peerNodeEid,
                            profile = profile,
                        )
                    }

            val batchItems =
                allOutgoing.mapNotNull { record ->
                    prepareOutgoingBatchItem(
                        record = record,
                        maxSizeBytes = maxSizeBytes,
                        routingConfig = routingConfig,
                        connectedPeers = connectedPeers,
                        routingRules = routingRules,
                        allProfiles = allProfiles,
                        allBpsecKeys = allBpsecKeys,
                        forceProfileId = forceProfileId,
                    )
                }

            val grouped =
                batchItems.groupBy {
                    Triple(
                        it.profile.triggerType,
                        it.profile.targetAddress,
                        if (it.profile.triggerType == TriggerType.FILE_CLA) it.profile.profileId else "",
                    )
                }

            var anySuccess = false
            for ((key, items) in grouped) {
                val (triggerType, targetAddress, _) = key
                val groupSuccess =
                    if (triggerType == TriggerType.FILE_CLA) {
                        dispatchFileClaGroup(targetAddress, items) { anySuccess = true }
                    } else {
                        dispatchAdapterGroup(triggerType, targetAddress, items) { anySuccess = true }
                    }
                if (groupSuccess) {
                    anySuccess = true
                }
            }
            return@withLock anySuccess
        }

    private suspend fun triggerEmptyQueuePulls() {
        val profiles = convergenceProfileDao.getAllList()
        for (profile in profiles) {
            if (profile.isPaused) continue
            if (profile.triggerType == TriggerType.PERIODIC_INTERNET) {
                val adapter = adapters.find { it.name.lowercase() == "tcpclv4" }
                if (adapter != null) {
                    log("INFO", "Performing periodic pull connection to ${profile.targetAddress}")
                    adapter.sendBundle(ByteArray(0), profile.targetAddress)
                }
            }
        }
    }

    private suspend fun prepareOutgoingBatchItem(
        record: BundleRecord,
        maxSizeBytes: Long,
        routingConfig: MeshRoutingEngine.NodeRoutingConfig,
        connectedPeers: List<MeshRoutingEngine.PeerCandidate>,
        routingRules: List<RoutingRule>,
        allProfiles: List<ConvergenceProfile>,
        allBpsecKeys: List<BpsecKey>,
        forceProfileId: String?,
    ): OutgoingBatchItem? {
        val current = bundleRecordDao.getById(record.bundleId)
        if (current == null || (current.state != BundleState.OUTBOX && current.state != BundleState.TRANSIT)) {
            return null
        }

        val file = File(record.payloadFilePath)
        if (!file.exists()) {
            log("WARN", "Payload file not found for bundle ${record.bundleId}, removing orphaned record from queue")
            bundleRecordDao.delete(record)
            return null
        }
        if (file.length() > maxSizeBytes) {
            val maxMb = maxSizeBytes / (1024 * 1024)
            log(
                "WARN",
                "Bundle ${record.bundleId} payload size (${file.length()} bytes) exceeds maximum configured limit of $maxMb MB. Skipping.",
            )
            return null
        }
        val payloadBytes = file.readBytes()

        val nowMs = timeProvider.currentTimeMillis()
        val isExpired = (record.creationTimestamp + record.lifetimeMs) < nowMs
        if (isExpired) {
            log("INFO", "Bundle ${record.bundleId} expired. Deleting payload and record.")
            PayloadFileHelper.safeDelete(record.payloadFilePath)
            bundleRecordDao.delete(record)
            return null
        }

        // Transit bundles already had hopCount incremented on ingress; only local OUTBOX bundles increment here.
        val egressHopCount = if (record.state == BundleState.OUTBOX) record.hopCount + 1 else record.hopCount
        if (egressHopCount >= record.hopLimit) {
            log("WARN", "Bundle ${record.bundleId} exceeded hop limit (${record.hopLimit}) during forwarding. Discarding.")
            PayloadFileHelper.safeDelete(record.payloadFilePath)
            bundleRecordDao.delete(record)
            return null
        }

        val meshData =
            record.meshRoutingCbor?.let { bytes ->
                runCatching { MeshRoutingData.decodeCbor(bytes) }.getOrNull()
            }
        val trebData =
            record.trebCbor?.let { bytes ->
                runCatching { TrebData.decodeCbor(bytes) }.getOrNull()
            }

        val routeDecision =
            MeshRoutingEngine.decideRoute(
                record = record,
                meshData = meshData,
                trebData = trebData,
                config = routingConfig,
                connectedPeers = connectedPeers,
                staticRules = routingRules,
            )

        val profile: ConvergenceProfile
        var retain = false
        var deliveredPeerEid: String? = null
        var txQuota: Int? = null
        var keepQuota: Int? = null
        var sprayMode: Int? = null
        var useBibe = false
        var bibeGateway: String? = null
        var nextHopForKey = record.destinationEid

        when (routeDecision) {
            is MeshRoutingEngine.RouteDecision.Wait -> {
                return null
            }
            is MeshRoutingEngine.RouteDecision.Forward -> {
                profile = routeDecision.peer.profile
                retain = routeDecision.retain
                deliveredPeerEid = routeDecision.peer.nodeEid
                nextHopForKey = routeDecision.peer.nodeEid
                log("INFO", "Mesh routing (${record.bundleId}): ${routeDecision.reason}")
            }
            is MeshRoutingEngine.RouteDecision.ForwardReplicate -> {
                profile = routeDecision.peer.profile
                retain = true
                deliveredPeerEid = routeDecision.peer.nodeEid
                txQuota = routeDecision.txQuota
                keepQuota = routeDecision.keepQuota
                sprayMode = routeDecision.mode
                nextHopForKey = routeDecision.peer.nodeEid
                log("INFO", "Mesh routing (${record.bundleId}): ${routeDecision.reason}")
            }
            is MeshRoutingEngine.RouteDecision.StaticFallback -> {
                useBibe = routeDecision.useBibe
                bibeGateway = routeDecision.bibeGateway
                nextHopForKey = routeDecision.nextHop
                val resolvedProfile =
                    RoutingPolicy.findProfileForNextHop(
                        context = context,
                        nextHop = routeDecision.nextHop,
                        profiles = allProfiles,
                        allowPausedProfileId = forceProfileId,
                    )
                if (resolvedProfile == null) {
                    if (forceProfileId == null) {
                        log("WARN", "No convergence profile found to reach next-hop ${routeDecision.nextHop} (dest: ${record.destinationEid})")
                    }
                    return null
                }
                profile = resolvedProfile
            }
        }

        if (forceProfileId != null && profile.profileId != forceProfileId) {
            return null
        }

        val keyRecord =
            BpsecProcessor.selectBpsecKey(record.destinationEid, allBpsecKeys)
                ?: BpsecProcessor.selectBpsecKey(nextHopForKey, allBpsecKeys)
                ?: BpsecProcessor.selectBpsecKey(record.sourceEid, allBpsecKeys)
                ?: BpsecProcessor.selectBpsecKey(routingConfig.localNodeBase, allBpsecKeys)

        val isFragment = record.totalApplicationDataLength != null
        val baseFlags = if (isFragment) PrimaryBlock.FLAG_IS_FRAGMENT else 0L
        val primary =
            PrimaryBlock(
                bundleControlFlags = baseFlags,
                destination = Eid(record.destinationEid),
                source = Eid(record.sourceEid),
                reportTo = Eid(record.sourceEid),
                creationTimestamp = Pair(Bpv7Parser.toDtnTimeMillis(record.creationTimestamp), record.sequenceNumber),
                lifetimeMs = record.lifetimeMs,
                fragmentOffset = if (isFragment) record.fragmentOffset else null,
                totalApplicationDataLength = record.totalApplicationDataLength,
            )
        val payload = PayloadBlock(data = payloadBytes)
        val hopCount = HopCountBlock(hopLimit = record.hopLimit, hopCount = egressHopCount)
        val bib =
            keyRecord?.let { key ->
                BpsecProcessor.signOutgoingBundle(
                    primary = primary,
                    payload = payload,
                    sourceEid = record.sourceEid,
                    keyRecord = key,
                    log = log,
                )?.also {
                    log("INFO", "Signed bundle ${record.bundleId} using key for EID: ${key.nodeEid}")
                }
            }

        val initialMeshBlock = meshData?.let { MeshRoutingBlock(data = it) }
        val initialSprayPermitBlock =
            if (record.sprayQuota != null && meshData?.replicationControl == null) {
                SprayPermitBlock(quota = record.sprayQuota)
            } else {
                null
            }
        val initialTrebBlock = trebData?.let { TrebBlock(data = it) }

        val baseBundle =
            Bundle(
                primaryBlock = primary,
                payloadBlock = payload,
                hopCountBlock = hopCount,
                bibBlock = bib,
                meshRoutingBlock = initialMeshBlock,
                sprayPermitBlock = initialSprayPermitBlock,
                trebBlock = initialTrebBlock,
            )

        val claInfo = profile.triggerType.name.lowercase()
        val egressBundle =
            MeshRoutingEngine.prepareEgressBundle(
                bundle = baseBundle,
                localNodeBase = routingConfig.localNodeBase,
                claInfo = claInfo,
                currentDtnTimeMs = Bpv7Parser.toDtnTimeMillis(nowMs),
                recordTreb = routingConfig.recordTreb,
                transmittedSprayQuota = txQuota,
                sprayMode = sprayMode,
            )

        var bundleBytes = Bpv7Parser.serialize(egressBundle)
        if (useBibe && bibeGateway != null) {
            log("INFO", "Encapsulating bundle ${record.bundleId} in a BIBE tunnel via gateway $bibeGateway")
            val outerBundle =
                BibeCodec.buildBibeOuterBundle(
                    innerBundleBytes = bundleBytes,
                    innerBundleId = record.bundleId,
                    bibeGateway = bibeGateway,
                    localNodeBase = routingConfig.localNodeBase,
                    creationTimeMillis = nowMs,
                    sequenceNumber = outboxRepository.nextSequenceNumber(),
                    lifetimeMs = record.lifetimeMs,
                    hopCount = egressHopCount,
                )
            bundleBytes = Bpv7Parser.serialize(outerBundle)
        }
        return OutgoingBatchItem(
            record = record,
            bundleBytes = bundleBytes,
            profile = profile,
            retain = retain,
            deliveredPeerEid = deliveredPeerEid,
            keepQuota = keepQuota,
            localMeshData = meshData,
        )
    }

    private suspend fun markItemAcknowledged(
        item: OutgoingBatchItem,
        channelLabel: String,
        onAnySuccess: () -> Unit,
    ) {
        if (!item.retain) {
            bundleRecordDao.updateState(item.record.bundleId, BundleState.DELIVERED)
            log("INFO", "Bundle ${item.record.bundleId} acknowledged via $channelLabel! State updated to ${BundleState.DELIVERED}")
        } else {
            val existingPeers =
                item.record.deliveredPeersCsv
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toMutableList()
            val peerEid = item.deliveredPeerEid
            if (!peerEid.isNullOrBlank() && existingPeers.none { MeshRoutingEngine.isSameNode(it, peerEid) }) {
                existingPeers.add(peerEid)
            }
            val updatedCsv = existingPeers.joinToString(",")
            val keepQ = item.keepQuota
            if (keepQ != null) {
                val updatedMesh =
                    item.localMeshData?.let { mesh ->
                        val rep = mesh.replicationControl
                        mesh.copy(
                            replicationControl =
                                ReplicationControl(
                                    quota = keepQ,
                                    mode = rep?.mode ?: item.record.sprayMode ?: MeshBlocks.SPRAY_MODE_BINARY,
                                    phase = MeshRoutingEngine.phaseForQuota(keepQ),
                                    generation = rep?.generation,
                                ),
                        )
                    }
                bundleRecordDao.updateSprayState(
                    id = item.record.bundleId,
                    sprayQuota = keepQ,
                    meshRoutingCbor = updatedMesh?.encodeCbor(),
                    deliveredPeersCsv = updatedCsv,
                )
                log("INFO", "Bundle ${item.record.bundleId} replicated via $channelLabel; local quota updated to L=$keepQ")
            } else {
                bundleRecordDao.updateDeliveredPeers(item.record.bundleId, updatedCsv)
                log("INFO", "Bundle ${item.record.bundleId} forwarded via $channelLabel (retained for additional hops)")
            }
        }
        onAnySuccess()
        onBundleUpdated()
    }

    private suspend fun dispatchFileClaGroup(
        targetAddress: String,
        items: List<OutgoingBatchItem>,
        onAnySuccess: () -> Unit,
    ): Boolean {
        val profileName = items.first().profile.name
        log("INFO", "Writing ${items.size} bundle(s) via FileCLA '$profileName' to TX")
        val namedBundles =
            items.map { item ->
                FileClaAdapter.NamedBundle(
                    bundleId = item.record.bundleId,
                    bundleBytes = item.bundleBytes,
                    onAcknowledged = {
                        markItemAcknowledged(item, "FileCLA '$profileName'", onAnySuccess)
                    },
                )
            }
        return fileClaAdapter.sendNamedBundles(targetAddress, profileName, namedBundles)
    }

    private suspend fun dispatchAdapterGroup(
        triggerType: TriggerType,
        targetAddress: String,
        items: List<OutgoingBatchItem>,
        onAnySuccess: () -> Unit,
    ): Boolean {
        val targetName = if (triggerType == TriggerType.BLUETOOTH_ALWAYS) "bluetooth" else "tcpclv4"
        val adapter = adapters.find { it.name.lowercase() == targetName }
        if (adapter == null) {
            log("ERROR", "No adapter found for profile type $triggerType")
            return false
        }

        log("INFO", "Transmitting ${items.size} bundle(s) via ${adapter.name} to $targetAddress in single session")
        val bundlesPayload =
            items.map { item ->
                Pair<ByteArray, (suspend () -> Unit)?>(item.bundleBytes) {
                    markItemAcknowledged(item, adapter.name, onAnySuccess)
                }
            }
        return if (adapter is BluetoothClassicAdapter) {
            val mru = items.first().profile.csclMru
            adapter.sendBundlesWithMru(bundlesPayload, targetAddress, mru)
        } else {
            adapter.sendBundles(bundlesPayload, targetAddress)
        }
    }
}
