package io.github.loic_fejoz.dtn_android_messenger.data.dao

import androidx.room.*
import io.github.loic_fejoz.dtn_android_messenger.data.model.*
import kotlinx.coroutines.flow.Flow

@Dao
interface LocalServiceDao {
    @Query("SELECT * FROM local_services")
    fun getAll(): Flow<List<LocalService>>

    @Query("SELECT * FROM local_services")
    suspend fun getAllList(): List<LocalService>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(service: LocalService)

    @Delete
    suspend fun delete(service: LocalService)

    @Query("SELECT * FROM local_services WHERE serviceEid = :serviceEid")
    suspend fun getById(serviceEid: String): LocalService?

    @Query("DELETE FROM local_services")
    suspend fun deleteAll()
}

@Dao
interface BundleRecordDao {
    @Query("SELECT * FROM bundle_records ORDER BY creationTimestamp DESC")
    fun getAll(): Flow<List<BundleRecord>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(bundle: BundleRecord)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(bundle: BundleRecord): Long

    @Delete
    suspend fun delete(bundle: BundleRecord)

    @Query("SELECT * FROM bundle_records WHERE bundleId = :bundleId")
    suspend fun getById(bundleId: String): BundleRecord?

    @Query("SELECT * FROM bundle_records WHERE destinationEid = :destEid ORDER BY creationTimestamp DESC")
    fun getByDestination(destEid: String): Flow<List<BundleRecord>>

    @Query("SELECT * FROM bundle_records WHERE state = :state")
    suspend fun getByState(state: BundleState): List<BundleRecord>

    @Query("UPDATE bundle_records SET state = :state WHERE bundleId = :id")
    suspend fun updateState(
        id: String,
        state: BundleState,
    )

    @Query("UPDATE bundle_records SET isRead = :isRead WHERE bundleId = :id")
    suspend fun markAsRead(
        id: String,
        isRead: Boolean,
    )

    @Query("UPDATE bundle_records SET isRead = 1 WHERE destinationEid = :destEid AND isRead = 0")
    suspend fun markAllAsReadForDestination(destEid: String)

    @Query("SELECT COUNT(*) FROM bundle_records WHERE destinationEid = :serviceEid AND isRead = 0")
    fun getUnreadCount(serviceEid: String): Flow<Int>

    @Query("SELECT * FROM bundle_records WHERE (creationTimestamp + lifetimeMs) < :now")
    suspend fun getExpired(now: Long): List<BundleRecord>

    @Query("SELECT * FROM bundle_records WHERE state = 'RECEIVED' ORDER BY creationTimestamp DESC LIMIT 1")
    fun getLatestReceived(): Flow<BundleRecord?>

    @Query(
        "SELECT * FROM bundle_records WHERE sourceEid = :sourceEid AND creationTimestamp = :creationTime AND sequenceNumber = :seqNo AND fragmentOffset = :fragmentOffset LIMIT 1",
    )
    suspend fun findDuplicate(
        sourceEid: String,
        creationTime: Long,
        seqNo: Long,
        fragmentOffset: Long = 0L,
    ): BundleRecord?

    @Query(
        "UPDATE bundle_records SET sprayQuota = :sprayQuota, meshRoutingCbor = :meshRoutingCbor, deliveredPeersCsv = :deliveredPeersCsv WHERE bundleId = :id",
    )
    suspend fun updateSprayState(
        id: String,
        sprayQuota: Int?,
        meshRoutingCbor: ByteArray?,
        deliveredPeersCsv: String,
    )

    @Query("UPDATE bundle_records SET deliveredPeersCsv = :deliveredPeersCsv WHERE bundleId = :id")
    suspend fun updateDeliveredPeers(
        id: String,
        deliveredPeersCsv: String,
    )
}

@Dao
interface BundleFragmentDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(fragment: BundleFragment): Long

    @Query(
        "SELECT * FROM bundle_fragments WHERE sourceEid = :sourceEid AND creationTimestamp = :creationTime AND sequenceNumber = :seqNo ORDER BY fragmentOffset ASC",
    )
    suspend fun getFragmentsForBundle(
        sourceEid: String,
        creationTime: Long,
        seqNo: Long,
    ): List<BundleFragment>

    @Query(
        "DELETE FROM bundle_fragments WHERE sourceEid = :sourceEid AND creationTimestamp = :creationTime AND sequenceNumber = :seqNo",
    )
    suspend fun deleteFragmentsForBundle(
        sourceEid: String,
        creationTime: Long,
        seqNo: Long,
    )

    @Query("SELECT * FROM bundle_fragments WHERE (creationTimestamp + lifetimeMs) < :now")
    suspend fun getExpired(now: Long): List<BundleFragment>

    @Delete
    suspend fun delete(fragment: BundleFragment)
}

@Dao
interface RoutingRuleDao {
    @Query("SELECT * FROM routing_rules")
    fun getAll(): Flow<List<RoutingRule>>

    @Query("SELECT * FROM routing_rules")
    suspend fun getAllList(): List<RoutingRule>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rule: RoutingRule)

    @Delete
    suspend fun delete(rule: RoutingRule)

    @Query("DELETE FROM routing_rules")
    suspend fun deleteAll()
}

@Dao
interface ConvergenceProfileDao {
    @Query("SELECT * FROM convergence_profiles")
    fun getAll(): Flow<List<ConvergenceProfile>>

    @Query("SELECT * FROM convergence_profiles")
    suspend fun getAllList(): List<ConvergenceProfile>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: ConvergenceProfile)

    @Delete
    suspend fun delete(profile: ConvergenceProfile)

    @Query("DELETE FROM convergence_profiles")
    suspend fun deleteAll()
}

@Dao
interface BpsecKeyDao {
    @Query("SELECT * FROM bpsec_keys")
    fun getAll(): Flow<List<BpsecKey>>

    @Query("SELECT * FROM bpsec_keys")
    suspend fun getAllList(): List<BpsecKey>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(key: BpsecKey)

    @Delete
    suspend fun delete(key: BpsecKey)

    @Query("SELECT * FROM bpsec_keys WHERE nodeEid = :nodeEid")
    suspend fun getByKeyId(nodeEid: String): BpsecKey?

    @Query("DELETE FROM bpsec_keys")
    suspend fun deleteAll()
}

@Dao
interface SystemLogDao {
    @Query("SELECT * FROM system_logs ORDER BY timestamp DESC")
    fun getAll(): Flow<List<SystemLog>>

    @Query("SELECT * FROM system_logs ORDER BY timestamp DESC LIMIT :limit")
    fun getRecent(limit: Int = 500): Flow<List<SystemLog>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: SystemLog)

    @Query("DELETE FROM system_logs")
    suspend fun clearAll()

    @Query("DELETE FROM system_logs WHERE timestamp < :cutoff")
    suspend fun deleteLogsOlderThan(cutoff: Long)

    @Query("SELECT * FROM system_logs ORDER BY timestamp ASC LIMIT :limit")
    suspend fun getOldestLogs(limit: Int): List<SystemLog>
}

@Dao
interface SenmlEntryDao {
    @Query("SELECT * FROM senml_entries WHERE serviceEid = :serviceEid AND isDeleted = 0 ORDER BY displayOrder ASC, name ASC")
    fun getActiveEntries(serviceEid: String): Flow<List<SenmlEntry>>

    @Query("SELECT * FROM senml_entries WHERE serviceEid = :serviceEid AND isDeleted = 0 ORDER BY displayOrder ASC, name ASC")
    suspend fun getActiveEntriesList(serviceEid: String): List<SenmlEntry>

    @Query("SELECT * FROM senml_entries WHERE serviceEid = :serviceEid")
    suspend fun getAllEntriesForService(serviceEid: String): List<SenmlEntry>

    @Query("SELECT * FROM senml_entries")
    suspend fun getAllList(): List<SenmlEntry>

    @Query("SELECT * FROM senml_entries WHERE serviceEid = :serviceEid AND name = :name")
    suspend fun getEntry(
        serviceEid: String,
        name: String,
    ): SenmlEntry?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(entry: SenmlEntry)

    @Query("DELETE FROM senml_entries WHERE serviceEid = :serviceEid AND name = :name")
    suspend fun deleteEntry(
        serviceEid: String,
        name: String,
    )

    @Query("DELETE FROM senml_entries WHERE serviceEid = :serviceEid")
    suspend fun deleteAllForService(serviceEid: String)

    @Query("DELETE FROM senml_entries")
    suspend fun deleteAll()

    @Query("UPDATE senml_entries SET isDeleted = 1 WHERE serviceEid = :serviceEid AND name = :name")
    suspend fun markDeleted(
        serviceEid: String,
        name: String,
    )

    @Query("UPDATE senml_entries SET customLabel = :customLabel WHERE serviceEid = :serviceEid AND name = :name")
    suspend fun updateCustomLabel(
        serviceEid: String,
        name: String,
        customLabel: String?,
    )

    @Query("UPDATE senml_entries SET displayOrder = :order WHERE serviceEid = :serviceEid AND name = :name")
    suspend fun updateOrder(
        serviceEid: String,
        name: String,
        order: Int,
    )

    @Query("SELECT MAX(displayOrder) FROM senml_entries WHERE serviceEid = :serviceEid")
    suspend fun getMaxOrder(serviceEid: String): Int?
}

@Dao
interface AtlasHeardDao {
    @Query("SELECT * FROM atlas_heard ORDER BY lastSeenMs DESC")
    fun getAll(): Flow<List<AtlasHeardEntry>>

    @Query("SELECT * FROM atlas_heard ORDER BY lastSeenMs DESC")
    suspend fun getAllList(): List<AtlasHeardEntry>

    @Query("SELECT * FROM atlas_heard WHERE lastSeenMs >= :minLastSeenMs ORDER BY lastSeenMs DESC")
    suspend fun getRecentSince(minLastSeenMs: Long): List<AtlasHeardEntry>

    @Query("SELECT * FROM atlas_heard WHERE claName = :claName AND callsignUpper = :callsignUpper LIMIT 1")
    suspend fun getEntry(
        claName: String,
        callsignUpper: String,
    ): AtlasHeardEntry?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrReplace(entry: AtlasHeardEntry)

    @Query("DELETE FROM atlas_heard WHERE claName = :claName AND callsignUpper = :callsignUpper")
    suspend fun deleteEntry(
        claName: String,
        callsignUpper: String,
    )

    @Query("DELETE FROM atlas_heard WHERE lastSeenMs < :cutoffMs")
    suspend fun pruneOlderThan(cutoffMs: Long)

    @Query(
        """
        DELETE FROM atlas_heard
        WHERE rowid NOT IN (
            SELECT rowid FROM atlas_heard ORDER BY lastSeenMs DESC LIMIT :maxEntries
        )
        """,
    )
    suspend fun pruneExcess(maxEntries: Int)

    @Query("DELETE FROM atlas_heard")
    suspend fun clearAll()
}
