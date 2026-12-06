package io.github.loic_fejoz.dtn_android_messenger.protocol

import com.upokecenter.cbor.CBORObject
import com.upokecenter.cbor.CBORType
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Composite Atlas directory and wire protocol (`Text` / `CBOR`, never JSON)
 * for `dtn://<node>/atlas`, ported from `dtnpm-core/src/atlas.rs`.
 */
object AtlasProtocol {
    const val ATLAS_PROTOCOL_VERSION = 1
    const val MAX_ATLAS_REQUEST_BYTES = 512
    const val MAX_ATLAS_RESPONSE_BYTES = 65_536
    const val HELP_TEXT =
        "ATLAS v1 cmds: SUMMARY | HEARD [age] | ALIASES | CONTACTS | GROUPS | FIND <q> | ALL [age] | HELP"

    enum class AtlasWireFormat {
        TEXT,
        CBOR,
    }

    enum class AtlasQueryKind(val code: Int) {
        SUMMARY(0),
        HEARD(1),
        ALIASES(2),
        CONTACTS(3),
        GROUPS(4),
        FIND(5),
        ALL(6),
        HELP(7),
        ;

        companion object {
            fun fromCode(code: Int): AtlasQueryKind? = values().firstOrNull { it.code == code }
        }
    }

    enum class AtlasContactSchedule(val code: Int, val label: String) {
        PERMANENT(0, "permanent"),
        ONE_SHOT(1, "one_shot"),
        RECURRING(2, "recurring"),
        MANUAL(3, "manual"),
        ;

        companion object {
            fun fromCode(code: Int): AtlasContactSchedule =
                values().firstOrNull { it.code == code } ?: MANUAL
        }
    }

    enum class HeardSource(val code: Int, val label: String) {
        BEACON(0, "beacon"),
        PASSIVE_RF(1, "passive_rf"),
        SESSION(2, "session"),
        CONNECTED(3, "connected"),
        RADIANT_BEACON(4, "radiant_beacon"),
        ;

        companion object {
            fun fromCode(code: Int): HeardSource =
                values().firstOrNull { it.code == code } ?: PASSIVE_RF
        }
    }

    data class AtlasRequest(
        val kind: AtlasQueryKind = AtlasQueryKind.SUMMARY,
        val maxAgeSec: Long? = null,
        val filter: String? = null,
        val limit: Int? = null,
    )

    data class HeardObservation(
        val callsign: String,
        val nodeId: String? = null,
        val claName: String,
        val claType: String,
        val source: HeardSource,
        val verified: Boolean,
        val firstSeenMs: Long,
        val lastSeenMs: Long,
        val heardCount: Long,
        val snrDb: Float? = null,
        val freqHz: Long? = null,
        val bwHz: Int? = null,
        val grid: String? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        val altM: Float? = null,
        val mode: String? = null,
    )

    data class AtlasContact(
        val target: String,
        val nodeId: String? = null,
        val cla: String,
        val scheduleKind: AtlasContactSchedule,
        val scheduleExpr: String? = null,
        val state: String,
        val bandwidthBps: Long? = null,
        val delayUs: Int? = null,
    )

    data class AtlasClaAlias(
        val claName: String,
        val claType: String,
        val aliases: List<String>,
    )

    data class AtlasAliasSection(
        val supportedAliases: List<String> = emptyList(),
        val trappedAliases: List<String> = emptyList(),
        val claAliases: List<AtlasClaAlias> = emptyList(),
    )

    data class AtlasGroupSummary(
        val name: String,
        val memberCount: Int,
    )

    data class AtlasRouteSummary(
        val pattern: String,
        val nextHop: String? = null,
        val action: String = "via",
        val cla: String? = null,
    )

    data class AtlasSnapshot(
        val version: Int = ATLAS_PROTOCOL_VERSION,
        val nodeEid: String,
        val callsign: String? = null,
        val generatedAtMs: Long,
        val isDigipeater: Boolean = false,
        val grid: String? = null,
        val aliases: AtlasAliasSection? = null,
        val heard: List<HeardObservation> = emptyList(),
        val contacts: List<AtlasContact> = emptyList(),
        val groups: List<AtlasGroupSummary> = emptyList(),
        val routes: List<AtlasRouteSummary> = emptyList(),
        val truncated: Boolean = false,
    )

    fun detectWireFormat(payload: ByteArray): AtlasWireFormat {
        if (payload.isEmpty()) return AtlasWireFormat.TEXT
        val first = payload[0].toInt() and 0xFF
        return if (first in 0x80..0xBF) AtlasWireFormat.CBOR else AtlasWireFormat.TEXT
    }

    /**
     * Distinguishes incoming `/atlas` replies from incoming `/atlas` queries so a node
     * hosting both client and responder on `dtn://<node>/atlas` never auto-replies to a response.
     */
    fun isAtlasReplyPayload(payload: ByteArray): Boolean {
        if (payload.isEmpty()) return false
        return if (detectWireFormat(payload) == AtlasWireFormat.TEXT) {
            val text = decodeStrictUtf8(payload)?.trimStart() ?: return false
            text.startsWith("ATLAS v1 ") || text.startsWith("ERR ")
        } else {
            runCatching {
                val obj = CBORObject.DecodeFromBytes(payload)
                if (obj.type != CBORType.Map) return@runCatching false
                // In AtlasSnapshot CBOR, key 1 is `node_eid` (TextString).
                // In AtlasRequest CBOR, key 1 is `query_kind` (Integer 0..7).
                val key1 = obj[CBORObject.FromObject(1)]
                key1 != null && key1.type == CBORType.TextString
            }.getOrDefault(false)
        }
    }

    fun decodeStrictUtf8(bytes: ByteArray): String? =
        try {
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            null
        }

    fun sanitizeTextToken(raw: String): String =
        raw.filter { !it.isISOControl() || it == ' ' }.trim()

    fun sanitizeMultilineText(raw: String): String =
        raw.filter { !it.isISOControl() || it == '\n' || it == '\t' }

    fun parseDurationSecs(raw: String): Long? {
        val trimmed = raw.trim().lowercase(Locale.US)
        if (trimmed.isEmpty()) return null
        val unit = trimmed.last()
        val (numStr, mult) =
            when (unit) {
                's' -> trimmed.dropLast(1) to 1L
                'm' -> trimmed.dropLast(1) to 60L
                'h' -> trimmed.dropLast(1) to 3600L
                'd' -> trimmed.dropLast(1) to 86400L
                in '0'..'9' -> trimmed to 1L
                else -> return null
            }
        val num = numStr.trim().toLongOrNull() ?: return null
        if (num < 0L) return null
        return num * mult
    }

    fun formatDurationSecs(secs: Long): String {
        val s = secs.coerceAtLeast(0L)
        return when {
            s < 60L -> "${s}s"
            s < 3600L -> "${s / 60L}m"
            s < 86400L -> "${s / 3600L}h"
            else -> "${s / 86400L}d"
        }
    }

    fun parseTextRequest(input: String): AtlasRequest {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return AtlasRequest()
        val parts = trimmed.split(Regex("\\s+"))
        val cmd = parts[0].uppercase(Locale.US)
        val rest = parts.drop(1)

        return when (cmd) {
            "SUMMARY", "INFO" -> AtlasRequest(kind = AtlasQueryKind.SUMMARY)
            "HEARD" -> {
                val age =
                    if (rest.isNotEmpty()) {
                        val durStr = rest.joinToString(" ")
                        parseDurationSecs(durStr)
                            ?: throw IllegalArgumentException("Invalid duration '$durStr'")
                    } else {
                        null
                    }
                AtlasRequest(kind = AtlasQueryKind.HEARD, maxAgeSec = age)
            }
            "ALIASES", "ALIAS" -> AtlasRequest(kind = AtlasQueryKind.ALIASES)
            "CONTACTS", "PEERS" -> AtlasRequest(kind = AtlasQueryKind.CONTACTS)
            "GROUPS", "ANSRVR" -> AtlasRequest(kind = AtlasQueryKind.GROUPS)
            "FIND" -> {
                val q = rest.joinToString(" ").trim()
                require(q.isNotEmpty()) { "FIND requires a search term" }
                AtlasRequest(kind = AtlasQueryKind.FIND, filter = q)
            }
            "ALL" -> {
                val age =
                    if (rest.isNotEmpty()) {
                        val durStr = rest.joinToString(" ")
                        parseDurationSecs(durStr)
                            ?: throw IllegalArgumentException("Invalid duration '$durStr'")
                    } else {
                        null
                    }
                AtlasRequest(kind = AtlasQueryKind.ALL, maxAgeSec = age)
            }
            "HELP", "?" -> AtlasRequest(kind = AtlasQueryKind.HELP)
            else -> throw IllegalArgumentException("Unknown ATLAS command '$cmd'. Send HELP for available commands.")
        }
    }

    fun buildTextCommand(
        kind: AtlasQueryKind,
        maxAgeSec: Long? = null,
        filter: String? = null,
    ): String {
        val ageSuffix = maxAgeSec?.let { " ${it}s" } ?: ""
        return when (kind) {
            AtlasQueryKind.SUMMARY -> "SUMMARY"
            AtlasQueryKind.HEARD -> "HEARD$ageSuffix"
            AtlasQueryKind.ALIASES -> "ALIASES"
            AtlasQueryKind.CONTACTS -> "CONTACTS"
            AtlasQueryKind.GROUPS -> "GROUPS"
            AtlasQueryKind.FIND -> "FIND ${sanitizeTextToken(filter.orEmpty())}"
            AtlasQueryKind.ALL -> "ALL$ageSuffix"
            AtlasQueryKind.HELP -> "HELP"
        }
    }

    fun filterSnapshotForRequest(
        snap: AtlasSnapshot,
        req: AtlasRequest,
    ): AtlasSnapshot {
        val limit = req.limit?.coerceAtLeast(0)
        return when (req.kind) {
            AtlasQueryKind.SUMMARY, AtlasQueryKind.HELP ->
                snap.copy(
                    heard = if (limit != null) snap.heard.take(limit) else snap.heard,
                    contacts = if (limit != null) snap.contacts.take(limit) else snap.contacts,
                    groups = if (limit != null) snap.groups.take(limit) else snap.groups,
                    routes = emptyList(),
                )
            AtlasQueryKind.HEARD ->
                snap.copy(
                    aliases = null,
                    heard = if (limit != null) snap.heard.take(limit) else snap.heard,
                    contacts = emptyList(),
                    groups = emptyList(),
                    routes = emptyList(),
                )
            AtlasQueryKind.ALIASES ->
                snap.copy(
                    heard = emptyList(),
                    contacts = emptyList(),
                    groups = emptyList(),
                    routes = emptyList(),
                )
            AtlasQueryKind.CONTACTS ->
                snap.copy(
                    aliases = null,
                    heard = emptyList(),
                    contacts = if (limit != null) snap.contacts.take(limit) else snap.contacts,
                    groups = emptyList(),
                    routes = if (limit != null) snap.routes.take(limit) else snap.routes,
                )
            AtlasQueryKind.GROUPS ->
                snap.copy(
                    aliases = null,
                    heard = emptyList(),
                    contacts = emptyList(),
                    groups = if (limit != null) snap.groups.take(limit) else snap.groups,
                    routes = emptyList(),
                )
            AtlasQueryKind.FIND -> {
                val needle = req.filter.orEmpty().trim().lowercase(Locale.US)
                val filteredHeard =
                    snap.heard.filter { h ->
                        h.callsign.lowercase(Locale.US).contains(needle) ||
                            h.claName.lowercase(Locale.US).contains(needle) ||
                            h.nodeId?.lowercase(Locale.US)?.contains(needle) == true ||
                            h.grid?.lowercase(Locale.US)?.contains(needle) == true
                    }
                val filteredContacts =
                    snap.contacts.filter { c ->
                        c.target.lowercase(Locale.US).contains(needle) ||
                            c.cla.lowercase(Locale.US).contains(needle) ||
                            c.nodeId?.lowercase(Locale.US)?.contains(needle) == true
                    }
                val filteredGroups = snap.groups.filter { it.name.lowercase(Locale.US).contains(needle) }
                val filteredRoutes =
                    snap.routes.filter { r ->
                        r.pattern.lowercase(Locale.US).contains(needle) ||
                            r.nextHop?.lowercase(Locale.US)?.contains(needle) == true
                    }
                val filteredAliases =
                    snap.aliases?.let { al ->
                        AtlasAliasSection(
                            supportedAliases = al.supportedAliases.filter { it.lowercase(Locale.US).contains(needle) },
                            trappedAliases = al.trappedAliases.filter { it.lowercase(Locale.US).contains(needle) },
                            claAliases =
                                al.claAliases.filter { c ->
                                    c.claName.lowercase(Locale.US).contains(needle) ||
                                        c.aliases.any { it.lowercase(Locale.US).contains(needle) }
                                },
                        )
                    }
                snap.copy(
                    aliases = filteredAliases,
                    heard = if (limit != null) filteredHeard.take(limit) else filteredHeard,
                    contacts = if (limit != null) filteredContacts.take(limit) else filteredContacts,
                    groups = if (limit != null) filteredGroups.take(limit) else filteredGroups,
                    routes = if (limit != null) filteredRoutes.take(limit) else filteredRoutes,
                )
            }
            AtlasQueryKind.ALL ->
                snap.copy(
                    heard = if (limit != null) snap.heard.take(limit) else snap.heard,
                    contacts = if (limit != null) snap.contacts.take(limit) else snap.contacts,
                    groups = if (limit != null) snap.groups.take(limit) else snap.groups,
                    routes = if (limit != null) snap.routes.take(limit) else snap.routes,
                )
        }
    }

    fun formatTextResponse(
        snap: AtlasSnapshot,
        kind: AtlasQueryKind,
        maxBytes: Int,
    ): String {
        val lines = mutableListOf<String>()
        val callPart = snap.callsign?.let(::sanitizeTextToken)?.takeIf { it.isNotEmpty() } ?: "-"
        val digi = if (snap.isDigipeater) 1 else 0
        val gridPart = snap.grid?.let(::sanitizeTextToken)?.takeIf { it.isNotEmpty() }?.let { " GRID=$it" } ?: ""
        lines.add("ATLAS v1 ${sanitizeTextToken(snap.nodeEid)} $callPart DIGI=$digi$gridPart")

        if (kind == AtlasQueryKind.SUMMARY) {
            lines.add("COUNTS heard=${snap.heard.size} contacts=${snap.contacts.size} groups=${snap.groups.size}")
        }

        snap.aliases?.let { al ->
            if (al.supportedAliases.isNotEmpty()) {
                lines.add("ALIASES ${al.supportedAliases.joinToString(",") { sanitizeTextToken(it) }}")
            }
            if (al.trappedAliases.isNotEmpty()) {
                lines.add("TRAPPED ${al.trappedAliases.joinToString(",") { sanitizeTextToken(it) }}")
            }
            for (c in al.claAliases) {
                lines.add("CLA ${sanitizeTextToken(c.claName)} [${sanitizeTextToken(c.claType)}]: ${c.aliases.joinToString(",") { sanitizeTextToken(it) }}")
            }
        }

        if (snap.groups.isNotEmpty()) {
            lines.add("GROUPS: ${snap.groups.joinToString(" ") { "${sanitizeTextToken(it.name)}(${it.memberCount})" }}")
        }

        if (kind != AtlasQueryKind.SUMMARY && snap.heard.isNotEmpty()) {
            lines.add("HEARD (${snap.heard.size}):")
            val nowMs = snap.generatedAtMs
            for (h in snap.heard) {
                val ageSecs = ((nowMs - h.lastSeenMs).coerceAtLeast(0L)) / 1000L
                val ageStr = formatDurationSecs(ageSecs)
                val eid = h.nodeId?.let(::sanitizeTextToken)?.takeIf { it.isNotEmpty() } ?: "-"
                val extras = mutableListOf<String>()
                h.snrDb?.takeIf { it.isFinite() }?.let { extras.add(String.format(Locale.US, "snr=%.1f", it)) }
                h.freqHz?.let { extras.add("freq=$it") }
                h.grid?.let { extras.add("grid=${sanitizeTextToken(it)}") }
                h.bwHz?.let { extras.add("bw=$it") }
                extras.add("age=$ageStr")
                lines.add("${sanitizeTextToken(h.callsign)} $eid ${sanitizeTextToken(h.claName)} ${h.source.label} ${extras.joinToString(" ")}")
            }
        }

        if (kind != AtlasQueryKind.SUMMARY && snap.contacts.isNotEmpty()) {
            lines.add("CONTACTS (${snap.contacts.size}):")
            for (c in snap.contacts) {
                val nid = c.nodeId?.let(::sanitizeTextToken)?.takeIf { it.isNotEmpty() } ?: "-"
                val sched = c.scheduleExpr?.let(::sanitizeTextToken)?.takeIf { it.isNotEmpty() }?.let { " $it" } ?: ""
                lines.add("${sanitizeTextToken(c.target)} $nid ${sanitizeTextToken(c.cla)} ${c.scheduleKind.label} ${sanitizeTextToken(c.state)}$sched")
            }
        }

        if (snap.routes.isNotEmpty()) {
            lines.add("ROUTES (${snap.routes.size}):")
            for (r in snap.routes) {
                val hop = r.nextHop?.let(::sanitizeTextToken)?.takeIf { it.isNotEmpty() } ?: "-"
                lines.add("${sanitizeTextToken(r.pattern)} -> $hop (${sanitizeTextToken(r.action)})")
            }
        }

        return truncateTextReply(lines.joinToString("\n"), maxBytes)
    }

    private fun truncateTextReply(
        text: String,
        maxBytes: Int,
    ): String {
        val rawBytes = text.toByteArray(Charsets.UTF_8)
        if (rawBytes.size <= maxBytes) return text
        val marker = "\n[TRUNCATED]"
        val markerBytes = marker.toByteArray(Charsets.UTF_8)
        if (maxBytes <= markerBytes.size) {
            return truncateUtf8ToBytes(text, maxBytes)
        }
        val budget = maxBytes - markerBytes.size
        val sliced = truncateUtf8ToBytes(text, budget)
        val cut = sliced.lastIndexOf('\n')
        val head = if (cut > 0) sliced.substring(0, cut) else sliced
        return "$head$marker"
    }

    private fun truncateUtf8ToBytes(
        s: String,
        maxBytes: Int,
    ): String {
        if (maxBytes <= 0) return ""
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val charStr = String(Character.toChars(cp))
            val len = charStr.toByteArray(Charsets.UTF_8).size
            if (used + len > maxBytes) break
            sb.append(charStr)
            used += len
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    // =========================================================================
    // CBOR Wire Codec (RFC 8949, integer keys)
    // =========================================================================

    fun encodeCborRequest(req: AtlasRequest): ByteArray {
        val map = CBORObject.NewMap()
        map.Add(0, ATLAS_PROTOCOL_VERSION)
        map.Add(1, req.kind.code)
        req.maxAgeSec?.let { map.Add(2, it) }
        req.filter?.let { map.Add(3, it) }
        req.limit?.let { map.Add(4, it) }
        return map.EncodeToBytes()
    }

    fun decodeCborRequest(bytes: ByteArray): AtlasRequest {
        val obj = CBORObject.DecodeFromBytes(bytes)
        require(obj.type == CBORType.Map) { "Atlas CBOR request must be a map" }

        var kind = AtlasQueryKind.SUMMARY
        var maxAgeSec: Long? = null
        var filter: String? = null
        var limit: Int? = null

        for (k in obj.keys) {
            if (!k.isNumber) continue
            val v = obj[k]
            when (k.AsInt32()) {
                0 -> {
                    require(v.isNumber && v.AsInt64Value() == ATLAS_PROTOCOL_VERSION.toLong()) {
                        "Unsupported Atlas CBOR request version"
                    }
                }
                1 -> {
                    require(v.isNumber) { "Invalid query kind in CBOR request" }
                    val code = v.AsInt32()
                    kind = AtlasQueryKind.fromCode(code)
                        ?: throw IllegalArgumentException("Unsupported query kind $code")
                }
                2 -> {
                    require(v.isNumber && v.AsInt64Value() >= 0L) { "Invalid max_age_sec in CBOR request" }
                    maxAgeSec = v.AsInt64Value()
                }
                3 -> {
                    require(v.type == CBORType.TextString) { "Invalid filter in CBOR request" }
                    filter = v.AsString()
                }
                4 -> {
                    require(v.isNumber && v.AsInt64Value() >= 0L) { "Invalid limit in CBOR request" }
                    limit = v.AsInt64Value().coerceAtMost(65535L).toInt()
                }
            }
        }

        if (kind == AtlasQueryKind.FIND) {
            require(!filter.isNullOrBlank()) { "FIND requires a non-empty filter" }
        }
        return AtlasRequest(kind = kind, maxAgeSec = maxAgeSec, filter = filter, limit = limit)
    }

    fun encodeCborResponseBounded(
        snap: AtlasSnapshot,
        maxBytes: Int,
    ): ByteArray {
        val initial = encodeCborSnapshot(snap)
        if (initial.size <= maxBytes) return initial

        var working = snap.copy(truncated = true)
        if (working.routes.isNotEmpty()) {
            working = working.copy(routes = emptyList())
            val bytes = encodeCborSnapshot(working)
            if (bytes.size <= maxBytes) return bytes
        }

        while (working.contacts.isNotEmpty() || working.heard.isNotEmpty() || working.groups.isNotEmpty()) {
            val hLen = working.heard.size
            val cLen = working.contacts.size
            val gLen = working.groups.size
            working =
                when {
                    hLen >= cLen && hLen >= gLen ->
                        working.copy(heard = if (hLen > 1) working.heard.take(hLen / 2) else emptyList())
                    cLen >= gLen ->
                        working.copy(contacts = if (cLen > 1) working.contacts.take(cLen / 2) else emptyList())
                    else ->
                        working.copy(groups = if (gLen > 1) working.groups.take(gLen / 2) else emptyList())
                }
            val bytes = encodeCborSnapshot(working)
            if (bytes.size <= maxBytes) return bytes
        }

        working = working.copy(aliases = null)
        val noAliases = encodeCborSnapshot(working)
        if (noAliases.size <= maxBytes) return noAliases

        working = working.copy(grid = null)
        val minimal = encodeCborSnapshot(working)
        require(minimal.size <= maxBytes) {
            "Atlas CBOR response header (${minimal.size} bytes) exceeds maxBytes ($maxBytes)"
        }
        return minimal
    }

    private fun encodeCborSnapshot(snap: AtlasSnapshot): ByteArray {
        val map = CBORObject.NewMap()
        map.Add(0, snap.version)
        map.Add(1, snap.nodeEid)
        snap.callsign?.let { map.Add(2, it) }
        map.Add(3, snap.generatedAtMs)
        map.Add(4, snap.isDigipeater)
        snap.grid?.let { map.Add(5, it) }

        snap.aliases?.let { al ->
            val alMap = CBORObject.NewMap()
            alMap.Add(0, CBORObject.NewArray().apply { al.supportedAliases.forEach { Add(it) } })
            alMap.Add(1, CBORObject.NewArray().apply { al.trappedAliases.forEach { Add(it) } })
            val claArr = CBORObject.NewArray()
            for (c in al.claAliases) {
                val cm = CBORObject.NewMap()
                cm.Add(0, c.claName)
                cm.Add(1, c.claType)
                cm.Add(2, CBORObject.NewArray().apply { c.aliases.forEach { Add(it) } })
                claArr.Add(cm)
            }
            alMap.Add(2, claArr)
            map.Add(6, alMap)
        }

        if (snap.heard.isNotEmpty()) {
            val arr = CBORObject.NewArray()
            for (h in snap.heard) {
                val hm = CBORObject.NewMap()
                hm.Add(0, h.callsign)
                h.nodeId?.let { hm.Add(1, it) }
                hm.Add(2, h.claName)
                hm.Add(3, h.source.code)
                hm.Add(4, h.verified)
                hm.Add(5, h.lastSeenMs)
                h.snrDb?.let { hm.Add(6, it.toDouble()) }
                h.freqHz?.let { hm.Add(7, it) }
                h.bwHz?.let { hm.Add(8, it) }
                h.grid?.let { hm.Add(9, it) }
                h.lat?.let { hm.Add(10, it) }
                h.lon?.let { hm.Add(11, it) }
                h.altM?.let { hm.Add(12, it.toDouble()) }
                h.mode?.let { hm.Add(13, it) }
                hm.Add(14, h.claType)
                hm.Add(15, h.heardCount)
                arr.Add(hm)
            }
            map.Add(7, arr)
        }

        if (snap.contacts.isNotEmpty()) {
            val arr = CBORObject.NewArray()
            for (c in snap.contacts) {
                val cm = CBORObject.NewMap()
                cm.Add(0, c.target)
                c.nodeId?.let { cm.Add(1, it) }
                cm.Add(2, c.cla)
                cm.Add(3, c.scheduleKind.code)
                c.scheduleExpr?.let { cm.Add(4, it) }
                cm.Add(5, c.state)
                c.bandwidthBps?.let { cm.Add(6, it) }
                c.delayUs?.let { cm.Add(7, it) }
                arr.Add(cm)
            }
            map.Add(8, arr)
        }

        if (snap.groups.isNotEmpty()) {
            val arr = CBORObject.NewArray()
            for (g in snap.groups) {
                val gm = CBORObject.NewMap()
                gm.Add(0, g.name)
                gm.Add(1, g.memberCount)
                arr.Add(gm)
            }
            map.Add(9, arr)
        }

        if (snap.routes.isNotEmpty()) {
            val arr = CBORObject.NewArray()
            for (r in snap.routes) {
                val rm = CBORObject.NewMap()
                rm.Add(0, r.pattern)
                r.nextHop?.let { rm.Add(1, it) }
                rm.Add(2, r.action)
                r.cla?.let { rm.Add(3, it) }
                arr.Add(rm)
            }
            map.Add(10, arr)
        }

        map.Add(11, snap.truncated)
        return map.EncodeToBytes()
    }

    fun decodeCborResponse(bytes: ByteArray): AtlasSnapshot {
        require(bytes.size <= MAX_ATLAS_RESPONSE_BYTES) {
            "Atlas CBOR response exceeds maximum size ($MAX_ATLAS_RESPONSE_BYTES bytes)"
        }
        val obj = CBORObject.DecodeFromBytes(bytes)
        require(obj.type == CBORType.Map) { "Atlas CBOR response must be a map" }

        var version = ATLAS_PROTOCOL_VERSION
        var nodeEid = ""
        var callsign: String? = null
        var generatedAtMs = 0L
        var isDigipeater = false
        var grid: String? = null
        var aliases: AtlasAliasSection? = null
        val heard = mutableListOf<HeardObservation>()
        val contacts = mutableListOf<AtlasContact>()
        val groups = mutableListOf<AtlasGroupSummary>()
        val routes = mutableListOf<AtlasRouteSummary>()
        var truncated = false

        for (k in obj.keys) {
            if (!k.isNumber) continue
            val v = obj[k]
            when (k.AsInt32()) {
                0 -> if (v.isNumber) version = v.AsInt32()
                1 -> if (v.type == CBORType.TextString) nodeEid = v.AsString()
                2 -> if (v.type == CBORType.TextString) callsign = v.AsString()
                3 -> if (v.isNumber) generatedAtMs = v.AsInt64Value()
                4 -> if (v.type == CBORType.Boolean) isDigipeater = v.AsBoolean()
                5 -> if (v.type == CBORType.TextString) grid = v.AsString()
                6 -> if (v.type == CBORType.Map) aliases = decodeCborAliases(v)
                7 ->
                    if (v.type == CBORType.Array) {
                        for (i in 0 until v.size()) {
                            decodeCborHeard(v[i])?.let { heard.add(it) }
                        }
                    }
                8 ->
                    if (v.type == CBORType.Array) {
                        for (i in 0 until v.size()) {
                            decodeCborContact(v[i])?.let { contacts.add(it) }
                        }
                    }
                9 ->
                    if (v.type == CBORType.Array) {
                        for (i in 0 until v.size()) {
                            decodeCborGroup(v[i])?.let { groups.add(it) }
                        }
                    }
                10 ->
                    if (v.type == CBORType.Array) {
                        for (i in 0 until v.size()) {
                            decodeCborRoute(v[i])?.let { routes.add(it) }
                        }
                    }
                11 -> if (v.type == CBORType.Boolean) truncated = v.AsBoolean()
            }
        }

        return AtlasSnapshot(
            version = version,
            nodeEid = nodeEid,
            callsign = callsign,
            generatedAtMs = generatedAtMs,
            isDigipeater = isDigipeater,
            grid = grid,
            aliases = aliases,
            heard = heard,
            contacts = contacts,
            groups = groups,
            routes = routes,
            truncated = truncated,
        )
    }

    private fun decodeCborAliases(v: CBORObject): AtlasAliasSection {
        val supported = mutableListOf<String>()
        val trapped = mutableListOf<String>()
        val claAliases = mutableListOf<AtlasClaAlias>()
        for (k in v.keys) {
            if (!k.isNumber) continue
            val valObj = v[k]
            when (k.AsInt32()) {
                0 ->
                    if (valObj.type == CBORType.Array) {
                        for (i in 0 until valObj.size()) {
                            if (valObj[i].type == CBORType.TextString) supported.add(valObj[i].AsString())
                        }
                    }
                1 ->
                    if (valObj.type == CBORType.Array) {
                        for (i in 0 until valObj.size()) {
                            if (valObj[i].type == CBORType.TextString) trapped.add(valObj[i].AsString())
                        }
                    }
                2 ->
                    if (valObj.type == CBORType.Array) {
                        for (i in 0 until valObj.size()) {
                            val cm = valObj[i]
                            if (cm.type == CBORType.Map) {
                                var name = ""
                                var type = ""
                                val list = mutableListOf<String>()
                                for (ck in cm.keys) {
                                    if (!ck.isNumber) continue
                                    val cv = cm[ck]
                                    when (ck.AsInt32()) {
                                        0 -> if (cv.type == CBORType.TextString) name = cv.AsString()
                                        1 -> if (cv.type == CBORType.TextString) type = cv.AsString()
                                        2 ->
                                            if (cv.type == CBORType.Array) {
                                                for (j in 0 until cv.size()) {
                                                    if (cv[j].type == CBORType.TextString) list.add(cv[j].AsString())
                                                }
                                            }
                                    }
                                }
                                claAliases.add(AtlasClaAlias(name, type, list))
                            }
                        }
                    }
            }
        }
        return AtlasAliasSection(supported, trapped, claAliases)
    }

    private fun decodeCborHeard(v: CBORObject): HeardObservation? {
        if (v.type != CBORType.Map) return null
        var callsign = ""
        var nodeId: String? = null
        var claName = ""
        var source = HeardSource.PASSIVE_RF
        var verified = false
        var lastSeenMs = 0L
        var snrDb: Float? = null
        var freqHz: Long? = null
        var bwHz: Int? = null
        var grid: String? = null
        var lat: Double? = null
        var lon: Double? = null
        var altM: Float? = null
        var mode: String? = null
        var claType = ""
        var heardCount = 1L

        for (k in v.keys) {
            if (!k.isNumber) continue
            val valObj = v[k]
            when (k.AsInt32()) {
                0 -> if (valObj.type == CBORType.TextString) callsign = valObj.AsString()
                1 -> if (valObj.type == CBORType.TextString) nodeId = valObj.AsString()
                2 -> if (valObj.type == CBORType.TextString) claName = valObj.AsString()
                3 -> if (valObj.isNumber) source = HeardSource.fromCode(valObj.AsInt32())
                4 -> if (valObj.type == CBORType.Boolean) verified = valObj.AsBoolean()
                5 -> if (valObj.isNumber) lastSeenMs = valObj.AsInt64Value()
                6 -> if (valObj.isNumber) snrDb = valObj.AsDouble().toFloat()
                7 -> if (valObj.isNumber) freqHz = valObj.AsInt64Value()
                8 -> if (valObj.isNumber) bwHz = valObj.AsInt32()
                9 -> if (valObj.type == CBORType.TextString) grid = valObj.AsString()
                10 -> if (valObj.isNumber) lat = valObj.AsDouble()
                11 -> if (valObj.isNumber) lon = valObj.AsDouble()
                12 -> if (valObj.isNumber) altM = valObj.AsDouble().toFloat()
                13 -> if (valObj.type == CBORType.TextString) mode = valObj.AsString()
                14 -> if (valObj.type == CBORType.TextString) claType = valObj.AsString()
                15 -> if (valObj.isNumber) heardCount = valObj.AsInt64Value()
            }
        }
        if (callsign.isEmpty()) return null
        return HeardObservation(
            callsign = callsign,
            nodeId = nodeId,
            claName = claName,
            claType = claType,
            source = source,
            verified = verified,
            firstSeenMs = lastSeenMs,
            lastSeenMs = lastSeenMs,
            heardCount = heardCount,
            snrDb = snrDb,
            freqHz = freqHz,
            bwHz = bwHz,
            grid = grid,
            lat = lat,
            lon = lon,
            altM = altM,
            mode = mode,
        )
    }

    private fun decodeCborContact(v: CBORObject): AtlasContact? {
        if (v.type != CBORType.Map) return null
        var target = ""
        var nodeId: String? = null
        var cla = ""
        var scheduleKind = AtlasContactSchedule.MANUAL
        var scheduleExpr: String? = null
        var state = ""
        var bandwidthBps: Long? = null
        var delayUs: Int? = null

        for (k in v.keys) {
            if (!k.isNumber) continue
            val valObj = v[k]
            when (k.AsInt32()) {
                0 -> if (valObj.type == CBORType.TextString) target = valObj.AsString()
                1 -> if (valObj.type == CBORType.TextString) nodeId = valObj.AsString()
                2 -> if (valObj.type == CBORType.TextString) cla = valObj.AsString()
                3 -> if (valObj.isNumber) scheduleKind = AtlasContactSchedule.fromCode(valObj.AsInt32())
                4 -> if (valObj.type == CBORType.TextString) scheduleExpr = valObj.AsString()
                5 -> if (valObj.type == CBORType.TextString) state = valObj.AsString()
                6 -> if (valObj.isNumber) bandwidthBps = valObj.AsInt64Value()
                7 -> if (valObj.isNumber) delayUs = valObj.AsInt32()
            }
        }
        if (target.isEmpty()) return null
        return AtlasContact(target, nodeId, cla, scheduleKind, scheduleExpr, state, bandwidthBps, delayUs)
    }

    private fun decodeCborGroup(v: CBORObject): AtlasGroupSummary? {
        if (v.type != CBORType.Map) return null
        var name = ""
        var count = 0
        for (k in v.keys) {
            if (!k.isNumber) continue
            val valObj = v[k]
            when (k.AsInt32()) {
                0 -> if (valObj.type == CBORType.TextString) name = valObj.AsString()
                1 -> if (valObj.isNumber) count = valObj.AsInt32()
            }
        }
        return if (name.isNotEmpty()) AtlasGroupSummary(name, count) else null
    }

    private fun decodeCborRoute(v: CBORObject): AtlasRouteSummary? {
        if (v.type != CBORType.Map) return null
        var pattern = ""
        var nextHop: String? = null
        var action = "via"
        var cla: String? = null
        for (k in v.keys) {
            if (!k.isNumber) continue
            val valObj = v[k]
            when (k.AsInt32()) {
                0 -> if (valObj.type == CBORType.TextString) pattern = valObj.AsString()
                1 -> if (valObj.type == CBORType.TextString) nextHop = valObj.AsString()
                2 -> if (valObj.type == CBORType.TextString) action = valObj.AsString()
                3 -> if (valObj.type == CBORType.TextString) cla = valObj.AsString()
            }
        }
        return if (pattern.isNotEmpty()) AtlasRouteSummary(pattern, nextHop, action, cla) else null
    }
}
