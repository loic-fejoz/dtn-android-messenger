package io.github.loic_fejoz.dtn_android_messenger.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class ViewerType {
    CHAT,
    BUNDLE_LIST,
    MINIAPP,
    SENML_GRAPH,
    SENML_LAST,
    ATLAS,
}

@Entity(
    tableName = "senml_entries",
    primaryKeys = ["serviceEid", "name"],
)
data class SenmlEntry(
    val serviceEid: String,
    // Reconstructed full name (bn + n)
    val name: String,
    val customLabel: String? = null,
    val value: String,
    val unit: String,
    val timestamp: Long,
    val displayOrder: Int = 0,
    val isDeleted: Boolean = false,
)

enum class BundleState {
    RECEIVED,
    OUTBOX,
    TRANSIT,
    DELIVERED,
}

enum class BpsecStatus {
    VALID,
    INVALID,
    UNVERIFIED,
}

enum class TriggerType {
    WIFI_SSID,
    PERIODIC_INTERNET,
    BLUETOOTH_ALWAYS,
    FILE_CLA,
}

@Entity(tableName = "local_services")
data class LocalService(
    // ex: "dtn://my-node/chat"
    @PrimaryKey val serviceEid: String,
    val displayName: String,
    val viewerType: ViewerType,
    val notificationSoundUri: String? = null,
    val vibrationPatternJson: String? = null,
    val defaultDestinationEid: String? = null,
    val isBroadcast: Boolean = false,
    val isNotificationEnabled: Boolean = true,
)

@Entity(
    tableName = "bundle_records",
    indices = [
        Index(value = ["sourceEid", "creationTimestamp", "sequenceNumber", "fragmentOffset"], unique = true),
        Index(value = ["state"]),
        Index(value = ["destinationEid"]),
    ],
)
data class BundleRecord(
    // Hash or UUID of Primary Block
    @PrimaryKey val bundleId: String,
    val destinationEid: String,
    val sourceEid: String,
    val creationTimestamp: Long,
    val sequenceNumber: Long,
    val lifetimeMs: Long,
    // Path to raw payload file
    val payloadFilePath: String,
    val state: BundleState,
    val isRead: Boolean,
    val bpsecStatus: BpsecStatus,
    val hopCount: Int,
    val hopLimit: Int = 64,
    val fragmentOffset: Long = 0L,
    val totalApplicationDataLength: Long? = null,
    val previousNodeEid: String? = null,
    val meshRoutingCbor: ByteArray? = null,
    val sprayQuota: Int? = null,
    val sprayMode: Int? = null,
    val trebCbor: ByteArray? = null,
    val deliveredPeersCsv: String = "",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as BundleRecord
        if (bundleId != other.bundleId) return false
        if (destinationEid != other.destinationEid) return false
        if (sourceEid != other.sourceEid) return false
        if (creationTimestamp != other.creationTimestamp) return false
        if (sequenceNumber != other.sequenceNumber) return false
        if (lifetimeMs != other.lifetimeMs) return false
        if (payloadFilePath != other.payloadFilePath) return false
        if (state != other.state) return false
        if (isRead != other.isRead) return false
        if (bpsecStatus != other.bpsecStatus) return false
        if (hopCount != other.hopCount) return false
        if (hopLimit != other.hopLimit) return false
        if (fragmentOffset != other.fragmentOffset) return false
        if (totalApplicationDataLength != other.totalApplicationDataLength) return false
        if (previousNodeEid != other.previousNodeEid) return false
        if (meshRoutingCbor != null) {
            if (other.meshRoutingCbor == null || !meshRoutingCbor.contentEquals(other.meshRoutingCbor)) return false
        } else if (other.meshRoutingCbor != null) {
            return false
        }
        if (sprayQuota != other.sprayQuota) return false
        if (sprayMode != other.sprayMode) return false
        if (trebCbor != null) {
            if (other.trebCbor == null || !trebCbor.contentEquals(other.trebCbor)) return false
        } else if (other.trebCbor != null) {
            return false
        }
        if (deliveredPeersCsv != other.deliveredPeersCsv) return false
        return true
    }

    override fun hashCode(): Int {
        var result = bundleId.hashCode()
        result = 31 * result + destinationEid.hashCode()
        result = 31 * result + sourceEid.hashCode()
        result = 31 * result + creationTimestamp.hashCode()
        result = 31 * result + sequenceNumber.hashCode()
        result = 31 * result + lifetimeMs.hashCode()
        result = 31 * result + payloadFilePath.hashCode()
        result = 31 * result + state.hashCode()
        result = 31 * result + isRead.hashCode()
        result = 31 * result + bpsecStatus.hashCode()
        result = 31 * result + hopCount
        result = 31 * result + hopLimit
        result = 31 * result + fragmentOffset.hashCode()
        result = 31 * result + (totalApplicationDataLength?.hashCode() ?: 0)
        result = 31 * result + (previousNodeEid?.hashCode() ?: 0)
        result = 31 * result + (meshRoutingCbor?.contentHashCode() ?: 0)
        result = 31 * result + (sprayQuota ?: 0)
        result = 31 * result + (sprayMode ?: 0)
        result = 31 * result + (trebCbor?.contentHashCode() ?: 0)
        result = 31 * result + deliveredPeersCsv.hashCode()
        return result
    }

    companion object {
        // 48 hours default lifetime in milliseconds (RFC 9171)
        const val DEFAULT_LIFETIME_MS = 48L * 3600L * 1000L
    }
}

@Entity(
    tableName = "bundle_fragments",
    primaryKeys = ["sourceEid", "creationTimestamp", "sequenceNumber", "fragmentOffset"],
)
data class BundleFragment(
    val sourceEid: String,
    val creationTimestamp: Long,
    val sequenceNumber: Long,
    val fragmentOffset: Long,
    val totalApplicationDataLength: Long,
    val destinationEid: String,
    val lifetimeMs: Long,
    val payloadFilePath: String,
    val bpsecStatus: BpsecStatus,
    val hopCount: Int,
    val hopLimit: Int,
    val meshRoutingCbor: ByteArray? = null,
    val trebCbor: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as BundleFragment
        if (sourceEid != other.sourceEid) return false
        if (creationTimestamp != other.creationTimestamp) return false
        if (sequenceNumber != other.sequenceNumber) return false
        if (fragmentOffset != other.fragmentOffset) return false
        if (totalApplicationDataLength != other.totalApplicationDataLength) return false
        if (destinationEid != other.destinationEid) return false
        if (lifetimeMs != other.lifetimeMs) return false
        if (payloadFilePath != other.payloadFilePath) return false
        if (bpsecStatus != other.bpsecStatus) return false
        if (hopCount != other.hopCount) return false
        if (hopLimit != other.hopLimit) return false
        if (meshRoutingCbor != null) {
            if (other.meshRoutingCbor == null || !meshRoutingCbor.contentEquals(other.meshRoutingCbor)) return false
        } else if (other.meshRoutingCbor != null) {
            return false
        }
        if (trebCbor != null) {
            if (other.trebCbor == null || !trebCbor.contentEquals(other.trebCbor)) return false
        } else if (other.trebCbor != null) {
            return false
        }
        return true
    }

    override fun hashCode(): Int {
        var result = sourceEid.hashCode()
        result = 31 * result + creationTimestamp.hashCode()
        result = 31 * result + sequenceNumber.hashCode()
        result = 31 * result + fragmentOffset.hashCode()
        result = 31 * result + totalApplicationDataLength.hashCode()
        result = 31 * result + destinationEid.hashCode()
        result = 31 * result + lifetimeMs.hashCode()
        result = 31 * result + payloadFilePath.hashCode()
        result = 31 * result + bpsecStatus.hashCode()
        result = 31 * result + hopCount
        result = 31 * result + hopLimit
        result = 31 * result + (meshRoutingCbor?.contentHashCode() ?: 0)
        result = 31 * result + (trebCbor?.contentHashCode() ?: 0)
        return result
    }
}

@Entity(tableName = "routing_rules")
data class RoutingRule(
    // ex: "dtn://node-e/*"
    @PrimaryKey val destinationEidPattern: String,
    // ex: "dtn://node-b"
    val nextHopEid: String,
)

@Entity(tableName = "convergence_profiles")
data class ConvergenceProfile(
    @PrimaryKey val profileId: String,
    val name: String,
    val triggerType: TriggerType,
    // IP/Port, Bluetooth MAC, or SAF Tree URI (FILE_CLA)
    val targetAddress: String,
    // Wifi SSID, interval in mins, or poll interval in seconds (FILE_CLA)
    val triggerCondition: String? = null,
    val isPaused: Boolean = false,
    // Comma-separated CLA/band aliases for APRS scoped routing (e.g. "BT,VHF")
    val claAliases: String = "",
    // CSCL-02 Maximum Receive Unit for Bluetooth RFCOMM links
    val csclMru: Int = 16384,
)

@Entity(tableName = "bpsec_keys")
data class BpsecKey(
    // Remote node EID
    @PrimaryKey val nodeEid: String,
    // Shared HMAC key
    val secretKey: ByteArray,
    val algorithm: String = "HmacSHA256",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as BpsecKey
        if (nodeEid != other.nodeEid) return false
        if (!secretKey.contentEquals(other.secretKey)) return false
        if (algorithm != other.algorithm) return false
        return true
    }

    override fun hashCode(): Int {
        var result = nodeEid.hashCode()
        result = 31 * result + secretKey.contentHashCode()
        result = 31 * result + algorithm.hashCode()
        return result
    }
}

@Entity(tableName = "system_logs")
data class SystemLog(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    // INFO, WARN, ERROR
    val level: String,
    val message: String,
)

@Entity(
    tableName = "atlas_heard",
    primaryKeys = ["claName", "callsignUpper"],
    indices = [Index(value = ["lastSeenMs"])],
)
data class AtlasHeardEntry(
    val claName: String,
    val callsignUpper: String,
    val callsign: String,
    val nodeId: String? = null,
    val claType: String,
    val source: Int,
    val verified: Boolean = false,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val heardCount: Long = 1L,
    val snrDb: Float? = null,
    val freqHz: Long? = null,
    val bwHz: Int? = null,
    val grid: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val altM: Float? = null,
    val mode: String? = null,
)
