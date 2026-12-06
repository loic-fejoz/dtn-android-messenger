package io.github.loic_fejoz.dtn_android_messenger

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.upokecenter.cbor.CBORObject
import io.github.loic_fejoz.dtn_android_messenger.cla.ConvergenceLayerAdapter
import io.github.loic_fejoz.dtn_android_messenger.cla.FileClaAdapter
import io.github.loic_fejoz.dtn_android_messenger.data.dao.BpsecKeyDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.BundleRecordDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.ConvergenceProfileDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.LocalServiceDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.RoutingRuleDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.SystemLogDao
import io.github.loic_fejoz.dtn_android_messenger.data.model.BpsecKey
import io.github.loic_fejoz.dtn_android_messenger.data.model.BpsecStatus
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleRecord
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleState
import io.github.loic_fejoz.dtn_android_messenger.data.model.ConvergenceProfile
import io.github.loic_fejoz.dtn_android_messenger.data.model.LocalService
import io.github.loic_fejoz.dtn_android_messenger.data.model.RoutingRule
import io.github.loic_fejoz.dtn_android_messenger.data.model.SystemLog
import io.github.loic_fejoz.dtn_android_messenger.data.model.TriggerType
import io.github.loic_fejoz.dtn_android_messenger.data.repository.BundleOutboxRepository
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bpv7Parser
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingData
import io.github.loic_fejoz.dtn_android_messenger.protocol.ReplicationControl
import io.github.loic_fejoz.dtn_android_messenger.service.OutboxDispatcher
import io.github.loic_fejoz.dtn_android_messenger.util.PreferencesHelper
import io.github.loic_fejoz.dtn_android_messenger.util.TimeProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class OutboxDispatcherIntegrationTest {
    private lateinit var tempDir: File

    private val fakePrefs =
        object : SharedPreferences {
            private val map =
                mutableMapOf<String, Any?>(
                    "local_node_name" to "dtn://node-local",
                    PreferencesHelper.PREF_MAX_BUNDLE_SIZE_MB to 10,
                )

            override fun getAll(): MutableMap<String, *> = map

            override fun getString(
                key: String?,
                defValue: String?,
            ): String? = map[key] as? String ?: defValue

            override fun getStringSet(
                key: String?,
                defValues: MutableSet<String>?,
            ): MutableSet<String>? = defValues

            override fun getInt(
                key: String?,
                defValue: Int,
            ): Int = map[key] as? Int ?: defValue

            override fun getLong(
                key: String?,
                defValue: Long,
            ): Long = map[key] as? Long ?: defValue

            override fun getFloat(
                key: String?,
                defValue: Float,
            ): Float = defValue

            override fun getBoolean(
                key: String?,
                defValue: Boolean,
            ): Boolean = map[key] as? Boolean ?: defValue

            override fun contains(key: String?): Boolean = map.containsKey(key)

            override fun edit(): SharedPreferences.Editor =
                object : SharedPreferences.Editor {
                    override fun putString(
                        key: String?,
                        value: String?,
                    ): SharedPreferences.Editor = apply { if (key != null) map[key] = value }

                    override fun putStringSet(
                        key: String?,
                        values: MutableSet<String>?,
                    ): SharedPreferences.Editor = this

                    override fun putInt(
                        key: String?,
                        value: Int,
                    ): SharedPreferences.Editor = apply { if (key != null) map[key] = value }

                    override fun putLong(
                        key: String?,
                        value: Long,
                    ): SharedPreferences.Editor = apply { if (key != null) map[key] = value }

                    override fun putFloat(
                        key: String?,
                        value: Float,
                    ): SharedPreferences.Editor = this

                    override fun putBoolean(
                        key: String?,
                        value: Boolean,
                    ): SharedPreferences.Editor = apply { if (key != null) map[key] = value }

                    override fun remove(key: String?): SharedPreferences.Editor = apply { map.remove(key) }

                    override fun clear(): SharedPreferences.Editor = apply { map.clear() }

                    override fun apply() {}

                    override fun commit(): Boolean = true
                }

            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }

    @BeforeEach
    fun setUp() {
        tempDir = Files.createTempDirectory("outbox_test").toFile()
        PreferencesHelper.setSharedPreferencesForTesting(fakePrefs)
    }

    @AfterEach
    fun tearDown() {
        PreferencesHelper.setSharedPreferencesForTesting(null)
        tempDir.deleteRecursively()
    }

    @Test
    fun testSnwReplicationRetainsBundleAndUpdatesQuotaOnAck() =
        runBlocking {
            val payloadFile = File(tempDir, "snw.bin").apply { writeBytes("snw-body".toByteArray()) }
            val meshBytes =
                MeshRoutingData(
                    replicationControl = ReplicationControl(quota = 5, mode = MeshBlocks.SPRAY_MODE_BINARY, phase = MeshBlocks.SPRAY_PHASE_DISSEMINATE),
                ).encodeCbor()

            val records =
                mutableMapOf(
                    "b-snw" to
                        BundleRecord(
                            bundleId = "b-snw",
                            destinationEid = "dtn://final-dest/chat",
                            sourceEid = "dtn://node-local/chat",
                            creationTimestamp = 1_700_000_000_000L,
                            sequenceNumber = 1L,
                            lifetimeMs = 3_600_000L,
                            payloadFilePath = payloadFile.absolutePath,
                            state = BundleState.TRANSIT,
                            isRead = true,
                            bpsecStatus = BpsecStatus.UNVERIFIED,
                            hopCount = 0,
                            meshRoutingCbor = meshBytes,
                            sprayQuota = 5,
                            sprayMode = MeshBlocks.SPRAY_MODE_BINARY,
                        ),
                )

            val fakeBundleDao =
                object : BundleRecordDao {
                    override fun getAll(): Flow<List<BundleRecord>> = flowOf(records.values.toList())

                    override suspend fun insert(bundle: BundleRecord) {
                        records[bundle.bundleId] = bundle
                    }

                    override suspend fun insertIgnore(bundle: BundleRecord): Long = 1L

                    override suspend fun delete(bundle: BundleRecord) {
                        records.remove(bundle.bundleId)
                    }

                    override suspend fun getById(bundleId: String): BundleRecord? = records[bundleId]

                    override fun getByDestination(destEid: String): Flow<List<BundleRecord>> = flowOf(emptyList())

                    override suspend fun getByState(state: BundleState): List<BundleRecord> =
                        records.values.filter { it.state == state }

                    override suspend fun updateState(
                        id: String,
                        state: BundleState,
                    ) {
                        records[id]?.let { records[id] = it.copy(state = state) }
                    }

                    override suspend fun markAsRead(
                        id: String,
                        isRead: Boolean,
                    ) {}

                    override suspend fun markAllAsReadForDestination(destEid: String) {}

                    override fun getUnreadCount(serviceEid: String): Flow<Int> = flowOf(0)

                    override suspend fun getExpired(now: Long): List<BundleRecord> = emptyList()

                    override fun getLatestReceived(): Flow<BundleRecord?> = flowOf(null)

                    override suspend fun findDuplicate(
                        sourceEid: String,
                        creationTime: Long,
                        seqNo: Long,
                        fragmentOffset: Long,
                    ): BundleRecord? = null

                    override suspend fun updateSprayState(
                        id: String,
                        sprayQuota: Int?,
                        meshRoutingCbor: ByteArray?,
                        deliveredPeersCsv: String,
                    ) {
                        records[id]?.let {
                            records[id] =
                                it.copy(
                                    sprayQuota = sprayQuota,
                                    meshRoutingCbor = meshRoutingCbor,
                                    deliveredPeersCsv = deliveredPeersCsv,
                                )
                        }
                    }

                    override suspend fun updateDeliveredPeers(
                        id: String,
                        deliveredPeersCsv: String,
                    ) {
                        records[id]?.let { records[id] = it.copy(deliveredPeersCsv = deliveredPeersCsv) }
                    }
                }

            val relayProfile =
                ConvergenceProfile(
                    profileId = "dtn://relay-1/",
                    name = "dtn://relay-1/",
                    triggerType = TriggerType.PERIODIC_INTERNET,
                    targetAddress = "127.0.0.1:5051",
                )

            val fakeProfileDao =
                object : ConvergenceProfileDao {
                    override fun getAll(): Flow<List<ConvergenceProfile>> = flowOf(listOf(relayProfile))

                    override suspend fun getAllList(): List<ConvergenceProfile> = listOf(relayProfile)

                    override suspend fun insert(profile: ConvergenceProfile) {}

                    override suspend fun delete(profile: ConvergenceProfile) {}

                    override suspend fun deleteAll() {}
                }

            val fakeRuleDao =
                object : RoutingRuleDao {
                    override fun getAll(): Flow<List<RoutingRule>> = flowOf(emptyList())

                    override suspend fun getAllList(): List<RoutingRule> = emptyList()

                    override suspend fun insert(rule: RoutingRule) {}

                    override suspend fun delete(rule: RoutingRule) {}

                    override suspend fun deleteAll() {}
                }

            val fakeBpsecDao =
                object : BpsecKeyDao {
                    override fun getAll(): Flow<List<BpsecKey>> = flowOf(emptyList())

                    override suspend fun getAllList(): List<BpsecKey> = emptyList()

                    override suspend fun insert(key: BpsecKey) {}

                    override suspend fun delete(key: BpsecKey) {}

                    override suspend fun getByKeyId(nodeEid: String): BpsecKey? = null

                    override suspend fun deleteAll() {}
                }

            val fakeLocalServiceDao =
                object : LocalServiceDao {
                    override fun getAll(): Flow<List<LocalService>> = flowOf(emptyList())

                    override suspend fun getAllList(): List<LocalService> = emptyList()

                    override suspend fun insert(service: LocalService) {}

                    override suspend fun delete(service: LocalService) {}

                    override suspend fun getById(serviceEid: String): LocalService? = null

                    override suspend fun deleteAll() {}
                }

            val fakeLogDao =
                object : SystemLogDao {
                    override fun getAll(): Flow<List<SystemLog>> = flowOf(emptyList())

                    override fun getRecent(limit: Int): Flow<List<SystemLog>> = flowOf(emptyList())

                    override suspend fun insert(log: SystemLog) {}

                    override suspend fun clearAll() {}

                    override suspend fun deleteLogsOlderThan(cutoff: Long) {}

                    override suspend fun getOldestLogs(limit: Int): List<SystemLog> = emptyList()
                }

            val transmittedBundles = mutableListOf<ByteArray>()
            val fakeTcpAdapter =
                object : ConvergenceLayerAdapter {
                    override val name: String = "TCPCLv4"

                    override fun start(
                        scope: CoroutineScope,
                        listener: suspend (ByteArray) -> Boolean,
                    ) {}

                    override fun stop() {}

                    override suspend fun sendBundle(
                        bundleBytes: ByteArray,
                        targetAddress: String,
                        onAcknowledged: (suspend () -> Unit)?,
                    ): Boolean = sendBundles(listOf(Pair(bundleBytes, onAcknowledged)), targetAddress)

                    override suspend fun sendBundles(
                        bundles: List<Pair<ByteArray, (suspend () -> Unit)?>>,
                        targetAddress: String,
                    ): Boolean {
                        for ((bytes, ack) in bundles) {
                            transmittedBundles.add(bytes)
                            ack?.invoke()
                        }
                        return true
                    }
                }

            val fakeContext = ContextWrapper(null)
            val fixedTime =
                object : TimeProvider {
                    override fun currentTimeMillis(): Long = 1_700_000_010_000L
                }
            val dispatcher =
                OutboxDispatcher(
                    context = fakeContext,
                    bundleRecordDao = fakeBundleDao,
                    routingRuleDao = fakeRuleDao,
                    convergenceProfileDao = fakeProfileDao,
                    bpsecKeyDao = fakeBpsecDao,
                    localServiceDao = fakeLocalServiceDao,
                    outboxRepository = BundleOutboxRepository(fakeContext, fakeBundleDao, fixedTime),
                    timeProvider = fixedTime,
                    fileClaAdapter = FileClaAdapter(fakeContext, fakeLogDao),
                    adapters = listOf(fakeTcpAdapter),
                    log = { _, _ -> },
                    onBundleUpdated = {},
                )

            assertTrue(dispatcher.flushQueue())
            assertEquals(1, transmittedBundles.size)

            // Verify transmitted bundle has txQuota=2, PreviousNodeBlock, and PayloadBlock last
            val txBytes = transmittedBundles[0]
            val cborArr = CBORObject.DecodeFromBytes(txBytes)
            assertEquals(1, cborArr[cborArr.size() - 1][0].AsInt32(), "Payload block MUST be last")

            val parsedTx = Bpv7Parser.deserialize(txBytes)
            assertEquals("dtn://node-local/", parsedTx.previousNodeBlock?.previousNodeEid?.uri)
            assertEquals(2, parsedTx.meshRoutingBlock?.data?.replicationControl?.quota)
            // Transit record already had hopCount=0 from ingress; OutboxDispatcher MUST NOT double-increment it
            assertEquals(0, parsedTx.hopCountBlock?.hopCount)

            // Verify DB retained TRANSIT state with keepQuota=3 and deliveredPeersCsv="dtn://relay-1/"
            val updatedRecord = records["b-snw"]
            assertNotNull(updatedRecord)
            assertEquals(BundleState.TRANSIT, updatedRecord!!.state)
            assertEquals(3, updatedRecord.sprayQuota)
            assertEquals("dtn://relay-1/", updatedRecord.deliveredPeersCsv)
        }
}
