package io.github.loic_fejoz.dtn_android_messenger.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.loic_fejoz.dtn_android_messenger.data.dao.*
import io.github.loic_fejoz.dtn_android_messenger.data.model.ViewerType
import io.github.loic_fejoz.dtn_android_messenger.util.PreferencesHelper
import org.koin.android.ext.android.inject

class MainActivity : ComponentActivity() {
    private val localServiceDao: LocalServiceDao by inject()
    private val bundleRecordDao: BundleRecordDao by inject()
    private val routingRuleDao: RoutingRuleDao by inject()
    private val convergenceProfileDao: ConvergenceProfileDao by inject()
    private val bpsecKeyDao: BpsecKeyDao by inject()
    private val systemLogDao: SystemLogDao by inject()
    private val senmlEntryDao: SenmlEntryDao by inject()

    private val requestPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { _ ->
            startEngineService()
        }

    private val currentIntentState = mutableStateOf<android.content.Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.filterTouchesWhenObscured = true

        currentIntentState.value = intent
        checkAndRequestPermissions()
        startEngineService()

        setContent {
            DtnTheme {
                val navController = rememberNavController()
                val activeIntent by currentIntentState

                LaunchedEffect(activeIntent) {
                    val intent = activeIntent
                    if (intent?.action == android.content.Intent.ACTION_SEND ||
                        intent?.action == android.content.Intent.ACTION_SEND_MULTIPLE
                    ) {
                        val text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT) ?: ""
                        val dest = intent.getStringExtra("dest") ?: ""
                        val streamUri =
                            if (intent.action == android.content.Intent.ACTION_SEND) {
                                val uri =
                                    IntentCompat.getParcelableExtra(
                                        intent,
                                        android.content.Intent.EXTRA_STREAM,
                                        android.net.Uri::class.java,
                                    ) ?: intent.data
                                uri?.toString() ?: ""
                            } else {
                                val uris =
                                    IntentCompat.getParcelableArrayListExtra(
                                        intent,
                                        android.content.Intent.EXTRA_STREAM,
                                        android.net.Uri::class.java,
                                    )
                                uris?.firstOrNull()?.toString() ?: ""
                            }

                        navController.navigate(
                            "send_bundle?dest=${android.net.Uri.encode(
                                dest,
                            )}&sharedText=${android.net.Uri.encode(text)}&sharedFileUri=${android.net.Uri.encode(streamUri)}",
                        )
                        // Clear intent so it doesn't trigger again on configuration changes
                        currentIntentState.value = null
                    }
                }

                val isOnboardingDone =
                    remember {
                        val completed = PreferencesHelper.isOnboardingCompleted(this@MainActivity)
                        if (!completed) {
                            val prefs = PreferencesHelper.getEncryptedSharedPreferences(this@MainActivity)
                            val nodeName = prefs.getString("local_node_name", "")
                            if (!nodeName.isNullOrBlank() && nodeName != "dtn://my-node") {
                                PreferencesHelper.setOnboardingCompleted(this@MainActivity, true)
                                true
                            } else {
                                false
                            }
                        } else {
                            true
                        }
                    }

                var startDest by remember { mutableStateOf(if (isOnboardingDone) "registry" else "onboarding") }

                LaunchedEffect(Unit) {
                    if (!isOnboardingDone) {
                        val services = localServiceDao.getAllList()
                        if (services.isNotEmpty()) {
                            PreferencesHelper.setOnboardingCompleted(this@MainActivity, true)
                            startDest = "registry"
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = startDest,
                ) {
                    composable("onboarding") {
                        OnboardingScreen(
                            localServiceDao = localServiceDao,
                            convergenceProfileDao = convergenceProfileDao,
                            routingRuleDao = routingRuleDao,
                            bpsecKeyDao = bpsecKeyDao,
                            senmlEntryDao = senmlEntryDao,
                            onOnboardingFinished = {
                                navController.navigate("registry") {
                                    popUpTo("onboarding") { inclusive = true }
                                }
                            },
                        )
                    }

                    composable("registry") {
                        RegistryScreen(
                            navController = navController,
                            localServiceDao = localServiceDao,
                            bundleRecordDao = bundleRecordDao,
                        )
                    }

                    composable(
                        route = "service_view/{serviceEid}",
                        arguments = listOf(navArgument("serviceEid") { type = NavType.StringType }),
                    ) { backStackEntry ->
                        val serviceEid = backStackEntry.arguments?.getString("serviceEid") ?: ""
                        var viewerType by remember(serviceEid) { mutableStateOf<ViewerType?>(null) }
                        var isLoaded by remember(serviceEid) { mutableStateOf(false) }

                        LaunchedEffect(serviceEid) {
                            viewerType = localServiceDao.getById(serviceEid)?.viewerType
                            isLoaded = true
                        }

                        if (!isLoaded) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(color = NeonCyan)
                            }
                        } else {
                            when (viewerType) {
                                ViewerType.CHAT -> {
                                    ChatScreen(
                                        navController = navController,
                                        serviceEid = serviceEid,
                                        localServiceDao = localServiceDao,
                                        bundleRecordDao = bundleRecordDao,
                                    )
                                }
                                ViewerType.BUNDLE_LIST -> {
                                    BundleListScreen(
                                        navController = navController,
                                        serviceEid = serviceEid,
                                        localServiceDao = localServiceDao,
                                        bundleRecordDao = bundleRecordDao,
                                    )
                                }
                                ViewerType.SENML_LAST -> {
                                    SenmlLastScreen(
                                        serviceEid = serviceEid,
                                        onBack = { navController.popBackStack() },
                                    )
                                }
                                ViewerType.ATLAS -> {
                                    AtlasScreen(
                                        serviceEid = serviceEid,
                                        onBack = { navController.popBackStack() },
                                    )
                                }
                                else -> {
                                    Scaffold(
                                        containerColor = CharcoalBg,
                                    ) { innerPadding ->
                                        Column(
                                            modifier =
                                                Modifier
                                                    .fillMaxSize()
                                                    .padding(innerPadding)
                                                    .padding(24.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center,
                                        ) {
                                            Text(
                                                text = "This viewer type is not supported or the service was removed.",
                                                color = TextGray,
                                            )
                                            Spacer(modifier = Modifier.height(16.dp))
                                            Button(
                                                onClick = { navController.popBackStack() },
                                            ) {
                                                Text("Back")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    composable(
                        route = "send_bundle?dest={dest}&sourceService={sourceService}&sharedText={sharedText}&sharedFileUri={sharedFileUri}",
                        arguments =
                            listOf(
                                navArgument("dest") {
                                    type = NavType.StringType
                                    defaultValue = ""
                                },
                                navArgument("sourceService") {
                                    type = NavType.StringType
                                    defaultValue = ""
                                },
                                navArgument("sharedText") {
                                    type = NavType.StringType
                                    defaultValue = ""
                                },
                                navArgument("sharedFileUri") {
                                    type = NavType.StringType
                                    defaultValue = ""
                                },
                            ),
                    ) { backStackEntry ->
                        val dest = backStackEntry.arguments?.getString("dest") ?: ""
                        val sourceService = backStackEntry.arguments?.getString("sourceService") ?: ""
                        val sharedText = backStackEntry.arguments?.getString("sharedText") ?: ""
                        val sharedFileUri = backStackEntry.arguments?.getString("sharedFileUri") ?: ""
                        SendBundleScreen(
                            navController = navController,
                            localServiceDao = localServiceDao,
                            preFilledDest = dest,
                            preFilledSourceService = sourceService,
                            preFilledPayloadText = sharedText,
                            preFilledFileUri = sharedFileUri,
                        )
                    }

                    composable("config") {
                        ConfigurationScreen(
                            navController = navController,
                            convergenceProfileDao = convergenceProfileDao,
                            routingRuleDao = routingRuleDao,
                            bpsecKeyDao = bpsecKeyDao,
                            localServiceDao = localServiceDao,
                            senmlEntryDao = senmlEntryDao,
                        )
                    }

                    composable("logs") {
                        SystemLogScreen(
                            navController = navController,
                            logDao = systemLogDao,
                        )
                    }
                }
            }
        }
    }

    private fun getRequiredPermissions(): List<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        return permissions
    }

    private fun checkAndRequestPermissions() {
        val neededPermissions =
            getRequiredPermissions().filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }

        if (neededPermissions.isNotEmpty()) {
            requestPermissionLauncher.launch(neededPermissions.toTypedArray())
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        currentIntentState.value = intent
    }

    private fun startEngineService() {
        val serviceIntent = android.content.Intent(this, io.github.loic_fejoz.dtn_android_messenger.service.DtnEngineService::class.java)
        androidx.core.content.ContextCompat.startForegroundService(this, serviceIntent)
    }
}
