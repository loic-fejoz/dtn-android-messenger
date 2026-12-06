package io.github.loic_fejoz.dtn_android_messenger.protocol

import com.upokecenter.cbor.CBORObject
import com.upokecenter.cbor.CBORType

/**
 * BPv7 extension block codecs and APRS/Mesh routing helpers ported from
 * `dtnpm-core/src/mesh_blocks.rs`.
 */
object MeshBlocks {
    const val BLOCK_TYPE_PREVIOUS_NODE = 6
    const val BLOCK_TYPE_BUNDLE_AGE = 7
    const val BLOCK_TYPE_HOP_COUNT = 10
    const val BLOCK_TYPE_SPRAY_PERMIT = 194
    const val BLOCK_TYPE_MESH_ROUTING = 200
    const val DEFAULT_BLOCK_TYPE_TREB = 201

    const val BLOCK_FLAG_MUST_REPLICATE = 0x01L

    const val SPRAY_MODE_SOURCE = 1
    const val SPRAY_MODE_BINARY = 2

    const val SPRAY_PHASE_DISSEMINATE = 1
    const val SPRAY_PHASE_WAIT = 2

    const val MAX_CUSTOM_CBOR_BYTES = 256 * 1024

    fun encodeSprayPermit(quota: Int): ByteArray {
        require(quota >= 0) { "Spray permit quota must be non-negative" }
        return CBORObject.FromObject(quota.toLong()).EncodeToBytes()
    }

    fun decodeSprayPermit(bytes: ByteArray): Int {
        require(bytes.size <= MAX_CUSTOM_CBOR_BYTES) {
            "Spray permit payload exceeds $MAX_CUSTOM_CBOR_BYTES byte limit"
        }
        val obj = CBORObject.DecodeFromBytes(bytes)
        require(obj.isNumber && obj.AsInt64Value() in 0L..Int.MAX_VALUE.toLong()) {
            "Invalid Spray Permit CBOR: expected non-negative u32"
        }
        return obj.AsInt32()
    }

    /**
     * Parses a comma-separated APRS-like path specification into [PathElement] items.
     *
     * Recognizes New n-N Paradigm (`1 <= N <= n <= 7`):
     * - Standard: `<SCOPE><n>-<N>` where `<SCOPE>` ends with `[A-Za-z]` (e.g. `VHF2-2`, `WIDE1-1`).
     * - Hyphenated: `<SCOPE>-<n>-<N>` (e.g. `QO100-1-1`, `2G4-2-2`).
     * Callsigns with SSIDs (`F4JXQ-9`), legacy tokens, and URIs (`dtn://...`, `ipn:...`)
     * parse as [PathElement.Strict].
     */
    fun parseAprsPath(spec: String): List<PathElement> {
        val elements = mutableListOf<PathElement>()
        for (rawHop in spec.split(',')) {
            val hop = rawHop.trim()
            if (hop.isEmpty()) continue
            if (hop.startsWith("dtn://") || hop.startsWith("ipn:")) {
                elements.add(PathElement.Strict(StrictTarget(targetId = hop, completed = false)))
                continue
            }

            val parts = hop.split('-')
            if (parts.size == 2) {
                val left = parts[0]
                val right = parts[1]
                if (left.length >= 2 &&
                    left.all { it.isAsciiAlphanumeric() || it == '_' } &&
                    left.last().isAsciiDigit() &&
                    left[left.length - 2].isAsciiLetter() &&
                    right.isNotEmpty() &&
                    right.all { it.isAsciiDigit() }
                ) {
                    val n = left.last() - '0'
                    val remaining =
                        right.toIntOrNull()
                            ?: throw IllegalArgumentException("APRS New n-N alias '$hop' has invalid remaining hop count")
                    if (n !in 1..7 || remaining <= 0 || remaining > n) {
                        throw IllegalArgumentException("APRS New n-N alias '$hop' must satisfy 1 <= N <= n <= 7")
                    }
                    val scope = left.substring(0, left.length - 1).uppercase()
                    elements.add(
                        PathElement.Alias(
                            ScopedAlias(
                                scopeName = scope,
                                maxCount = n,
                                remainingCount = remaining,
                                completed = false,
                                servicedBy = null,
                            ),
                        ),
                    )
                    continue
                }
            } else if (parts.size == 3) {
                val (scope, nStr, remStr) = parts
                if (scope.isNotEmpty() &&
                    scope.all { it.isAsciiAlphanumeric() || it == '_' } &&
                    nStr.isNotEmpty() &&
                    nStr.all { it.isAsciiDigit() } &&
                    remStr.isNotEmpty() &&
                    remStr.all { it.isAsciiDigit() }
                ) {
                    val n =
                        nStr.toIntOrNull()
                            ?: throw IllegalArgumentException("APRS New n-N alias '$hop' has invalid max hop count")
                    val remaining =
                        remStr.toIntOrNull()
                            ?: throw IllegalArgumentException("APRS New n-N alias '$hop' has invalid remaining hop count")
                    if (n !in 1..7 || remaining <= 0 || remaining > n) {
                        throw IllegalArgumentException("APRS New n-N alias '$hop' must satisfy 1 <= N <= n <= 7")
                    }
                    elements.add(
                        PathElement.Alias(
                            ScopedAlias(
                                scopeName = scope.uppercase(),
                                maxCount = n,
                                remainingCount = remaining,
                                completed = false,
                                servicedBy = null,
                            ),
                        ),
                    )
                    continue
                }
            }

            elements.add(PathElement.Strict(StrictTarget(targetId = hop, completed = false)))
        }
        require(elements.isNotEmpty()) { "APRS path cannot be empty" }
        return elements
    }

    fun formatAprsPath(elements: List<PathElement>): String =
        elements.joinToString(",") { elem ->
            when (elem) {
                is PathElement.Strict -> {
                    if (elem.target.completed) "${elem.target.targetId}*" else elem.target.targetId
                }
                is PathElement.Alias -> {
                    val a = elem.alias
                    val base =
                        if (a.scopeName.lastOrNull()?.isAsciiDigit() == true) {
                            "${a.scopeName}-${a.maxCount}-${a.remainingCount}"
                        } else {
                            "${a.scopeName}${a.maxCount}-${a.remainingCount}"
                        }
                    if (a.completed) {
                        if (a.servicedBy != null) "$base*(${a.servicedBy})" else "$base*"
                    } else {
                        base
                    }
                }
            }
        }
}

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

private fun Char.isAsciiAlphanumeric(): Boolean = isAsciiDigit() || isAsciiLetter()

data class ReplicationControl(
    val quota: Int,
    val mode: Int? = null,
    val phase: Int? = null,
    val generation: Int? = null,
)

data class StrictTarget(
    val targetId: String,
    val completed: Boolean = false,
)

data class ScopedAlias(
    val scopeName: String,
    val maxCount: Int,
    val remainingCount: Int,
    val completed: Boolean = false,
    val servicedBy: String? = null,
)

sealed class PathElement {
    data class Strict(val target: StrictTarget) : PathElement()

    data class Alias(val alias: ScopedAlias) : PathElement()
}

data class TrajectoryControl(
    val pathElements: List<PathElement> = emptyList(),
    val activeHopIndex: Int = 0,
    val allowSubstitution: Boolean? = null,
)

data class SpatialScope(
    val latitude: Double,
    val longitude: Double,
    val radiusMeters: Long,
    val altitudeMeters: Double? = null,
)

data class MeshRoutingData(
    val legacyBridgeId: String? = null,
    val replicationControl: ReplicationControl? = null,
    val trajectoryControl: TrajectoryControl? = null,
    val opportunisticThreshold: Double? = null,
    val spatialScope: SpatialScope? = null,
) {
    fun encodeCbor(): ByteArray {
        val root = CBORObject.NewMap()
        legacyBridgeId?.let { id ->
            val asLong = id.toLongOrNull()
            if (asLong != null && asLong >= 0L) {
                root.Add(1, asLong)
            } else {
                root.Add(1, id)
            }
        }
        replicationControl?.let { rep ->
            val m = CBORObject.NewMap()
            m.Add(1, rep.quota.toLong())
            rep.mode?.let { m.Add(2, it.toLong()) }
            rep.phase?.let { m.Add(3, it.toLong()) }
            rep.generation?.let { m.Add(4, it.toLong()) }
            root.Add(2, m)
        }
        trajectoryControl?.let { traj ->
            val elems = CBORObject.NewArray()
            for (elem in traj.pathElements) {
                val em = CBORObject.NewMap()
                when (elem) {
                    is PathElement.Strict -> {
                        em.Add(1, 1)
                        em.Add(2, elem.target.targetId)
                        em.Add(3, elem.target.completed)
                    }
                    is PathElement.Alias -> {
                        em.Add(1, 2)
                        em.Add(2, elem.alias.scopeName)
                        em.Add(3, elem.alias.maxCount.toLong())
                        em.Add(4, elem.alias.remainingCount.toLong())
                        em.Add(5, elem.alias.completed)
                        elem.alias.servicedBy?.let { em.Add(6, it) }
                    }
                }
                elems.Add(em)
            }
            val tm = CBORObject.NewMap()
            tm.Add(1, elems)
            tm.Add(2, traj.activeHopIndex.toLong())
            traj.allowSubstitution?.let { tm.Add(3, it) }
            root.Add(3, tm)
        }
        opportunisticThreshold?.let { root.Add(4, it) }
        spatialScope?.let { scope ->
            val sm = CBORObject.NewMap()
            sm.Add(1, scope.latitude)
            sm.Add(2, scope.longitude)
            sm.Add(3, scope.radiusMeters)
            scope.altitudeMeters?.let { sm.Add(4, it) }
            root.Add(5, sm)
        }
        return root.EncodeToBytes()
    }

    companion object {
        fun decodeCbor(bytes: ByteArray): MeshRoutingData {
            require(bytes.size <= MeshBlocks.MAX_CUSTOM_CBOR_BYTES) {
                "Block 200 payload exceeds ${MeshBlocks.MAX_CUSTOM_CBOR_BYTES} byte limit"
            }
            val root = CBORObject.DecodeFromBytes(bytes)
            require(root.type == CBORType.Map) { "Block 200 root must be a CBOR map" }

            var legacyBridgeId: String? = null
            var replicationControl: ReplicationControl? = null
            var trajectoryControl: TrajectoryControl? = null
            var opportunisticThreshold: Double? = null
            var spatialScope: SpatialScope? = null

            for (key in root.keys) {
                val v = root[key]
                when {
                    key.matches(1, "legacy-bridge-id", "legacy_bridge_id") -> {
                        legacyBridgeId =
                            when {
                                v.isNumber -> v.AsInt64Value().toString()
                                v.type == CBORType.ByteString ->
                                    v.GetByteString().joinToString("") { "%02x".format(it) }
                                v.type == CBORType.TextString -> v.AsString()
                                else -> null
                            }
                    }
                    key.matches(2, "replication-control", "replication_control") -> {
                        replicationControl = decodeReplicationControl(v)
                    }
                    key.matches(3, "trajectory-control", "trajectory_control") -> {
                        trajectoryControl = decodeTrajectoryControl(v)
                    }
                    key.matches(4, "opportunistic-threshold", "opportunistic_threshold") -> {
                        if (v.isNumber) opportunisticThreshold = v.AsDouble()
                    }
                    key.matches(5, "spatial-scope", "spatial_scope") -> {
                        spatialScope = decodeSpatialScope(v)
                    }
                }
            }

            return MeshRoutingData(
                legacyBridgeId = legacyBridgeId,
                replicationControl = replicationControl,
                trajectoryControl = trajectoryControl,
                opportunisticThreshold = opportunisticThreshold,
                spatialScope = spatialScope,
            )
        }

        private fun decodeReplicationControl(v: CBORObject): ReplicationControl {
            require(v.type == CBORType.Map) { "replication-control must be a CBOR map" }
            var quota: Int? = null
            var mode: Int? = null
            var phase: Int? = null
            var generation: Int? = null
            for (k in v.keys) {
                val valObj = v[k]
                when {
                    k.matches(1, "quota") -> quota = valObj.asUintOrNull()?.toInt()
                    k.matches(2, "mode") -> mode = valObj.asUintOrNull()?.toInt()
                    k.matches(3, "phase") -> phase = valObj.asUintOrNull()?.toInt()
                    k.matches(4, "generation") -> generation = valObj.asUintOrNull()?.toInt()
                }
            }
            val resolvedQuota = requireNotNull(quota) { "replication-control missing required quota" }
            return ReplicationControl(quota = resolvedQuota, mode = mode, phase = phase, generation = generation)
        }

        private fun decodeTrajectoryControl(v: CBORObject): TrajectoryControl {
            require(v.type == CBORType.Map) { "trajectory-control must be a CBOR map" }
            val pathElements = mutableListOf<PathElement>()
            var activeHopIndex = 0
            var allowSubstitution: Boolean? = null
            for (k in v.keys) {
                val valObj = v[k]
                when {
                    k.matches(1, "path-elements", "path_elements") -> {
                        if (valObj.type == CBORType.Array) {
                            for (i in 0 until valObj.size()) {
                                pathElements.add(decodePathElement(valObj[i]))
                            }
                        }
                    }
                    k.matches(2, "active-hop-index", "active_hop_index") -> {
                        activeHopIndex = valObj.asUintOrNull()?.toInt() ?: 0
                    }
                    k.matches(3, "allow-substitution", "allow_substitution") -> {
                        if (valObj.type == CBORType.Boolean) {
                            allowSubstitution = valObj.AsBoolean()
                        }
                    }
                }
            }
            return TrajectoryControl(
                pathElements = pathElements,
                activeHopIndex = activeHopIndex,
                allowSubstitution = allowSubstitution,
            )
        }

        private fun decodePathElement(v: CBORObject): PathElement {
            require(v.type == CBORType.Map) { "path-element must be a CBOR map" }
            var targetType: Int? = null
            var targetId: String? = null
            var scopeName: String? = null
            var maxCount: Int? = null
            var remainingCount: Int? = null
            var completed: Boolean? = null
            var servicedBy: String? = null

            for (k in v.keys) {
                val valObj = v[k]
                when {
                    k.matches(1, "target-type", "target_type", "hop_kind") -> {
                        targetType = valObj.asUintOrNull()?.toInt()
                    }
                    k.matches(2) -> {
                        if (valObj.type == CBORType.TextString) {
                            val s = valObj.AsString()
                            targetId = s
                            scopeName = s
                        }
                    }
                    k.matchesText("target-id", "target_id", "node_identifier") -> {
                        if (valObj.type == CBORType.TextString) targetId = valObj.AsString()
                    }
                    k.matchesText("scope-name", "scope_name", "alias_name") -> {
                        if (valObj.type == CBORType.TextString) scopeName = valObj.AsString()
                    }
                    k.matches(3) -> {
                        when {
                            valObj.type == CBORType.Boolean -> completed = valObj.AsBoolean()
                            valObj.isNumber -> maxCount = valObj.asUintOrNull()?.toInt()
                        }
                    }
                    k.matchesText("max-count", "max_count") -> {
                        maxCount = valObj.asUintOrNull()?.toInt()
                    }
                    k.matches(4, "remaining-count", "remaining_count", "remaining_hops") -> {
                        remainingCount = valObj.asUintOrNull()?.toInt()
                    }
                    k.matches(5, "completed") -> {
                        if (valObj.type == CBORType.Boolean) completed = valObj.AsBoolean()
                    }
                    k.matches(6, "serviced-by", "serviced_by") -> {
                        if (valObj.type == CBORType.TextString) servicedBy = valObj.AsString()
                    }
                }
            }

            return if (targetType == 2 || (targetType == null && (remainingCount != null || maxCount != null))) {
                val rem = remainingCount ?: 0
                PathElement.Alias(
                    ScopedAlias(
                        scopeName = scopeName ?: "",
                        maxCount = maxCount ?: rem,
                        remainingCount = rem,
                        completed = completed ?: (rem == 0),
                        servicedBy = servicedBy,
                    ),
                )
            } else {
                PathElement.Strict(
                    StrictTarget(
                        targetId = targetId ?: "",
                        completed = completed ?: false,
                    ),
                )
            }
        }

        private fun decodeSpatialScope(v: CBORObject): SpatialScope {
            require(v.type == CBORType.Map) { "spatial-scope must be a CBOR map" }
            var latitude = 0.0
            var longitude = 0.0
            var radiusMeters = 0L
            var altitudeMeters: Double? = null
            for (k in v.keys) {
                val valObj = v[k]
                when {
                    k.matches(1, "latitude") -> if (valObj.isNumber) latitude = valObj.AsDouble()
                    k.matches(2, "longitude") -> if (valObj.isNumber) longitude = valObj.AsDouble()
                    k.matches(3, "radius-meters", "radius_meters") -> radiusMeters = valObj.asUintOrNull() ?: 0L
                    k.matches(4, "altitude-meters", "altitude_meters") -> if (valObj.isNumber) altitudeMeters = valObj.AsDouble()
                }
            }
            return SpatialScope(latitude, longitude, radiusMeters, altitudeMeters)
        }
    }
}

data class TrebHopEntry(
    val nodeEid: String,
    val arrivalTimeMs: Long? = null,
    val departureTimeMs: Long? = null,
    val claInfo: String? = null,
)

data class TrebData(
    val hops: List<TrebHopEntry> = emptyList(),
) {
    fun containsNode(nodeEid: String): Boolean = hops.any { it.nodeEid == nodeEid }

    fun encodeCbor(): ByteArray {
        val encodedHops = CBORObject.NewArray()
        for (hop in hops) {
            val m = CBORObject.NewMap()
            m.Add(1, hop.nodeEid)
            hop.arrivalTimeMs?.let { m.Add(2, it) }
            hop.departureTimeMs?.let { m.Add(3, it) }
            hop.claInfo?.let { m.Add(4, it) }
            encodedHops.Add(m)
        }
        val root = CBORObject.NewMap()
        root.Add(1, encodedHops)
        return root.EncodeToBytes()
    }

    companion object {
        fun decodeCbor(bytes: ByteArray): TrebData {
            require(bytes.size <= MeshBlocks.MAX_CUSTOM_CBOR_BYTES) {
                "TREB payload exceeds ${MeshBlocks.MAX_CUSTOM_CBOR_BYTES} byte limit"
            }
            val root = CBORObject.DecodeFromBytes(bytes)
            val rawHops: CBORObject? =
                when (root.type) {
                    CBORType.Array -> root
                    CBORType.Map -> {
                        var found: CBORObject? = null
                        for (k in root.keys) {
                            if (k.matches(1, "hops") && root[k].type == CBORType.Array) {
                                found = root[k]
                                break
                            }
                        }
                        found
                    }
                    else -> throw IllegalArgumentException("TREB root must be a CBOR map or array")
                }

            val hops = mutableListOf<TrebHopEntry>()
            if (rawHops != null) {
                for (i in 0 until rawHops.size()) {
                    val entry = rawHops[i]
                    when (entry.type) {
                        CBORType.Map -> {
                            var nodeEid = ""
                            var arrivalMs: Long? = null
                            var departureMs: Long? = null
                            var claInfo: String? = null
                            for (k in entry.keys) {
                                val valObj = entry[k]
                                when {
                                    k.matches(1, "node-eid", "node_eid") -> {
                                        if (valObj.type == CBORType.TextString) nodeEid = valObj.AsString()
                                    }
                                    k.matches(2, "arrival-time-ms", "arrival_time_ms") -> {
                                        arrivalMs = valObj.asUintOrNull()
                                    }
                                    k.matches(3, "departure-time-ms", "departure_time_ms") -> {
                                        departureMs = valObj.asUintOrNull()
                                    }
                                    k.matches(4, "cla-info", "cla_info") -> {
                                        if (valObj.type == CBORType.TextString) claInfo = valObj.AsString()
                                    }
                                }
                            }
                            if (nodeEid.isNotEmpty()) {
                                hops.add(TrebHopEntry(nodeEid, arrivalMs, departureMs, claInfo))
                            }
                        }
                        CBORType.Array -> {
                            if (entry.size() >= 1 && entry[0].type == CBORType.TextString) {
                                val nodeEid = entry[0].AsString()
                                val arrivalMs = if (entry.size() > 1) entry[1].asUintOrNull() else null
                                val departureMs = if (entry.size() > 2) entry[2].asUintOrNull() else null
                                val claInfo =
                                    if (entry.size() > 3 && entry[3].type == CBORType.TextString) {
                                        entry[3].AsString()
                                    } else {
                                        null
                                    }
                                hops.add(TrebHopEntry(nodeEid, arrivalMs, departureMs, claInfo))
                            }
                        }
                        else -> Unit
                    }
                }
            }
            return TrebData(hops)
        }
    }
}

private fun CBORObject.matches(
    intKey: Int,
    vararg textKeys: String,
): Boolean {
    if (this.isNumber && this.AsInt64Value() == intKey.toLong()) return true
    if (this.type == CBORType.TextString) {
        val s = this.AsString()
        return textKeys.any { it == s }
    }
    return false
}

private fun CBORObject.matchesText(vararg textKeys: String): Boolean {
    if (this.type != CBORType.TextString) return false
    val s = this.AsString()
    return textKeys.any { it == s }
}

private fun CBORObject.asUintOrNull(): Long? {
    if (!this.isNumber) return null
    val v = this.AsInt64Value()
    return if (v >= 0L) v else null
}
