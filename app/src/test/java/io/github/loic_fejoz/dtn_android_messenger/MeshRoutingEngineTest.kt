package io.github.loic_fejoz.dtn_android_messenger

import io.github.loic_fejoz.dtn_android_messenger.data.model.BpsecStatus
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleRecord
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleState
import io.github.loic_fejoz.dtn_android_messenger.data.model.ConvergenceProfile
import io.github.loic_fejoz.dtn_android_messenger.data.model.LocalService
import io.github.loic_fejoz.dtn_android_messenger.data.model.RoutingRule
import io.github.loic_fejoz.dtn_android_messenger.data.model.TriggerType
import io.github.loic_fejoz.dtn_android_messenger.data.model.ViewerType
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
import io.github.loic_fejoz.dtn_android_messenger.protocol.ReplicationControl
import io.github.loic_fejoz.dtn_android_messenger.protocol.ScopedAlias
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrajectoryControl
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebData
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebHopEntry
import io.github.loic_fejoz.dtn_android_messenger.service.MeshRoutingEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MeshRoutingEngineTest {
    private fun peer(
        eid: String,
        aliases: String = "",
    ): MeshRoutingEngine.PeerCandidate =
        MeshRoutingEngine.PeerCandidate(
            nodeEid = eid,
            profile =
                ConvergenceProfile(
                    profileId = eid,
                    name = eid,
                    triggerType = TriggerType.BLUETOOTH_ALWAYS,
                    targetAddress = "00:11:22:33:44:55",
                    claAliases = aliases,
                ),
        )

    private fun baseConfig(
        localNode: String = "dtn://node-b/",
        callsign: String = "",
        supportedAliases: Set<String> = setOf("WIDE", "BT"),
        trappedAliases: Set<String> = setOf("WIDE3"),
    ) = MeshRoutingEngine.NodeRoutingConfig(
        localNodeBase = localNode,
        localServices = listOf(LocalService("dtn://node-b/chat", "Chat", ViewerType.CHAT)),
        callsign = callsign,
        supportedAliases = supportedAliases,
        trappedAliases = trappedAliases,
        recordTreb = true,
    )

    private fun recordFor(
        dest: String = "dtn://dest/chat",
        src: String = "dtn://src/chat",
        prev: String? = null,
        sprayQuota: Int? = null,
        sprayMode: Int? = null,
        deliveredCsv: String = "",
    ) = BundleRecord(
        bundleId = "id-1",
        destinationEid = dest,
        sourceEid = src,
        creationTimestamp = 1_700_000_000_000L,
        sequenceNumber = 1L,
        lifetimeMs = 3_600_000L,
        payloadFilePath = "/tmp/p.bin",
        state = BundleState.TRANSIT,
        isRead = true,
        bpsecStatus = BpsecStatus.UNVERIFIED,
        hopCount = 1,
        previousNodeEid = prev,
        sprayQuota = sprayQuota,
        sprayMode = sprayMode,
        deliveredPeersCsv = deliveredCsv,
    )

    @Test
    fun testPrecedenceDirectBeatsAprsAndSnw() {
        val mesh =
            MeshRoutingData(
                replicationControl = ReplicationControl(quota = 6, mode = MeshBlocks.SPRAY_MODE_BINARY),
                trajectoryControl = TrajectoryControl(MeshBlocks.parseAprsPath("dtn://relay-1/")),
            )
        val decision =
            MeshRoutingEngine.decideRoute(
                record = recordFor(dest = "dtn://dest/chat", sprayQuota = 6),
                meshData = mesh,
                trebData = null,
                config = baseConfig(),
                connectedPeers = listOf(peer("dtn://relay-1/"), peer("dtn://dest/")),
                staticRules = emptyList(),
            )
        assertTrue(decision is MeshRoutingEngine.RouteDecision.Forward)
        val fwd = decision as MeshRoutingEngine.RouteDecision.Forward
        assertEquals("dtn://dest/", fwd.peer.nodeEid)
        assertEquals(false, fwd.retain)
    }

    @Test
    fun testAprsStrictBeatsSnwWithoutSplittingQuota() {
        val mesh =
            MeshRoutingData(
                replicationControl = ReplicationControl(quota = 4, mode = MeshBlocks.SPRAY_MODE_BINARY),
                trajectoryControl = TrajectoryControl(MeshBlocks.parseAprsPath("dtn://relay-1/")),
            )
        val decision =
            MeshRoutingEngine.decideRoute(
                record = recordFor(dest = "dtn://dest/chat", sprayQuota = 4),
                meshData = mesh,
                trebData = null,
                config = baseConfig(),
                connectedPeers = listOf(peer("dtn://other/"), peer("dtn://relay-1/")),
                staticRules = emptyList(),
            )
        assertTrue(decision is MeshRoutingEngine.RouteDecision.Forward)
        val fwd = decision as MeshRoutingEngine.RouteDecision.Forward
        assertEquals("dtn://relay-1/", fwd.peer.nodeEid)
        assertEquals(false, fwd.retain)
    }

    @Test
    fun testAprsAliasMatchesClaAliasAndWaitsIfNoMatchingCla() {
        val mesh =
            MeshRoutingData(
                trajectoryControl = TrajectoryControl(MeshBlocks.parseAprsPath("BT2-2")),
            )
        // Only a peer without BT alias -> MUST WAIT (do not leak to SnW or static)
        val waitDecision =
            MeshRoutingEngine.decideRoute(
                record = recordFor(),
                meshData = mesh,
                trebData = null,
                config = baseConfig(),
                connectedPeers = listOf(peer("dtn://tcp-peer/", aliases = "TCP")),
                staticRules = listOf(RoutingRule("dtn://**", "dtn://tcp-peer/")),
            )
        assertTrue(waitDecision is MeshRoutingEngine.RouteDecision.Wait)

        // Peer with BT alias -> Forward(retain = true)
        val fwdDecision =
            MeshRoutingEngine.decideRoute(
                record = recordFor(),
                meshData = mesh,
                trebData = null,
                config = baseConfig(),
                connectedPeers = listOf(peer("dtn://tcp-peer/", aliases = "TCP"), peer("dtn://bt-peer/", aliases = "BT,VHF")),
                staticRules = emptyList(),
            )
        assertTrue(fwdDecision is MeshRoutingEngine.RouteDecision.Forward)
        val fwd = fwdDecision as MeshRoutingEngine.RouteDecision.Forward
        assertEquals("dtn://bt-peer/", fwd.peer.nodeEid)
        assertEquals(true, fwd.retain)
    }

    @Test
    fun testSprayAndWaitBinarySourceAndWaitPhase() {
        // Binary split L=5 -> tx=2, keep=3
        val bin =
            MeshRoutingEngine.decideRoute(
                record = recordFor(sprayQuota = 5, sprayMode = MeshBlocks.SPRAY_MODE_BINARY),
                meshData = null,
                trebData = null,
                config = baseConfig(),
                connectedPeers = listOf(peer("dtn://relay-1/")),
                staticRules = emptyList(),
            ) as MeshRoutingEngine.RouteDecision.ForwardReplicate
        assertEquals(2, bin.txQuota)
        assertEquals(3, bin.keepQuota)

        // Source split L=5 -> tx=1, keep=4
        val src =
            MeshRoutingEngine.decideRoute(
                record = recordFor(sprayQuota = 5, sprayMode = MeshBlocks.SPRAY_MODE_SOURCE),
                meshData = null,
                trebData = null,
                config = baseConfig(),
                connectedPeers = listOf(peer("dtn://relay-1/")),
                staticRules = emptyList(),
            ) as MeshRoutingEngine.RouteDecision.ForwardReplicate
        assertEquals(1, src.txQuota)
        assertEquals(4, src.keepQuota)

        // WAIT phase L=1 -> WAIT when destination not directly connected
        val wait =
            MeshRoutingEngine.decideRoute(
                record = recordFor(sprayQuota = 1, sprayMode = MeshBlocks.SPRAY_MODE_BINARY),
                meshData = null,
                trebData = null,
                config = baseConfig(),
                connectedPeers = listOf(peer("dtn://relay-1/")),
                staticRules = emptyList(),
            )
        assertTrue(wait is MeshRoutingEngine.RouteDecision.Wait)

        // Delivered peers & PreviousNode & TREB exclusion
        val excluded =
            MeshRoutingEngine.decideRoute(
                record = recordFor(prev = "dtn://prev/", sprayQuota = 4, deliveredCsv = "dtn://already/"),
                meshData = null,
                trebData = TrebData(listOf(TrebHopEntry("dtn://visited/"))),
                config = baseConfig(),
                connectedPeers = listOf(peer("dtn://prev/"), peer("dtn://already/"), peer("dtn://visited/")),
                staticRules = emptyList(),
            )
        assertTrue(excluded is MeshRoutingEngine.RouteDecision.Wait)
    }

    @Test
    fun testStaticFallbackWhenPlainBundle() {
        val decision =
            MeshRoutingEngine.decideRoute(
                record = recordFor(),
                meshData = null,
                trebData = null,
                config = baseConfig(),
                connectedPeers = listOf(peer("dtn://other/")),
                staticRules = listOf(RoutingRule("dtn://dest/*", "dtn://gateway/")),
            )
        assertTrue(decision is MeshRoutingEngine.RouteDecision.StaticFallback)
        assertEquals("dtn://gateway/", (decision as MeshRoutingEngine.RouteDecision.StaticFallback).nextHop)
    }

    @Test
    fun testIngressAprsFastForwardAndLoopGuards() {
        val nowMs = System.currentTimeMillis()
        val dtnNow = Bpv7Parser.toDtnTimeMillis(nowMs)

        // Fast-forward: path [A, node-b, C] arriving at node-b with activeHopIndex=0 -> marks node-b completed, advances to 2
        val bundle =
            Bundle(
                primaryBlock =
                    PrimaryBlock(
                        destination = Eid("dtn://dest/chat"),
                        source = Eid("dtn://src/chat"),
                        reportTo = Eid("dtn://src/chat"),
                        creationTimestamp = Pair(dtnNow, 1L),
                        lifetimeMs = 60_000L,
                    ),
                payloadBlock = PayloadBlock(data = "hi".toByteArray()),
                hopCountBlock = HopCountBlock(hopLimit = 10, hopCount = 1),
                meshRoutingBlock =
                    MeshRoutingBlock(
                        data =
                            MeshRoutingData(
                                trajectoryControl =
                                    TrajectoryControl(
                                        pathElements = MeshBlocks.parseAprsPath("dtn://node-a/,dtn://node-b/,dtn://node-c/"),
                                        activeHopIndex = 0,
                                    ),
                            ),
                    ),
            )
        val ingress = MeshRoutingEngine.evaluateIngress(bundle, isDuplicate = false, currentSystemTimeMs = nowMs, config = baseConfig())
        assertTrue(ingress is MeshRoutingEngine.IngressDecision.AcceptTransit)
        val transit = ingress as MeshRoutingEngine.IngressDecision.AcceptTransit
        assertEquals(2, transit.meshRoutingData?.trajectoryControl?.activeHopIndex)
        assertEquals(1, transit.trebData?.hops?.size)

        // Trapped alias WIDE3-3 -> Drop
        val trappedBundle =
            bundle.copy(
                meshRoutingBlock =
                    MeshRoutingBlock(
                        data = MeshRoutingData(trajectoryControl = TrajectoryControl(MeshBlocks.parseAprsPath("WIDE3-3"))),
                    ),
            )
        val trappedRes = MeshRoutingEngine.evaluateIngress(trappedBundle, false, nowMs, baseConfig())
        assertTrue(trappedRes is MeshRoutingEngine.IngressDecision.Drop)

        // Own packet received externally with Block 6 -> Drop
        val ownExternal =
            bundle.copy(
                primaryBlock = bundle.primaryBlock.copy(source = Eid("dtn://node-b/chat")),
                previousNodeBlock = PreviousNodeBlock(previousNodeEid = Eid("dtn://peer-x/")),
            )
        val ownRes = MeshRoutingEngine.evaluateIngress(ownExternal, false, nowMs, baseConfig())
        assertTrue(ownRes is MeshRoutingEngine.IngressDecision.Drop)

        // Already servicedBy us -> Drop
        val servicedBundle =
            bundle.copy(
                meshRoutingBlock =
                    MeshRoutingBlock(
                        data =
                            MeshRoutingData(
                                trajectoryControl =
                                    TrajectoryControl(
                                        pathElements = listOf(PathElement.Alias(ScopedAlias("BT", 2, 1, false, "dtn://node-b/"))),
                                        activeHopIndex = 0,
                                    ),
                            ),
                    ),
            )
        val servicedRes = MeshRoutingEngine.evaluateIngress(servicedBundle, false, nowMs, baseConfig())
        assertTrue(servicedRes is MeshRoutingEngine.IngressDecision.Drop)
    }

    @Test
    fun testTrebLoopDetection() {
        val nowMs = System.currentTimeMillis()
        val dtnNow = Bpv7Parser.toDtnTimeMillis(nowMs)
        val bundle =
            Bundle(
                primaryBlock =
                    PrimaryBlock(
                        destination = Eid("dtn://dest/chat"),
                        source = Eid("dtn://src/chat"),
                        reportTo = Eid("dtn://src/chat"),
                        creationTimestamp = Pair(dtnNow, 1L),
                        lifetimeMs = 60_000L,
                    ),
                payloadBlock = PayloadBlock(data = "loop".toByteArray()),
                trebBlock = TrebBlock(data = TrebData(listOf(TrebHopEntry("dtn://node-b/", 100L)))),
            )
        val res = MeshRoutingEngine.evaluateIngress(bundle, false, nowMs, baseConfig())
        assertTrue(res is MeshRoutingEngine.IngressDecision.Drop)
    }
}
