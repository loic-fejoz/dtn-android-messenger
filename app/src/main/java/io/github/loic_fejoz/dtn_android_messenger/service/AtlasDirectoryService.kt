package io.github.loic_fejoz.dtn_android_messenger.service

import io.github.loic_fejoz.dtn_android_messenger.data.dao.AtlasHeardDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.ConvergenceProfileDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.RoutingRuleDao
import io.github.loic_fejoz.dtn_android_messenger.data.model.AtlasHeardEntry
import io.github.loic_fejoz.dtn_android_messenger.data.model.TriggerType
import io.github.loic_fejoz.dtn_android_messenger.protocol.AtlasProtocol
import io.github.loic_fejoz.dtn_android_messenger.protocol.Bundle
import io.github.loic_fejoz.dtn_android_messenger.protocol.PathElement
import io.github.loic_fejoz.dtn_android_messenger.protocol.PrimaryBlock
import io.github.loic_fejoz.dtn_android_messenger.util.PreferencesHelper
import io.github.loic_fejoz.dtn_android_messenger.util.SystemTimeProvider
import io.github.loic_fejoz.dtn_android_messenger.util.TimeProvider
import java.util.Locale

/**
 * Composite Atlas directory & responder service for `dtn://<node>/atlas`.
 * Ported from `dtnpm-core/src/atlas.rs`, `heard_store.rs`, and `dtnpm/src/atlas_service.rs`.
 */
class AtlasDirectoryService(
    private val atlasHeardDao: AtlasHeardDao,
    private val convergenceProfileDao: ConvergenceProfileDao,
    private val routingRuleDao: RoutingRuleDao,
    private val timeProvider: TimeProvider = SystemTimeProvider,
) {
    companion object {
        private const val MAX_RATE_LIMIT_ENTRIES = 4096
        private const val GLOBAL_MAX_REPLIES_PER_MIN = 30
        private const val GLOBAL_RATE_WINDOW_MS = 60_000L
        private const val MAX_RETURN_TRAJECTORY_HOPS = 16
        private const val MIN_REPLY_LIFETIME_MS = 60_000L
        private const val MAX_REPLY_LIFETIME_MS = 3_600_000L

        fun extractNodeKey(eid: String): String {
            val trimmed = eid.trim()
            if (trimmed.startsWith("dtn://", ignoreCase = true)) {
                val host = trimmed.substring(6).substringBefore('/').trim().lowercase(Locale.US)
                if (host.isNotEmpty()) return "dtn://$host/"
            }
            if (trimmed.startsWith("ipn:", ignoreCase = true)) {
                val parts = trimmed.substring(4).split('.')
                return when (parts.size) {
                    3 -> "ipn:${parts[0]}.${parts[1]}.0"
                    2 -> "ipn:0.${parts[0]}.0"
                    else -> trimmed.lowercase(Locale.US)
                }
            }
            return trimmed.lowercase(Locale.US)
        }

        private fun extractEidAuthority(raw: String): String? {
            val low = raw.trim().lowercase(Locale.US)
            if (!low.startsWith("dtn://")) return null
            val host = low.removePrefix("dtn://").substringBefore('/').trim().trimEnd('*').trim()
            return host.takeIf { it.isNotEmpty() }
        }

        private fun isExcludedTarget(
            primary: String,
            secondary: String?,
            exclusions: List<String>,
        ): Boolean {
            if (exclusions.isEmpty()) return false
            val pLow = primary.trim().lowercase(Locale.US)
            val pAuth = extractEidAuthority(pLow)
            val sLow = secondary?.trim()?.lowercase(Locale.US)
            val sAuth = sLow?.let(::extractEidAuthority)
            return exclusions.any { ex ->
                val exAuth = extractEidAuthority(ex)
                ex == pLow ||
                    sLow == ex ||
                    pAuth == ex ||
                    sAuth == ex ||
                    (exAuth != null && (exAuth == pLow || exAuth == sLow || exAuth == pAuth || exAuth == sAuth))
            }
        }
    }

    data class AtlasReplyPlan(
        val destinationEid: String,
        val sourceEid: String,
        val payloadBytes: ByteArray,
        val lifetimeMs: Long,
        val aprsPath: String?,
        val attachEmptyTreb: Boolean,
        val format: AtlasProtocol.AtlasWireFormat,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false
            other as AtlasReplyPlan
            return destinationEid == other.destinationEid &&
                sourceEid == other.sourceEid &&
                payloadBytes.contentEquals(other.payloadBytes) &&
                lifetimeMs == other.lifetimeMs &&
                aprsPath == other.aprsPath &&
                attachEmptyTreb == other.attachEmptyTreb &&
                format == other.format
        }

        override fun hashCode(): Int {
            var result = destinationEid.hashCode()
            result = 31 * result + sourceEid.hashCode()
            result = 31 * result + payloadBytes.contentHashCode()
            result = 31 * result + lifetimeMs.hashCode()
            result = 31 * result + (aprsPath?.hashCode() ?: 0)
            result = 31 * result + attachEmptyTreb.hashCode()
            result = 31 * result + format.hashCode()
            return result
        }
    }

    private val rateLock = Any()
    private val perNodeLastReplyMs = HashMap<String, Long>()
    private val globalRecentRepliesMs = ArrayDeque<Long>()

    fun checkAndRecordRateLimit(
        nodeKey: String,
        rateLimitSecs: Long,
    ): Boolean {
        val nowMs = timeProvider.currentTimeMillis()
        synchronized(rateLock) {
            while (globalRecentRepliesMs.isNotEmpty() &&
                (nowMs - globalRecentRepliesMs.first()) >= GLOBAL_RATE_WINDOW_MS
            ) {
                globalRecentRepliesMs.removeFirst()
            }
            if (globalRecentRepliesMs.size >= GLOBAL_MAX_REPLIES_PER_MIN) {
                return false
            }

            if (rateLimitSecs > 0L) {
                val windowMs = rateLimitSecs * 1000L
                val lastMs = perNodeLastReplyMs[nodeKey]
                if (lastMs != null && (nowMs - lastMs) < windowMs) {
                    return false
                }
                if (perNodeLastReplyMs.size >= MAX_RATE_LIMIT_ENTRIES && !perNodeLastReplyMs.containsKey(nodeKey)) {
                    val iter = perNodeLastReplyMs.entries.iterator()
                    while (iter.hasNext()) {
                        if ((nowMs - iter.next().value) >= windowMs) {
                            iter.remove()
                        }
                    }
                    if (perNodeLastReplyMs.size >= MAX_RATE_LIMIT_ENTRIES) {
                        val oldestKey = perNodeLastReplyMs.minByOrNull { it.value }?.key
                        if (oldestKey != null) perNodeLastReplyMs.remove(oldestKey)
                    }
                }
                perNodeLastReplyMs[nodeKey] = nowMs
            }

            globalRecentRepliesMs.addLast(nowMs)
            return true
        }
    }

    suspend fun recordHeard(
        callsign: String,
        nodeId: String?,
        claName: String,
        claType: String,
        source: AtlasProtocol.HeardSource,
        verified: Boolean = false,
        maxEntries: Int = 512,
    ) {
        val cleanCall = AtlasProtocol.sanitizeTextToken(callsign).take(64)
        if (cleanCall.isEmpty()) return
        val callUpper = cleanCall.uppercase(Locale.US)
        val cleanCla = AtlasProtocol.sanitizeTextToken(claName).ifEmpty { claType }.take(64)
        val cleanType = AtlasProtocol.sanitizeTextToken(claType).ifEmpty { "unknown" }.take(32)
        val cleanNodeId = nodeId?.let { AtlasProtocol.sanitizeTextToken(it) }?.takeIf { it.isNotEmpty() }?.take(255)
        val nowMs = timeProvider.currentTimeMillis()

        val existing = atlasHeardDao.getEntry(cleanCla, callUpper)
        val merged =
            if (existing != null) {
                existing.copy(
                    callsign = callUpper,
                    nodeId = cleanNodeId ?: existing.nodeId,
                    claType = cleanType,
                    source = source.code,
                    verified = existing.verified || verified,
                    lastSeenMs = nowMs,
                    heardCount = existing.heardCount + 1L,
                )
            } else {
                AtlasHeardEntry(
                    claName = cleanCla,
                    callsignUpper = callUpper,
                    callsign = callUpper,
                    nodeId = cleanNodeId,
                    claType = cleanType,
                    source = source.code,
                    verified = verified,
                    firstSeenMs = nowMs,
                    lastSeenMs = nowMs,
                    heardCount = 1L,
                )
            }
        atlasHeardDao.insertOrReplace(merged)
        atlasHeardDao.pruneExcess(maxEntries.coerceIn(16, 65_536))
    }

    suspend fun pruneExpiredHeard(ttlSecs: Long) {
        val cutoffMs = timeProvider.currentTimeMillis() - (ttlSecs.coerceIn(60L, 365L * 86_400L) * 1000L)
        atlasHeardDao.pruneOlderThan(cutoffMs)
    }

    suspend fun buildSnapshot(
        routingConfig: MeshRoutingEngine.NodeRoutingConfig,
        atlasConfig: PreferencesHelper.AtlasRuntimeConfig,
        applyExclusions: Boolean,
        maxAgeSecs: Long? = null,
    ): AtlasProtocol.AtlasSnapshot {
        val nowMs = timeProvider.currentTimeMillis()
        val effectiveMaxAge =
            if (applyExclusions) {
                minOf(maxAgeSecs ?: atlasConfig.heardTtlSecs, atlasConfig.heardTtlSecs)
            } else {
                maxAgeSecs
            }

        val heard =
            if (!applyExclusions || atlasConfig.exposeHeard) {
                val rows =
                    if (effectiveMaxAge != null) {
                        atlasHeardDao.getRecentSince(nowMs - (effectiveMaxAge * 1000L))
                    } else {
                        atlasHeardDao.getAllList()
                    }
                rows.filter { row ->
                    !applyExclusions ||
                        !isExcludedTarget(row.callsign, row.nodeId, atlasConfig.excludeHeard)
                }.map { row ->
                    AtlasProtocol.HeardObservation(
                        callsign = row.callsign,
                        nodeId = row.nodeId,
                        claName = row.claName,
                        claType = row.claType,
                        source = AtlasProtocol.HeardSource.fromCode(row.source),
                        verified = row.verified,
                        firstSeenMs = row.firstSeenMs,
                        lastSeenMs = row.lastSeenMs,
                        heardCount = row.heardCount,
                        snrDb = row.snrDb,
                        freqHz = row.freqHz,
                        bwHz = row.bwHz,
                        grid = row.grid,
                        lat = row.lat,
                        lon = row.lon,
                        altM = row.altM,
                        mode = row.mode,
                    )
                }
            } else {
                emptyList()
            }

        val profiles = convergenceProfileDao.getAllList()
        val contacts =
            if (!applyExclusions || atlasConfig.exposeContacts) {
                profiles
                    .filter { p ->
                        !applyExclusions ||
                            !isExcludedTarget(p.targetAddress, p.profileId, atlasConfig.excludeContacts)
                    }
                    .map { p ->
                        val schedKind =
                            when (p.triggerType) {
                                TriggerType.WIFI_SSID, TriggerType.BLUETOOTH_ALWAYS ->
                                    AtlasProtocol.AtlasContactSchedule.PERMANENT
                                TriggerType.PERIODIC_INTERNET, TriggerType.FILE_CLA ->
                                    AtlasProtocol.AtlasContactSchedule.RECURRING
                            }
                        AtlasProtocol.AtlasContact(
                            target = p.targetAddress,
                            nodeId = p.profileId.takeIf { it.startsWith("dtn://") || it.startsWith("ipn:") },
                            cla = p.name,
                            scheduleKind = schedKind,
                            scheduleExpr = p.triggerCondition?.takeIf { it.isNotBlank() },
                            state = if (p.isPaused) "paused" else "active",
                        )
                    }
            } else {
                emptyList()
            }

        val aliases =
            if (!applyExclusions || atlasConfig.exposeAliases) {
                val claAliases =
                    profiles.mapNotNull { p ->
                        val parsed =
                            p.claAliases.split(',').map { it.trim().uppercase(Locale.US) }.filter { it.isNotEmpty() }
                        if (parsed.isEmpty()) {
                            null
                        } else {
                            AtlasProtocol.AtlasClaAlias(
                                claName = p.name,
                                claType = p.triggerType.name.lowercase(Locale.US),
                                aliases = parsed,
                            )
                        }
                    }
                AtlasProtocol.AtlasAliasSection(
                    supportedAliases = routingConfig.supportedAliases.sorted(),
                    trappedAliases = routingConfig.trappedAliases.sorted(),
                    claAliases = claAliases,
                )
            } else {
                null
            }

        val routes =
            if (!applyExclusions || atlasConfig.exposeRoutes) {
                routingRuleDao.getAllList()
                    .filter { r ->
                        !applyExclusions ||
                            !isExcludedTarget(r.destinationEidPattern, r.nextHopEid, atlasConfig.excludeContacts)
                    }
                    .map { r ->
                        AtlasProtocol.AtlasRouteSummary(
                            pattern = r.destinationEidPattern,
                            nextHop = r.nextHopEid,
                            action = "via",
                        )
                    }
            } else {
                emptyList()
            }

        return AtlasProtocol.AtlasSnapshot(
            version = AtlasProtocol.ATLAS_PROTOCOL_VERSION,
            nodeEid = routingConfig.localNodeBase,
            callsign = routingConfig.callsign.trim().uppercase(Locale.US).takeIf { it.isNotEmpty() },
            generatedAtMs = nowMs,
            isDigipeater = routingConfig.supportedAliases.isNotEmpty(),
            grid = atlasConfig.grid,
            aliases = aliases,
            heard = heard,
            contacts = contacts,
            groups = emptyList(),
            routes = routes,
            truncated = false,
        )
    }

    fun deriveReplyAprsPath(
        bundle: Bundle,
        localNodeBase: String,
    ): String? {
        val destNode = bundle.primaryBlock.source.uri
        val candidates = mutableListOf<String>()

        // 1. Prefer TREB past hops (reversed)
        val trebHops = bundle.trebBlock?.data?.hops
        if (!trebHops.isNullOrEmpty()) {
            candidates.addAll(trebHops.asReversed().map { it.nodeEid })
        } else {
            // 2. Fall back to completed strict APRS hops (reversed)
            val traj = bundle.meshRoutingBlock?.data?.trajectoryControl
            if (traj != null) {
                val completedStrict =
                    traj.pathElements
                        .filterIsInstance<PathElement.Strict>()
                        .filter { it.target.completed }
                        .asReversed()
                        .map { it.target.targetId }
                candidates.addAll(completedStrict)
            }
        }

        // 3. Always consider PreviousNode (Block 6) if no relay list was found
        if (candidates.isEmpty()) {
            bundle.previousNodeBlock?.previousNodeEid?.uri?.let { candidates.add(it) }
        }

        val filtered = mutableListOf<String>()
        for (raw in candidates) {
            val eid = MeshRoutingEngine.strictTargetToEid(raw.trim())
            if (eid.isEmpty()) continue
            if (MeshRoutingEngine.isSameNode(eid, localNodeBase)) continue
            if (MeshRoutingEngine.isSameNode(eid, destNode)) continue
            if (filtered.none { MeshRoutingEngine.isSameNode(it, eid) }) {
                filtered.add(eid)
                if (filtered.size >= MAX_RETURN_TRAJECTORY_HOPS) break
            }
        }
        return filtered.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    suspend fun handleIncomingAtlasRequest(
        bundle: Bundle,
        localServiceEid: String,
        routingConfig: MeshRoutingEngine.NodeRoutingConfig,
        atlasConfig: PreferencesHelper.AtlasRuntimeConfig,
    ): AtlasReplyPlan? {
        if (!atlasConfig.enabled) return null

        val primary = bundle.primaryBlock
        val sourceEid = primary.source.uri
        if (sourceEid.equals("dtn:none", ignoreCase = true) ||
            (primary.bundleControlFlags and PrimaryBlock.FLAG_ADMIN_RECORD) != 0L
        ) {
            return null
        }
        if (MeshRoutingEngine.isSameNode(sourceEid, routingConfig.localNodeBase)) {
            return null
        }

        val payload = bundle.payloadBlock.data
        // Never auto-reply to incoming Atlas responses (anti-loop between client & responder).
        if (AtlasProtocol.isAtlasReplyPayload(payload)) {
            return null
        }

        val nodeKey = extractNodeKey(sourceEid)
        if (!checkAndRecordRateLimit(nodeKey, atlasConfig.rateLimitSecs)) {
            return null
        }

        val format = AtlasProtocol.detectWireFormat(payload)
        val replyPayload: ByteArray =
            if (payload.size > AtlasProtocol.MAX_ATLAS_REQUEST_BYTES) {
                if (format == AtlasProtocol.AtlasWireFormat.TEXT) {
                    "ERR Atlas request exceeds maximum size (${AtlasProtocol.MAX_ATLAS_REQUEST_BYTES} bytes)".toByteArray(Charsets.UTF_8)
                } else {
                    return null
                }
            } else {
                val reqResult =
                    runCatching {
                        if (format == AtlasProtocol.AtlasWireFormat.CBOR) {
                            AtlasProtocol.decodeCborRequest(payload)
                        } else {
                            val text =
                                AtlasProtocol.decodeStrictUtf8(payload)
                                    ?: throw IllegalArgumentException("Atlas text request must be valid UTF-8")
                            AtlasProtocol.parseTextRequest(text)
                        }
                    }

                val req =
                    reqResult.getOrElse { err ->
                        return if (format == AtlasProtocol.AtlasWireFormat.TEXT) {
                            val replyLifetime = primary.lifetimeMs.coerceIn(MIN_REPLY_LIFETIME_MS, MAX_REPLY_LIFETIME_MS)
                            AtlasReplyPlan(
                                destinationEid = sourceEid,
                                sourceEid = localServiceEid,
                                payloadBytes = "ERR ${err.message ?: "Invalid request"}".toByteArray(Charsets.UTF_8),
                                lifetimeMs = replyLifetime,
                                aprsPath = deriveReplyAprsPath(bundle, routingConfig.localNodeBase),
                                attachEmptyTreb = bundle.trebBlock != null,
                                format = AtlasProtocol.AtlasWireFormat.TEXT,
                            )
                        } else {
                            null
                        }
                    }

                if (req.kind == AtlasProtocol.AtlasQueryKind.HELP && format == AtlasProtocol.AtlasWireFormat.TEXT) {
                    AtlasProtocol.HELP_TEXT.toByteArray(Charsets.UTF_8)
                } else {
                    val snap =
                        buildSnapshot(
                            routingConfig = routingConfig,
                            atlasConfig = atlasConfig,
                            applyExclusions = true,
                            maxAgeSecs = req.maxAgeSec,
                        )
                    var filtered = AtlasProtocol.filterSnapshotForRequest(snap, req)
                    if (format == AtlasProtocol.AtlasWireFormat.TEXT) {
                        AtlasProtocol.formatTextResponse(filtered, req.kind, atlasConfig.maxReplyBytes)
                            .toByteArray(Charsets.UTF_8)
                    } else {
                        if (req.kind == AtlasProtocol.AtlasQueryKind.SUMMARY || req.kind == AtlasProtocol.AtlasQueryKind.HELP) {
                            filtered = filtered.copy(heard = emptyList(), contacts = emptyList(), routes = emptyList())
                        }
                        AtlasProtocol.encodeCborResponseBounded(filtered, atlasConfig.maxReplyBytes)
                    }
                }
            }

        val replyLifetime = primary.lifetimeMs.coerceIn(MIN_REPLY_LIFETIME_MS, MAX_REPLY_LIFETIME_MS)
        return AtlasReplyPlan(
            destinationEid = sourceEid,
            sourceEid = localServiceEid,
            payloadBytes = replyPayload,
            lifetimeMs = replyLifetime,
            aprsPath = deriveReplyAprsPath(bundle, routingConfig.localNodeBase),
            attachEmptyTreb = bundle.trebBlock != null,
            format = format,
        )
    }
}
