package io.github.loic_fejoz.dtn_android_messenger

import io.github.loic_fejoz.dtn_android_messenger.data.dao.AtlasHeardDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.ConvergenceProfileDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.RoutingRuleDao
import io.github.loic_fejoz.dtn_android_messenger.data.model.AtlasHeardEntry
import io.github.loic_fejoz.dtn_android_messenger.data.model.ConvergenceProfile
import io.github.loic_fejoz.dtn_android_messenger.data.model.RoutingRule
import io.github.loic_fejoz.dtn_android_messenger.data.model.TriggerType
import io.github.loic_fejoz.dtn_android_messenger.protocol.AtlasProtocol
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bundle
import io.github.loic_fejoz.dtn_android_messenger.protocol.Eid
import io.github.loic_fejoz.dtn_android_messenger.protocol.PayloadBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.PreviousNodeBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.PrimaryBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebBlock
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebData
import io.github.loic_fejoz.dtn_android_messenger.protocol.TrebHopEntry
import io.github.loic_fejoz.dtn_android_messenger.service.AtlasDirectoryService
import io.github.loic_fejoz.dtn_android_messenger.service.MeshRoutingEngine
import io.github.loic_fejoz.dtn_android_messenger.util.PreferencesHelper
import io.github.loic_fejoz.dtn_android_messenger.util.TimeProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AtlasDirectoryServiceTest {
    private var nowMs = 1_700_000_000_000L
    private val timeProvider =
        object : TimeProvider {
            override fun currentTimeMillis(): Long = nowMs
        }

    private fun createService(): Pair<AtlasDirectoryService, MutableMap<String, AtlasHeardEntry>> {
        val heardMap = linkedMapOf<String, AtlasHeardEntry>()
        val fakeHeardDao =
            object : AtlasHeardDao {
                override fun getAll(): Flow<List<AtlasHeardEntry>> = flowOf(heardMap.values.toList())

                override suspend fun getAllList(): List<AtlasHeardEntry> =
                    heardMap.values.sortedByDescending { it.lastSeenMs }

                override suspend fun getRecentSince(minLastSeenMs: Long): List<AtlasHeardEntry> =
                    heardMap.values.filter { it.lastSeenMs >= minLastSeenMs }.sortedByDescending { it.lastSeenMs }

                override suspend fun getEntry(
                    claName: String,
                    callsignUpper: String,
                ): AtlasHeardEntry? = heardMap["$claName|$callsignUpper"]

                override suspend fun insertOrReplace(entry: AtlasHeardEntry) {
                    heardMap["${entry.claName}|${entry.callsignUpper}"] = entry
                }

                override suspend fun deleteEntry(
                    claName: String,
                    callsignUpper: String,
                ) {
                    heardMap.remove("$claName|$callsignUpper")
                }

                override suspend fun pruneOlderThan(cutoffMs: Long) {
                    heardMap.entries.removeIf { it.value.lastSeenMs < cutoffMs }
                }

                override suspend fun pruneExcess(maxEntries: Int) {
                    val sorted = heardMap.entries.sortedByDescending { it.value.lastSeenMs }
                    if (sorted.size > maxEntries) {
                        sorted.drop(maxEntries).forEach { heardMap.remove(it.key) }
                    }
                }

                override suspend fun clearAll() {
                    heardMap.clear()
                }
            }

        val profiles =
            listOf(
                ConvergenceProfile("dtn://peer-1/", "bt0", TriggerType.BLUETOOTH_ALWAYS, "AA:BB:CC:DD:EE:01", claAliases = "BT,VHF"),
                ConvergenceProfile("dtn://secret/", "tcp-secret", TriggerType.PERIODIC_INTERNET, "10.0.0.99:5051"),
            )
        val fakeProfileDao =
            object : ConvergenceProfileDao {
                override fun getAll(): Flow<List<ConvergenceProfile>> = flowOf(profiles)

                override suspend fun getAllList(): List<ConvergenceProfile> = profiles

                override suspend fun insert(profile: ConvergenceProfile) {}

                override suspend fun delete(profile: ConvergenceProfile) {}

                override suspend fun deleteAll() {}
            }

        val rules = listOf(RoutingRule("dtn://secret/**", "dtn://secret/"), RoutingRule("dtn://dest/*", "dtn://peer-1/"))
        val fakeRuleDao =
            object : RoutingRuleDao {
                override fun getAll(): Flow<List<RoutingRule>> = flowOf(rules)

                override suspend fun getAllList(): List<RoutingRule> = rules

                override suspend fun insert(rule: RoutingRule) {}

                override suspend fun delete(rule: RoutingRule) {}

                override suspend fun deleteAll() {}
            }

        return Pair(AtlasDirectoryService(fakeHeardDao, fakeProfileDao, fakeRuleDao, timeProvider), heardMap)
    }

    private fun routingConfig() =
        MeshRoutingEngine.NodeRoutingConfig(
            localNodeBase = "dtn://local/",
            callsign = "F4JXQ",
            supportedAliases = setOf("WIDE", "BT"),
            trappedAliases = setOf("WIDE3"),
        )

    private fun atlasConfig(rateLimitSecs: Long = 30L) =
        PreferencesHelper.AtlasRuntimeConfig(
            enabled = true,
            grid = "JN18EU",
            rateLimitSecs = rateLimitSecs,
            exposeHeard = true,
            exposeAliases = true,
            exposeContacts = true,
            exposeRoutes = true,
            excludeHeard = listOf("dtn://secret/"),
            excludeContacts = listOf("secret"),
        )

    @Test
    fun testRecordHeardUpsertAndExclusions() =
        runBlocking {
            val (svc, _) = createService()
            svc.recordHeard("f4peer", "dtn://f4peer/", "Bluetooth", "bluetooth_cscl", AtlasProtocol.HeardSource.SESSION, verified = false)
            nowMs += 5000L
            svc.recordHeard("f4peer", null, "Bluetooth", "bluetooth_cscl", AtlasProtocol.HeardSource.SESSION, verified = true)
            svc.recordHeard("secret", "dtn://secret/", "tcp", "tcpclv4", AtlasProtocol.HeardSource.CONNECTED, verified = true)

            val localSnap = svc.buildSnapshot(routingConfig(), atlasConfig(), applyExclusions = false)
            assertEquals(2, localSnap.heard.size)
            assertEquals(2, localSnap.contacts.size)
            assertEquals(2L, localSnap.heard.first { it.callsign == "F4PEER" }.heardCount)
            assertTrue(localSnap.heard.first { it.callsign == "F4PEER" }.verified)

            val remoteSnap = svc.buildSnapshot(routingConfig(), atlasConfig(), applyExclusions = true)
            assertEquals(1, remoteSnap.heard.size)
            assertEquals("F4PEER", remoteSnap.heard[0].callsign)
            assertEquals(1, remoteSnap.contacts.size)
            assertEquals(1, remoteSnap.routes.size)
        }

    @Test
    fun testNodeLevelAndGlobalRateLimiting() {
        val (svc, _) = createService()
        val k1 = AtlasDirectoryService.extractNodeKey("dtn://Attacker/svc1")
        val k2 = AtlasDirectoryService.extractNodeKey("dtn://attacker/svc2")
        assertEquals(k1, k2)
        assertTrue(svc.checkAndRecordRateLimit(k1, 60L))
        assertFalse(svc.checkAndRecordRateLimit(k2, 60L), "Same node authority must be rate-limited")

        // Global cap = 30 replies per 60s
        val (svcGlobal, _) = createService()
        for (i in 0 until 30) {
            assertTrue(svcGlobal.checkAndRecordRateLimit("dtn://node-$i/", 0L))
        }
        assertFalse(svcGlobal.checkAndRecordRateLimit("dtn://node-overflow/", 0L))
    }

    @Test
    fun testHandleIncomingAtlasRequestFormatsAntiLoopAndTraceback() =
        runBlocking {
            val (svc, _) = createService()
            svc.recordHeard("F4PEER", "dtn://f4peer/", "Bluetooth", "bluetooth_cscl", AtlasProtocol.HeardSource.SESSION)

            // 1. CBOR request -> CBOR reply with reversed TREB path
            val reqBundle =
                Bundle(
                    primaryBlock =
                        PrimaryBlock(
                            destination = Eid("dtn://local/atlas"),
                            source = Eid("dtn://client/atlas"),
                            reportTo = Eid("dtn://client/atlas"),
                            creationTimestamp = Pair(1000L, 1L),
                            lifetimeMs = 120_000L,
                        ),
                    payloadBlock = PayloadBlock(data = AtlasProtocol.encodeCborRequest(AtlasProtocol.AtlasRequest(AtlasProtocol.AtlasQueryKind.HEARD))),
                    previousNodeBlock = PreviousNodeBlock(previousNodeEid = Eid("dtn://relay-2/")),
                    trebBlock =
                        TrebBlock(
                            data =
                                TrebData(
                                    listOf(
                                        TrebHopEntry("dtn://relay-1/"),
                                        TrebHopEntry("dtn://relay-2/"),
                                    ),
                                ),
                        ),
                )

            val cborPlan = svc.handleIncomingAtlasRequest(reqBundle, "dtn://local/atlas", routingConfig(), atlasConfig(rateLimitSecs = 0L))
            assertNotNull(cborPlan)
            assertEquals(AtlasProtocol.AtlasWireFormat.CBOR, cborPlan!!.format)
            assertEquals("dtn://relay-2/,dtn://relay-1/", cborPlan.aprsPath)
            assertTrue(cborPlan.attachEmptyTreb)
            val decodedSnap = AtlasProtocol.decodeCborResponse(cborPlan.payloadBytes)
            assertEquals("dtn://local/", decodedSnap.nodeEid)
            assertEquals(1, decodedSnap.heard.size)

            // 2. Incoming Atlas reply (CBOR or Text) MUST NOT trigger an auto-reply (anti-loop)
            val incomingCborReply = reqBundle.copy(payloadBlock = PayloadBlock(data = cborPlan.payloadBytes))
            assertNull(svc.handleIncomingAtlasRequest(incomingCborReply, "dtn://local/atlas", routingConfig(), atlasConfig(rateLimitSecs = 0L)))

            val incomingTextReply = reqBundle.copy(payloadBlock = PayloadBlock(data = "ATLAS v1 dtn://client/ - DIGI=0".toByteArray()))
            assertNull(svc.handleIncomingAtlasRequest(incomingTextReply, "dtn://local/atlas", routingConfig(), atlasConfig(rateLimitSecs = 0L)))

            // 3. Text request -> Text reply
            val textReq = reqBundle.copy(payloadBlock = PayloadBlock(data = "SUMMARY".toByteArray()))
            val textPlan = svc.handleIncomingAtlasRequest(textReq, "dtn://local/atlas", routingConfig(), atlasConfig(rateLimitSecs = 0L))
            assertNotNull(textPlan)
            assertEquals(AtlasProtocol.AtlasWireFormat.TEXT, textPlan!!.format)
            assertTrue(String(textPlan.payloadBytes).startsWith("ATLAS v1 dtn://local/ F4JXQ"))
        }
}
