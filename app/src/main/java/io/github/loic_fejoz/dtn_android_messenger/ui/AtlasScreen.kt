package io.github.loic_fejoz.dtn_android_messenger.ui

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.loic_fejoz.dtn_android_messenger.data.dao.AtlasHeardDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.BundleRecordDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.ConvergenceProfileDao
import io.github.loic_fejoz.dtn_android_messenger.data.dao.RoutingRuleDao
import io.github.loic_fejoz.dtn_android_messenger.data.model.AtlasHeardEntry
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleRecord
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleState
import io.github.loic_fejoz.dtn_android_messenger.data.model.ConvergenceProfile
import io.github.loic_fejoz.dtn_android_messenger.data.model.RoutingRule
import io.github.loic_fejoz.dtn_android_messenger.data.repository.BundleOutboxRepository
import io.github.loic_fejoz.dtn_android_messenger.protocol.AtlasProtocol
import io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks
import io.github.loic_fejoz.dtn_android_messenger.util.PayloadUtils
import io.github.loic_fejoz.dtn_android_messenger.util.PreferencesHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AtlasScreen(
    serviceEid: String,
    onBack: () -> Unit,
    atlasHeardDao: AtlasHeardDao = org.koin.compose.koinInject(),
    convergenceProfileDao: ConvergenceProfileDao = org.koin.compose.koinInject(),
    routingRuleDao: RoutingRuleDao = org.koin.compose.koinInject(),
    bundleRecordDao: BundleRecordDao = org.koin.compose.koinInject(),
    outboxRepository: BundleOutboxRepository = org.koin.compose.koinInject(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) }

    val heardList by atlasHeardDao.getAll().collectAsState(initial = emptyList())
    val profiles by convergenceProfileDao.getAll().collectAsState(initial = emptyList())
    val rules by routingRuleDao.getAll().collectAsState(initial = emptyList())
    val receivedBundles by bundleRecordDao.getByDestination(serviceEid).collectAsState(initial = emptyList())

    LaunchedEffect(serviceEid) {
        bundleRecordDao.markAllAsReadForDestination(serviceEid)
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("ATLAS DIRECTORY", fontWeight = FontWeight.Bold, color = NeonCyan) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = NeonCyan)
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = CharcoalBg),
            )
        },
        containerColor = CharcoalBg,
    ) { paddingValues ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
        ) {
            TabRow(
                selectedTabIndex = selectedTab,
                containerColor = CharcoalBg,
                contentColor = NeonCyan,
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("LOCAL DIRECTORY", fontWeight = FontWeight.Bold, fontSize = 12.sp) },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text("REMOTE QUERY", fontWeight = FontWeight.Bold, fontSize = 12.sp) },
                )
            }

            if (selectedTab == 0) {
                AtlasLocalDirectoryTab(
                    context = context,
                    serviceEid = serviceEid,
                    heardList = heardList,
                    profiles = profiles,
                    rules = rules,
                    onDeleteHeard = { entry ->
                        scope.launch { atlasHeardDao.deleteEntry(entry.claName, entry.callsignUpper) }
                    },
                )
            } else {
                AtlasRemoteQueryTab(
                    serviceEid = serviceEid,
                    receivedReplies = receivedBundles.filter { it.state == BundleState.RECEIVED },
                    onSendQuery = { targetEid, format, kind, maxAgeSec, filter, aprsPath ->
                        scope.launch {
                            try {
                                val trimmedTarget = targetEid.trim()
                                require(PayloadUtils.isValidEid(trimmedTarget)) { "Invalid target EID" }
                                val payloadBytes =
                                    if (format == AtlasProtocol.AtlasWireFormat.CBOR) {
                                        AtlasProtocol.encodeCborRequest(
                                            AtlasProtocol.AtlasRequest(
                                                kind = kind,
                                                maxAgeSec = maxAgeSec,
                                                filter = filter,
                                            ),
                                        )
                                    } else {
                                        AtlasProtocol.buildTextCommand(kind, maxAgeSec, filter).toByteArray(Charsets.UTF_8)
                                    }
                                val cleanAprs = aprsPath.trim().takeIf { it.isNotEmpty() }
                                if (cleanAprs != null) {
                                    MeshBlocks.parseAprsPath(cleanAprs)
                                }
                                withContext(Dispatchers.IO) {
                                    val dir = File(context.filesDir, "payloads").apply { if (!exists()) mkdirs() }
                                    val id = UUID.randomUUID().toString()
                                    val file = File(dir, "$id.bin")
                                    FileOutputStream(file).use { it.write(payloadBytes) }
                                    outboxRepository.enqueuePayloadFile(
                                        sourceEid = serviceEid,
                                        destinationEid = trimmedTarget,
                                        payloadFile = file,
                                        bundleId = id,
                                        lifetimeMs = 300_000L,
                                        aprsPath = cleanAprs,
                                    )
                                }
                                outboxRepository.triggerQueueFlush()
                                Toast.makeText(context, "Atlas ${format.name} query queued", Toast.LENGTH_SHORT).show()
                            } catch (e: Exception) {
                                Toast.makeText(context, "Query error: ${e.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun AtlasLocalDirectoryTab(
    context: android.content.Context,
    serviceEid: String,
    heardList: List<AtlasHeardEntry>,
    profiles: List<ConvergenceProfile>,
    rules: List<RoutingRule>,
    onDeleteHeard: (AtlasHeardEntry) -> Unit,
) {
    val prefs = remember { PreferencesHelper.getEncryptedSharedPreferences(context) }
    val localNode = remember { prefs.getString("local_node_name", "dtn://my-node") ?: "dtn://my-node" }
    val callsign = remember { PreferencesHelper.getAprsCallsign(context) }
    val atlasCfg = remember { PreferencesHelper.getAtlasConfig(context) }
    val supportedAliases = remember { PreferencesHelper.getAprsSupportedAliases(context) }
    val trappedAliases = remember { PreferencesHelper.getAprsTrappedAliases(context) }
    val nowMs = remember(heardList) { System.currentTimeMillis() }

    LazyColumn(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = GlassCardColor),
                border = BorderStroke(1.dp, Color(0x11FFFFFF)),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("NODE IDENTITY & ATLAS", color = NeonPurple, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    Text("Node: $localNode | Service: $serviceEid", color = Color.White, fontSize = 12.sp)
                    Text(
                        "Responder: ${if (atlasCfg.enabled) "ENABLED" else "DISABLED"} | Callsign: ${callsign.ifEmpty { "-" }} | Grid: ${atlasCfg.grid ?: "-"}",
                        color = NeonCyan,
                        fontSize = 12.sp,
                    )
                    Text(
                        "Supported Aliases: ${supportedAliases.joinToString(",").ifEmpty { "-" }} | Trapped: ${trappedAliases.joinToString(",").ifEmpty { "-" }}",
                        color = TextGray,
                        fontSize = 11.sp,
                    )
                }
            }
        }

        item {
            Text("HEARD STATIONS (${heardList.size})", color = NeonCyan, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
        if (heardList.isEmpty()) {
            item {
                Text("No heard stations recorded yet.", color = TextGray, fontSize = 12.sp)
            }
        } else {
            items(heardList, key = { "${it.claName}|${it.callsignUpper}" }) { entry ->
                val ageStr = AtlasProtocol.formatDurationSecs(((nowMs - entry.lastSeenMs).coerceAtLeast(0L)) / 1000L)
                val sourceLabel = AtlasProtocol.HeardSource.fromCode(entry.source).label
                Card(
                    shape = RoundedCornerShape(8.dp),
                    colors = CardDefaults.cardColors(containerColor = GlassCardColor),
                    border = BorderStroke(1.dp, Color(0x08FFFFFF)),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${entry.callsign} (${entry.claName} / $sourceLabel)",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                            )
                            Text(
                                "EID: ${entry.nodeId ?: "-"} | count=${entry.heardCount} | age=$ageStr",
                                color = NeonCyan,
                                fontSize = 11.sp,
                            )
                        }
                        IconButton(onClick = { onDeleteHeard(entry) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete", tint = GlowRed)
                        }
                    }
                }
            }
        }

        item {
            Text("CONTACTS / PROFILES (${profiles.size})", color = NeonCyan, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
        items(profiles, key = { it.profileId }) { profile ->
            Card(
                shape = RoundedCornerShape(8.dp),
                colors = CardDefaults.cardColors(containerColor = GlassCardColor),
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                    Text(
                        "${profile.name} [${profile.triggerType.name}] ${if (profile.isPaused) "(PAUSED)" else ""}",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                    )
                    Text(
                        "Addr: ${profile.targetAddress} | Aliases: ${profile.claAliases.ifBlank { "-" }}",
                        color = TextGray,
                        fontSize = 11.sp,
                    )
                }
            }
        }

        item {
            Text("STATIC ROUTES (${rules.size})", color = NeonCyan, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
        items(rules, key = { it.destinationEidPattern }) { rule ->
            Text("${rule.destinationEidPattern} -> ${rule.nextHopEid}", color = TextGray, fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AtlasRemoteQueryTab(
    serviceEid: String,
    receivedReplies: List<BundleRecord>,
    onSendQuery: (
        targetEid: String,
        format: AtlasProtocol.AtlasWireFormat,
        kind: AtlasProtocol.AtlasQueryKind,
        maxAgeSec: Long?,
        filter: String?,
        aprsPath: String,
    ) -> Unit,
) {
    var targetEid by remember { mutableStateOf("dtn://") }
    var selectedKind by remember { mutableStateOf(AtlasProtocol.AtlasQueryKind.SUMMARY) }
    var wireFormat by remember { mutableStateOf(AtlasProtocol.AtlasWireFormat.CBOR) }
    var filterOrAge by remember { mutableStateOf("") }
    var aprsPath by remember { mutableStateOf("") }
    val context = LocalContext.current

    LazyColumn(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = GlassCardColor),
                border = BorderStroke(1.dp, Color(0x11FFFFFF)),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("QUERY REMOTE /atlas", color = NeonPurple, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    OutlinedTextField(
                        value = targetEid,
                        onValueChange = { targetEid = it },
                        label = { Text("Target Atlas EID (e.g. dtn://peer/atlas)", color = TextGray) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AtlasProtocol.AtlasQueryKind.values().forEach { kind ->
                            FilterChip(
                                selected = selectedKind == kind,
                                onClick = { selectedKind = kind },
                                label = { Text(kind.name, fontSize = 11.sp) },
                            )
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Format:", color = TextGray, fontSize = 12.sp)
                        AtlasProtocol.AtlasWireFormat.values().forEach { fmt ->
                            FilterChip(
                                selected = wireFormat == fmt,
                                onClick = { wireFormat = fmt },
                                label = { Text(fmt.name) },
                            )
                        }
                    }
                    if (selectedKind == AtlasProtocol.AtlasQueryKind.FIND ||
                        selectedKind == AtlasProtocol.AtlasQueryKind.HEARD ||
                        selectedKind == AtlasProtocol.AtlasQueryKind.ALL
                    ) {
                        val hint =
                            if (selectedKind == AtlasProtocol.AtlasQueryKind.FIND) {
                                "Search term (required for FIND)"
                            } else {
                                "Optional max age (e.g. 30m, 6h, 2d)"
                            }
                        OutlinedTextField(
                            value = filterOrAge,
                            onValueChange = { filterOrAge = it },
                            label = { Text(hint, color = TextGray) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    OutlinedTextField(
                        value = aprsPath,
                        onValueChange = { aprsPath = it },
                        label = { Text("Optional APRS Path (e.g. WIDE1-1)", color = TextGray) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            val rawExtra = filterOrAge.trim()
                            val needsAge =
                                selectedKind == AtlasProtocol.AtlasQueryKind.HEARD ||
                                    selectedKind == AtlasProtocol.AtlasQueryKind.ALL
                            val maxAge =
                                if (needsAge && rawExtra.isNotEmpty()) {
                                    val parsed = AtlasProtocol.parseDurationSecs(rawExtra)
                                    if (parsed == null) {
                                        Toast.makeText(
                                            context,
                                            "Invalid max age '$rawExtra' (use e.g. 30m, 6h, 2d)",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        return@Button
                                    }
                                    parsed
                                } else {
                                    null
                                }
                            val filter =
                                if (selectedKind == AtlasProtocol.AtlasQueryKind.FIND) {
                                    rawExtra.takeIf { it.isNotEmpty() }
                                } else {
                                    null
                                }
                            onSendQuery(targetEid, wireFormat, selectedKind, maxAge, filter, aprsPath)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = Color.Black),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null)
                        Text(" SEND ATLAS QUERY (from $serviceEid)", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                }
            }
        }

        item {
            Text("RECEIVED REPLIES (${receivedReplies.size})", color = NeonCyan, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }

        items(receivedReplies, key = { it.bundleId }) { record ->
            AtlasReplyCard(record = record)
        }
    }
}

@Composable
private fun AtlasReplyCard(record: BundleRecord) {
    val decoded =
        remember(record.bundleId, record.payloadFilePath) {
            val file = File(record.payloadFilePath)
            if (!file.exists()) {
                Pair<AtlasProtocol.AtlasSnapshot?, String>(null, "[Payload file missing]")
            } else {
                val bytes = file.readBytes()
                if (AtlasProtocol.detectWireFormat(bytes) == AtlasProtocol.AtlasWireFormat.CBOR) {
                    val snap = runCatching { AtlasProtocol.decodeCborResponse(bytes) }.getOrNull()
                    if (snap != null) {
                        Pair(snap, "")
                    } else {
                        Pair(null, "[Malformed CBOR Atlas reply (${bytes.size}B)]")
                    }
                } else {
                    val text =
                        AtlasProtocol.decodeStrictUtf8(bytes)?.let(AtlasProtocol::sanitizeMultilineText)
                            ?: "[Non-UTF8 reply (${bytes.size}B)]"
                    Pair(null, text)
                }
            }
        }

    Card(
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = GlassCardColor),
        border = BorderStroke(1.dp, Color(0x11FFFFFF)),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("From: ${record.sourceEid}", color = NeonCyan, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            val snap = decoded.first
            if (snap != null) {
                Text(
                    "Atlas v${snap.version}: ${snap.nodeEid} (${snap.callsign ?: "-"}) digi=${snap.isDigipeater} grid=${snap.grid ?: "-"} truncated=${snap.truncated}",
                    color = Color.White,
                    fontSize = 12.sp,
                )
                snap.aliases?.let { al ->
                    if (al.supportedAliases.isNotEmpty()) {
                        Text("Aliases: ${al.supportedAliases.joinToString(",")}", color = TextGray, fontSize = 11.sp)
                    }
                }
                if (snap.heard.isNotEmpty()) {
                    Text("Heard (${snap.heard.size}):", color = NeonPurple, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    snap.heard.forEach { h ->
                        Text(
                            "  ${h.callsign} (${h.nodeId ?: "-"}) [${h.claName}/${h.source.label}]",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                if (snap.contacts.isNotEmpty()) {
                    Text("Contacts (${snap.contacts.size}):", color = NeonPurple, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    snap.contacts.forEach { c ->
                        Text(
                            "  ${c.target} [${c.cla}] ${c.state}",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                if (snap.routes.isNotEmpty()) {
                    Text("Routes (${snap.routes.size}):", color = NeonPurple, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    snap.routes.forEach { r ->
                        Text(
                            "  ${r.pattern} -> ${r.nextHop ?: "-"} (${r.action})",
                            color = TextGray,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            } else {
                Text(
                    decoded.second,
                    color = Color.White,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}
