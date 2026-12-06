package io.github.loic_fejoz.dtn_android_messenger.ui

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import io.github.loic_fejoz.dtn_android_messenger.data.dao.RoutingRuleDao
import io.github.loic_fejoz.dtn_android_messenger.data.model.RoutingRule
import io.github.loic_fejoz.dtn_android_messenger.util.PreferencesHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
fun RoutingConfigTab(
    dao: RoutingRuleDao,
    scope: CoroutineScope,
) {
    val context = LocalContext.current
    val rules by dao.getAll().collectAsState(initial = emptyList())
    var pattern by remember { mutableStateOf("") }
    var nextHop by remember { mutableStateOf("") }

    val scrollState = rememberScrollState()
    val prefs = remember { PreferencesHelper.getEncryptedSharedPreferences(context) }
    var aprsCallsign by remember { mutableStateOf(prefs.getString(PreferencesHelper.PREF_APRS_CALLSIGN, "") ?: "") }
    var supportedAliases by remember {
        mutableStateOf(
            prefs.getString(PreferencesHelper.PREF_APRS_SUPPORTED_ALIASES, PreferencesHelper.DEFAULT_APRS_SUPPORTED_ALIASES)
                ?: PreferencesHelper.DEFAULT_APRS_SUPPORTED_ALIASES,
        )
    }
    var trappedAliases by remember { mutableStateOf(prefs.getString(PreferencesHelper.PREF_APRS_TRAPPED_ALIASES, "") ?: "") }
    var recordTreb by remember { mutableStateOf(prefs.getBoolean(PreferencesHelper.PREF_RECORD_TREB, false)) }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(16.dp)
                .verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        LocalNodeIdentityCard(context)

        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = GlassCardColor),
            border = BorderStroke(1.dp, Color(0x11FFFFFF)),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("MESH ROUTING (APRS / SPRAY-AND-WAIT / TREB)", fontWeight = FontWeight.Bold, color = NeonPurple, fontSize = 12.sp)
                Text(
                    "Default precedence: Direct -> APRS Path -> Spray-and-Wait -> Static Rules",
                    color = TextGray,
                    fontSize = 11.sp,
                )
                OutlinedTextField(
                    value = aprsCallsign,
                    onValueChange = { aprsCallsign = it },
                    label = { Text("APRS Callsign / ID (optional)", color = TextGray) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = supportedAliases,
                    onValueChange = { supportedAliases = it },
                    label = { Text("Supported APRS Aliases (CSV, e.g. WIDE,BT)", color = TextGray) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = trappedAliases,
                    onValueChange = { trappedAliases = it },
                    label = { Text("Trapped APRS Aliases (CSV, e.g. WIDE3)", color = TextGray) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Record TREB (Block 201) on transit", color = Color.White, fontSize = 13.sp)
                    Switch(checked = recordTreb, onCheckedChange = { recordTreb = it })
                }
                Button(
                    onClick = {
                        prefs.edit {
                            putString(PreferencesHelper.PREF_APRS_CALLSIGN, aprsCallsign.trim())
                            putString(PreferencesHelper.PREF_APRS_SUPPORTED_ALIASES, supportedAliases.trim())
                            putString(PreferencesHelper.PREF_APRS_TRAPPED_ALIASES, trappedAliases.trim())
                            putBoolean(PreferencesHelper.PREF_RECORD_TREB, recordTreb)
                        }
                        Toast.makeText(context, "Mesh routing settings saved", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = NeonPurple, contentColor = Color.White),
                ) {
                    Text("SAVE MESH SETTINGS", fontWeight = FontWeight.Bold)
                }
            }
        }

        AtlasConfigCard(context = context)
        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = GlassCardColor),
            border = BorderStroke(1.dp, Color(0x11FFFFFF)),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("ADD ROUTING RULE", fontWeight = FontWeight.Bold, color = NeonPurple, fontSize = 12.sp)

                OutlinedTextField(
                    value = pattern,
                    onValueChange = { pattern = it },
                    label = { Text("Destination EID Pattern (ex: dtn://node-b/*)", color = TextGray) },
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = nextHop,
                    onValueChange = { nextHop = it },
                    label = { Text("Next Hop Node EID (ex: dtn://gateway)", color = TextGray) },
                    modifier = Modifier.fillMaxWidth(),
                )

                Button(
                    onClick = {
                        if (pattern.isBlank() || nextHop.isBlank()) {
                            Toast.makeText(context, "All fields are required!", Toast.LENGTH_SHORT).show()
                            return@Button
                        }
                        scope.launch {
                            dao.insert(
                                RoutingRule(
                                    destinationEidPattern = pattern.trim(),
                                    nextHopEid = nextHop.trim(),
                                ),
                            )
                            pattern = ""
                            nextHop = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = Color.Black),
                ) {
                    Text("SAVE RULE", fontWeight = FontWeight.Bold)
                }
            }
        }

        rules.forEach { rule ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                colors = CardDefaults.cardColors(containerColor = GlassCardColor),
                border = BorderStroke(1.dp, Color(0x08FFFFFF)),
            ) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("Pattern: ${rule.destinationEidPattern}", fontWeight = FontWeight.Bold, color = Color.White)
                        Text("Forward to: ${rule.nextHopEid}", color = NeonCyan, fontSize = 13.sp)
                    }
                    IconButton(onClick = {
                        scope.launch { dao.delete(rule) }
                    }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete", tint = GlowRed)
                    }
                }
            }
        }
    }
}

@Composable
private fun AtlasConfigCard(context: android.content.Context) {
    val initial = remember { PreferencesHelper.getAtlasConfig(context) }
    val prefs = remember { PreferencesHelper.getEncryptedSharedPreferences(context) }
    var enabled by remember { mutableStateOf(initial.enabled) }
    var grid by remember { mutableStateOf(initial.grid ?: "") }
    var rateLimitSecs by remember { mutableStateOf(initial.rateLimitSecs.toString()) }
    var maxReplyBytes by remember { mutableStateOf(initial.maxReplyBytes.toString()) }
    var exposeHeard by remember { mutableStateOf(initial.exposeHeard) }
    var exposeAliases by remember { mutableStateOf(initial.exposeAliases) }
    var exposeContacts by remember { mutableStateOf(initial.exposeContacts) }
    var exposeRoutes by remember { mutableStateOf(initial.exposeRoutes) }
    var excludeHeard by remember { mutableStateOf(initial.excludeHeard.joinToString(",")) }
    var excludeContacts by remember { mutableStateOf(initial.excludeContacts.joinToString(",")) }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = GlassCardColor),
        border = BorderStroke(1.dp, Color(0x11FFFFFF)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("ATLAS DIRECTORY (dtn://<node>/atlas)", fontWeight = FontWeight.Bold, color = NeonPurple, fontSize = 12.sp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Enable /atlas responder", color = Color.White, fontSize = 13.sp)
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
            OutlinedTextField(
                value = grid,
                onValueChange = { grid = it },
                label = { Text("Maidenhead Grid Locator (optional, e.g. JN18EU)", color = TextGray) },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = rateLimitSecs,
                onValueChange = { rateLimitSecs = it },
                label = { Text("Per-node rate limit (seconds)", color = TextGray) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = maxReplyBytes,
                onValueChange = { maxReplyBytes = it },
                label = { Text("Max reply size (bytes, 256..65536)", color = TextGray) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Expose Heard stations", color = Color.White, fontSize = 12.sp)
                Switch(checked = exposeHeard, onCheckedChange = { exposeHeard = it })
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Expose Aliases", color = Color.White, fontSize = 12.sp)
                Switch(checked = exposeAliases, onCheckedChange = { exposeAliases = it })
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Expose Contacts", color = Color.White, fontSize = 12.sp)
                Switch(checked = exposeContacts, onCheckedChange = { exposeContacts = it })
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Expose Static Routes", color = Color.White, fontSize = 12.sp)
                Switch(checked = exposeRoutes, onCheckedChange = { exposeRoutes = it })
            }
            OutlinedTextField(
                value = excludeHeard,
                onValueChange = { excludeHeard = it },
                label = { Text("Exclude Heard (CSV callsign/EID)", color = TextGray) },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = excludeContacts,
                onValueChange = { excludeContacts = it },
                label = { Text("Exclude Contacts/Routes (CSV)", color = TextGray) },
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    val rl = (rateLimitSecs.trim().toLongOrNull() ?: 30L).coerceAtLeast(0L)
                    val maxB = (maxReplyBytes.trim().toIntOrNull() ?: 2048).coerceIn(256, 65_536)
                    prefs.edit {
                        putBoolean(PreferencesHelper.PREF_ATLAS_ENABLED, enabled)
                        putString(PreferencesHelper.PREF_ATLAS_GRID, grid.trim().uppercase())
                        putLong(PreferencesHelper.PREF_ATLAS_RATE_LIMIT_SECS, rl)
                        putInt(PreferencesHelper.PREF_ATLAS_MAX_REPLY_BYTES, maxB)
                        putBoolean(PreferencesHelper.PREF_ATLAS_EXPOSE_HEARD, exposeHeard)
                        putBoolean(PreferencesHelper.PREF_ATLAS_EXPOSE_ALIASES, exposeAliases)
                        putBoolean(PreferencesHelper.PREF_ATLAS_EXPOSE_CONTACTS, exposeContacts)
                        putBoolean(PreferencesHelper.PREF_ATLAS_EXPOSE_ROUTES, exposeRoutes)
                        putString(PreferencesHelper.PREF_ATLAS_EXCLUDE_HEARD, excludeHeard.trim())
                        putString(PreferencesHelper.PREF_ATLAS_EXCLUDE_CONTACTS, excludeContacts.trim())
                    }
                    Toast.makeText(context, "Atlas settings saved", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = Color.Black),
            ) {
                Text("SAVE ATLAS SETTINGS", fontWeight = FontWeight.Bold)
            }
        }
    }
}
