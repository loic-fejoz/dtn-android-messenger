package io.github.loic_fejoz.dtn_android_messenger.service

import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleRecord
import io.github.loic_fejoz.dtn_android_messenger.data.model.ConvergenceProfile
import io.github.loic_fejoz.dtn_android_messenger.data.model.LocalService
import io.github.loic_fejoz.dtn_android_messenger.data.model.RoutingRule
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bpv7Parser
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bundle
import io.github.loic_fejoz.dtn_android_messenger.protocol.Eid
import io.github.loic_fejoz.dtn_android_messenger.protocol.HopCountBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingData
import io.github.loic_fejoz.dtn_android_messenger.protocol.PathElement
import io.github.loic_fejoz.dtn_android_messenger.protocol.PreviousNodeBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.ReplicationControl
import io.github.loic_fejoz.dtn_android_messenger.protocol.ScopedAlias
import io.github.loic_fejoz.dtn_android_messenger.protocol.SprayPermitBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.StrictTarget
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrajectoryControl
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebData
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebHopEntry

/**
 * Pure-Kotlin implementation of `dtn-postmaster`'s default hybrid routing policy:
 * Direct -> APRS-like path (strict + n-N CLA alias) -> Spray-and-Wait -> Static fallback.
 */
object MeshRoutingEngine {
    data class NodeRoutingConfig(
        val localNodeBase: String,
        val localServices: List<LocalService> = emptyList(),
        val callsign: String = "",
        val supportedAliases: Set<String> = setOf("WIDE", "BT"),
        val trappedAliases: Set<String> = emptySet(),
        val recordTreb: Boolean = false,
    ) {
        val localAprsId: String
            get() = callsign.trim().ifEmpty { localNodeBase }
    }

    data class PeerCandidate(
        val nodeEid: String,
        val profile: ConvergenceProfile,
        val claAliases: Set<String> =
            profile.claAliases
                .split(',')
                .map { it.trim().uppercase() }
                .filter { it.isNotEmpty() }
                .toSet(),
    )

    sealed class IngressDecision {
        data class DeliverLocal(
            val matchedServices: List<LocalService>,
            val trebData: TrebData?,
        ) : IngressDecision()

        data class Drop(
            val reason: String,
            val alreadyInStorage: Boolean = false,
        ) : IngressDecision()

        data class AcceptTransit(
            val hopCount: Int,
            val hopLimit: Int,
            val previousNodeEid: String?,
            val meshRoutingData: MeshRoutingData?,
            val sprayQuota: Int?,
            val sprayMode: Int?,
            val trebData: TrebData?,
        ) : IngressDecision()
    }

    sealed class RouteDecision {
        data class Wait(val reason: String) : RouteDecision()

        data class Forward(
            val peer: PeerCandidate,
            val retain: Boolean = false,
            val reason: String,
        ) : RouteDecision()

        data class ForwardReplicate(
            val peer: PeerCandidate,
            val txQuota: Int,
            val keepQuota: Int,
            val mode: Int,
            val reason: String,
        ) : RouteDecision()

        data class StaticFallback(
            val nextHop: String,
            val useBibe: Boolean,
            val bibeGateway: String?,
        ) : RouteDecision()
    }

    fun isSameNode(
        eidA: String,
        eidB: String,
    ): Boolean {
        if (eidA == eidB) return true
        if (eidA.startsWith("dtn://") && eidB.startsWith("dtn://")) {
            val nodeA = eidA.removePrefix("dtn://").substringBefore('/')
            val nodeB = eidB.removePrefix("dtn://").substringBefore('/')
            return nodeA.isNotEmpty() && nodeA.equals(nodeB, ignoreCase = true)
        }
        if (eidA.startsWith("ipn:") && eidB.startsWith("ipn:")) {
            val partsA = eidA.removePrefix("ipn:").split('.')
            val partsB = eidB.removePrefix("ipn:").split('.')
            return when {
                partsA.size == 3 && partsB.size == 3 -> partsA[0] == partsB[0] && partsA[1] == partsB[1]
                partsA.size == 2 && partsB.size == 2 -> partsA[0] == partsB[0]
                partsA.size == 3 && partsB.size == 2 -> partsA[0] == "0" && partsA[1] == partsB[0]
                partsA.size == 2 && partsB.size == 3 -> partsB[0] == "0" && partsA[0] == partsB[1]
                else -> false
            }
        }
        return false
    }

    fun strictTargetToEid(target: String): String =
        when {
            target.startsWith("dtn://") || target.startsWith("ipn:") -> target
            target.isNotEmpty() -> "dtn://${target.lowercase()}/"
            else -> ""
        }

    fun strictTargetMatchesPeer(
        target: String,
        peerEid: String,
    ): Boolean {
        val targetEid = strictTargetToEid(target)
        return targetEid.isNotEmpty() && isSameNode(targetEid, peerEid)
    }

    private fun isStrictMatch(
        elem: PathElement,
        config: NodeRoutingConfig,
    ): Boolean {
        if (elem !is PathElement.Strict) return false
        val target = elem.target.targetId
        if (target.isEmpty()) return false
        if (strictTargetMatchesPeer(target, config.localNodeBase)) return true
        if (config.localServices.any { strictTargetMatchesPeer(target, it.serviceEid) }) return true
        if (config.callsign.isNotBlank() && target.equals(config.callsign.trim(), ignoreCase = true)) return true
        return false
    }

    private fun findMatchingStrictHopIndex(
        traj: TrajectoryControl,
        config: NodeRoutingConfig,
    ): Int? {
        for (i in traj.activeHopIndex until traj.pathElements.size) {
            val elem = traj.pathElements[i]
            if (elem is PathElement.Strict && !elem.target.completed && isStrictMatch(elem, config)) {
                return i
            }
        }
        return null
    }

    private fun isValidNnAliasHop(alias: ScopedAlias): Boolean =
        alias.maxCount in 1..7 && alias.remainingCount in 1..alias.maxCount

    private fun isAliasSupported(
        scopeName: String,
        config: NodeRoutingConfig,
    ): Boolean = config.supportedAliases.any { it.equals(scopeName, ignoreCase = true) }

    private fun isTrappedAliasHop(
        alias: ScopedAlias,
        config: NodeRoutingConfig,
    ): Boolean {
        if (config.trappedAliases.any { it.equals(alias.scopeName, ignoreCase = true) }) return true
        if (alias.maxCount > 0) {
            val specific = "${alias.scopeName}${alias.maxCount}"
            if (config.trappedAliases.any { it.equals(specific, ignoreCase = true) }) return true
        }
        if (!alias.completed && !isValidNnAliasHop(alias)) return true
        return false
    }

    private fun isOwnPacket(
        sourceEid: String,
        config: NodeRoutingConfig,
    ): Boolean {
        if (isSameNode(sourceEid, config.localNodeBase)) return true
        if (config.localServices.any { isSameNode(sourceEid, it.serviceEid) }) return true
        if (config.callsign.isNotBlank() && sourceEid.equals(config.callsign.trim(), ignoreCase = true)) return true
        return false
    }

    private fun isAlreadyServicedByUs(
        traj: TrajectoryControl,
        config: NodeRoutingConfig,
    ): Boolean {
        val myId = config.localAprsId
        return traj.pathElements.any { elem ->
            elem is PathElement.Alias &&
                elem.alias.servicedBy?.equals(myId, ignoreCase = true) == true
        }
    }

    fun aprsExpectedStrictNextHop(
        traj: TrajectoryControl,
        config: NodeRoutingConfig,
    ): String? {
        val matchIdx = findMatchingStrictHopIndex(traj, config)
        if (matchIdx != null) {
            val next = traj.pathElements.getOrNull(matchIdx + 1)
            return (next as? PathElement.Strict)?.target?.targetId
        }
        val active = traj.pathElements.getOrNull(traj.activeHopIndex) ?: return null
        if (active is PathElement.Strict && !active.target.completed && !isStrictMatch(active, config)) {
            return active.target.targetId
        }
        if (active is PathElement.Alias &&
            active.alias.remainingCount <= 1 &&
            isAliasSupported(active.alias.scopeName, config)
        ) {
            val next = traj.pathElements.getOrNull(traj.activeHopIndex + 1)
            return (next as? PathElement.Strict)?.target?.targetId
        }
        return null
    }

    fun activeAprsAlias(traj: TrajectoryControl): String? {
        val active = traj.pathElements.getOrNull(traj.activeHopIndex) ?: return null
        if (active is PathElement.Alias && !active.alias.completed && active.alias.remainingCount > 0) {
            return active.alias.scopeName
        }
        return null
    }

    fun evaluateIngress(
        bundle: Bundle,
        isDuplicate: Boolean,
        currentSystemTimeMs: Long,
        config: NodeRoutingConfig,
    ): IngressDecision {
        if (isDuplicate) {
            return IngressDecision.Drop("Duplicate bundle", alreadyInStorage = true)
        }

        val primary = bundle.primaryBlock
        val (isLocal, matchedServices) =
            RoutingPolicy.isLocalDestination(
                destinationEid = primary.destination.uri,
                localNodeBase = config.localNodeBase,
                localServices = config.localServices,
            )

        val existingTreb = bundle.trebBlock?.data
        if (isLocal) {
            return IngressDecision.DeliverLocal(matchedServices, existingTreb)
        }

        val creationSystemTimeMs = Bpv7Parser.fromDtnTimeMillis(primary.creationTimestamp.first)
        if ((creationSystemTimeMs + primary.lifetimeMs) < currentSystemTimeMs) {
            return IngressDecision.Drop("Bundle lifetime expired upon arrival")
        }

        val hopLimit = bundle.hopCountBlock?.hopLimit ?: 64
        val hopCount = bundle.hopCountBlock?.hopCount ?: 0
        if (hopCount + 1 >= hopLimit) {
            return IngressDecision.Drop("Hop limit exceeded ($hopCount/$hopLimit)")
        }

        // Loop / storm / APRS trap detection
        if (existingTreb != null && existingTreb.hops.any { isSameNode(it.nodeEid, config.localNodeBase) }) {
            return IngressDecision.Drop("TREB loop detected: local node already in visited hops")
        }

        val existingMesh = bundle.meshRoutingBlock?.data
        val traj = existingMesh?.trajectoryControl
        if (traj != null) {
            val activeHop = traj.pathElements.getOrNull(traj.activeHopIndex)
            if (activeHop is PathElement.Alias && isTrappedAliasHop(activeHop.alias, config)) {
                return IngressDecision.Drop("APRS trapped or invalid n-N alias: ${activeHop.alias.scopeName}")
            }
            val externallyReceived =
                bundle.previousNodeBlock != null || (existingTreb?.hops?.isNotEmpty() == true)
            if (externallyReceived && isOwnPacket(primary.source.uri, config)) {
                return IngressDecision.Drop("APRS own packet received externally")
            }
            if (isAlreadyServicedByUs(traj, config)) {
                return IngressDecision.Drop("APRS alias already serviced by local node")
            }
        }

        // Mutate APRS trajectory if applicable
        val mutatedTraj = traj?.let { mutateTrajectoryAtIngress(it, config) }
        val mutatedMesh =
            if (existingMesh != null) {
                existingMesh.copy(trajectoryControl = mutatedTraj)
            } else {
                null
            }

        val effectiveQuota =
            mutatedMesh?.replicationControl?.quota ?: bundle.sprayPermitBlock?.quota
        val effectiveMode =
            mutatedMesh?.replicationControl?.mode
                ?: if (bundle.sprayPermitBlock != null) MeshBlocks.SPRAY_MODE_BINARY else null

        val mutatedTreb =
            if (existingTreb != null || config.recordTreb) {
                val baseHops = existingTreb?.hops.orEmpty()
                val arrivalDtnMs = Bpv7Parser.toDtnTimeMillis(currentSystemTimeMs)
                TrebData(
                    baseHops +
                        TrebHopEntry(
                            nodeEid = config.localNodeBase,
                            arrivalTimeMs = arrivalDtnMs,
                        ),
                )
            } else {
                null
            }

        return IngressDecision.AcceptTransit(
            hopCount = hopCount + 1,
            hopLimit = hopLimit,
            previousNodeEid = bundle.previousNodeBlock?.previousNodeEid?.uri,
            meshRoutingData = mutatedMesh,
            sprayQuota = effectiveQuota,
            sprayMode = effectiveMode,
            trebData = mutatedTreb,
        )
    }

    private fun mutateTrajectoryAtIngress(
        traj: TrajectoryControl,
        config: NodeRoutingConfig,
    ): TrajectoryControl {
        val strictIdx = findMatchingStrictHopIndex(traj, config)
        if (strictIdx != null) {
            val updated = traj.pathElements.toMutableList()
            val elem = updated[strictIdx] as PathElement.Strict
            updated[strictIdx] = PathElement.Strict(elem.target.copy(completed = true))
            return traj.copy(pathElements = updated, activeHopIndex = strictIdx + 1)
        }

        val activeIdx = traj.activeHopIndex
        val active = traj.pathElements.getOrNull(activeIdx)
        if (active is PathElement.Alias &&
            isValidNnAliasHop(active.alias) &&
            isAliasSupported(active.alias.scopeName, config)
        ) {
            val updated = traj.pathElements.toMutableList()
            val newRem = (active.alias.remainingCount - 1).coerceAtLeast(0)
            val completed = newRem == 0
            updated[activeIdx] =
                PathElement.Alias(
                    active.alias.copy(
                        remainingCount = newRem,
                        completed = completed,
                        servicedBy = config.localAprsId,
                    ),
                )
            return traj.copy(
                pathElements = updated,
                activeHopIndex = if (completed) activeIdx + 1 else activeIdx,
            )
        }
        return traj
    }

    fun calculateSpraySplit(
        quota: Int,
        mode: Int,
    ): Pair<Int, Int> {
        val txQuota =
            if (mode == MeshBlocks.SPRAY_MODE_SOURCE) {
                1
            } else {
                quota / 2
            }
        val keepQuota = quota - txQuota
        return Pair(txQuota, keepQuota)
    }

    fun phaseForQuota(quota: Int): Int =
        if (quota <= 1) MeshBlocks.SPRAY_PHASE_WAIT else MeshBlocks.SPRAY_PHASE_DISSEMINATE

    fun decideRoute(
        record: BundleRecord,
        meshData: MeshRoutingData?,
        trebData: TrebData?,
        config: NodeRoutingConfig,
        connectedPeers: List<PeerCandidate>,
        staticRules: List<RoutingRule>,
    ): RouteDecision {
        // 1. Local destination guard: never leak outward
        val (isLocal, matchedServices) =
            RoutingPolicy.isLocalDestination(
                destinationEid = record.destinationEid,
                localNodeBase = config.localNodeBase,
                localServices = config.localServices,
            )
        val isBroadcastService = matchedServices.any { it.isBroadcast }
        if (isLocal && !isBroadcastService) {
            return RouteDecision.Wait("Destination belongs to local node")
        }

        val deliveredPeers =
            record.deliveredPeersCsv
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

        fun isAlreadyVisitedOrDelivered(peerEid: String): Boolean {
            if (!record.previousNodeEid.isNullOrBlank() && isSameNode(peerEid, record.previousNodeEid)) return true
            if (isSameNode(peerEid, record.sourceEid)) return true
            if (trebData != null && trebData.hops.any { isSameNode(peerEid, it.nodeEid) }) return true
            if (deliveredPeers.any { isSameNode(peerEid, it) }) return true
            return false
        }

        val nonLocalPeers = connectedPeers.filter { !isSameNode(it.nodeEid, config.localNodeBase) }

        // 2. Direct delivery when destination node is connected
        val directPeer = nonLocalPeers.firstOrNull { isSameNode(it.nodeEid, record.destinationEid) }
        if (directPeer != null) {
            return RouteDecision.Forward(
                peer = directPeer,
                retain = false,
                reason = "Direct delivery to connected destination ${directPeer.nodeEid}",
            )
        }

        val unvisitedPeers = nonLocalPeers.filter { !isAlreadyVisitedOrDelivered(it.nodeEid) }

        // 3. Active APRS strict next-hop (takes precedence over SnW without splitting L)
        val traj = meshData?.trajectoryControl
        if (traj != null) {
            val strictHop = aprsExpectedStrictNextHop(traj, config)
            if (!strictHop.isNullOrBlank()) {
                val strictPeer = unvisitedPeers.firstOrNull { strictTargetMatchesPeer(strictHop, it.nodeEid) }
                if (strictPeer != null) {
                    return RouteDecision.Forward(
                        peer = strictPeer,
                        retain = false,
                        reason = "APRS strict next-hop $strictHop -> ${strictPeer.nodeEid}",
                    )
                }
            }

            // 4. Active APRS CLA/band alias hop
            val alias = activeAprsAlias(traj)
            if (!alias.isNullOrBlank()) {
                val aliasPeer =
                    unvisitedPeers.firstOrNull { peer ->
                        peer.claAliases.any { it.equals(alias, ignoreCase = true) }
                    }
                return if (aliasPeer != null) {
                    RouteDecision.Forward(
                        peer = aliasPeer,
                        retain = true,
                        reason = "APRS alias $alias -> ${aliasPeer.nodeEid}",
                    )
                } else {
                    RouteDecision.Wait("Waiting for peer on CLA alias $alias")
                }
            }
        }

        // 5. Spray-and-Wait (L > 1)
        val quota = record.sprayQuota ?: meshData?.replicationControl?.quota
        val mode = record.sprayMode ?: meshData?.replicationControl?.mode ?: MeshBlocks.SPRAY_MODE_BINARY
        if (quota != null) {
            if (quota > 1 && unvisitedPeers.isNotEmpty()) {
                val targetPeer = unvisitedPeers.first()
                val (txQuota, keepQuota) = calculateSpraySplit(quota, mode)
                return RouteDecision.ForwardReplicate(
                    peer = targetPeer,
                    txQuota = txQuota,
                    keepQuota = keepQuota,
                    mode = mode,
                    reason = "Spray-and-Wait (mode=$mode, L=$quota -> tx=$txQuota, keep=$keepQuota)",
                )
            }
            // 6. Spray-and-Wait WAIT phase (L <= 1 or all relays already delivered)
            return RouteDecision.Wait("Spray-and-Wait WAIT phase (L=$quota, unvisited=${unvisitedPeers.size})")
        }

        // 7. Fallback to static routing rules
        var nextHop = RoutingPolicy.selectNextHop(record.destinationEid, staticRules)
        var useBibe = false
        var bibeGateway: String? = null
        if (nextHop.startsWith("bibe:")) {
            useBibe = true
            bibeGateway = nextHop.substring(5)
            nextHop = bibeGateway
        }
        return RouteDecision.StaticFallback(
            nextHop = nextHop,
            useBibe = useBibe,
            bibeGateway = bibeGateway,
        )
    }

    fun prepareEgressBundle(
        bundle: Bundle,
        localNodeBase: String,
        claInfo: String,
        currentDtnTimeMs: Long,
        recordTreb: Boolean,
        transmittedSprayQuota: Int? = null,
        sprayMode: Int? = null,
    ): Bundle {
        val prevNodeBlock =
            PreviousNodeBlock(
                blockNumber = bundle.previousNodeBlock?.blockNumber ?: MeshBlocks.BLOCK_TYPE_PREVIOUS_NODE,
                blockControlFlags = bundle.previousNodeBlock?.blockControlFlags ?: MeshBlocks.BLOCK_FLAG_MUST_REPLICATE,
                previousNodeEid = Eid(localNodeBase),
            )

        val updatedMeshBlock =
            if (transmittedSprayQuota != null) {
                val baseMesh = bundle.meshRoutingBlock?.data ?: MeshRoutingData()
                val baseRep = baseMesh.replicationControl
                val newRep =
                    ReplicationControl(
                        quota = transmittedSprayQuota,
                        mode = sprayMode ?: baseRep?.mode ?: MeshBlocks.SPRAY_MODE_BINARY,
                        phase = phaseForQuota(transmittedSprayQuota),
                        generation = baseRep?.generation,
                    )
                MeshRoutingBlock(
                    blockNumber = bundle.meshRoutingBlock?.blockNumber ?: MeshBlocks.BLOCK_TYPE_MESH_ROUTING,
                    blockControlFlags = bundle.meshRoutingBlock?.blockControlFlags ?: MeshBlocks.BLOCK_FLAG_MUST_REPLICATE,
                    data = baseMesh.copy(replicationControl = newRep),
                )
            } else {
                bundle.meshRoutingBlock
            }

        val updatedSprayPermitBlock =
            if (transmittedSprayQuota != null && bundle.sprayPermitBlock != null) {
                bundle.sprayPermitBlock.copy(quota = transmittedSprayQuota)
            } else {
                bundle.sprayPermitBlock
            }

        val updatedTrebBlock =
            if (bundle.trebBlock != null || recordTreb) {
                val existingHops = bundle.trebBlock?.data?.hops?.toMutableList() ?: mutableListOf()
                val last = existingHops.lastOrNull()
                if (last != null && isSameNode(last.nodeEid, localNodeBase) && last.departureTimeMs == null) {
                    existingHops[existingHops.lastIndex] =
                        last.copy(
                            departureTimeMs = currentDtnTimeMs,
                            claInfo = claInfo,
                        )
                } else {
                    existingHops.add(
                        TrebHopEntry(
                            nodeEid = localNodeBase,
                            departureTimeMs = currentDtnTimeMs,
                            claInfo = claInfo,
                        ),
                    )
                }
                TrebBlock(
                    blockNumber = bundle.trebBlock?.blockNumber ?: MeshBlocks.DEFAULT_BLOCK_TYPE_TREB,
                    blockControlFlags = bundle.trebBlock?.blockControlFlags ?: MeshBlocks.BLOCK_FLAG_MUST_REPLICATE,
                    data = TrebData(existingHops),
                )
            } else {
                null
            }

        val updatedHopCount =
            bundle.hopCountBlock ?: HopCountBlock(hopLimit = 64, hopCount = 1)

        return bundle.copy(
            hopCountBlock = updatedHopCount,
            previousNodeBlock = prevNodeBlock,
            sprayPermitBlock = updatedSprayPermitBlock,
            meshRoutingBlock = updatedMeshBlock,
            trebBlock = updatedTrebBlock,
        )
    }
}
