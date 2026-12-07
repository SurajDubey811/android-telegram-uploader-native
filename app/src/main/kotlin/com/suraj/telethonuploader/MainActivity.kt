package com.suraj.telethonuploader

import android.os.Bundle
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Queue
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.suraj.telethonuploader.core.ui.TelethonUploaderTheme
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.QueueSummary
import com.suraj.telethonuploader.domain.model.UploadSettings
import com.suraj.telethonuploader.feature.authentication.TelegramAuthRoute
import com.suraj.telethonuploader.feature.dashboard.DashboardRoute
import com.suraj.telethonuploader.feature.history.HistoryRoute
import com.suraj.telethonuploader.feature.library.LibraryRoute
import com.suraj.telethonuploader.feature.queue.QueueRoute
import com.suraj.telethonuploader.feature.recovery.RecoveryRoute
import com.suraj.telethonuploader.feature.settings.SettingsRoute
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject
import java.util.concurrent.atomic.AtomicLong
import com.suraj.telethonuploader.feature.library.SharedMediaImportRequest

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var uploadRepository: UploadRepository

    private val sharedMediaRequest = MutableStateFlow<SharedMediaImportRequest?>(null)
    private val nextShareRequestId = AtomicLong(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        acceptSharedMedia(intent)
        enableEdgeToEdge()
        setContent {
            val settings by settingsRepository.settingsFlow.collectAsStateWithLifecycle(
                initialValue = UploadSettings()
            )
            val summary by uploadRepository.queueSummary.collectAsStateWithLifecycle(
                initialValue = QueueSummary()
            )
            val shareRequest by sharedMediaRequest.collectAsStateWithLifecycle()
            TelethonUploaderTheme(themeMode = settings.themeMode) {
                UploaderAppShell(ambiguousCount = summary.ambiguousCount, shareImportRequest = shareRequest)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptSharedMedia(intent)
    }

    @Suppress("DEPRECATION")
    private fun acceptSharedMedia(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_SEND && incoming?.action != Intent.ACTION_SEND_MULTIPLE) return
        val streams = when (incoming.action) {
            Intent.ACTION_SEND_MULTIPLE -> incoming.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            Intent.ACTION_SEND -> listOfNotNull(incoming.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            else -> emptyList()
        }
        val clipUris = (0 until (incoming.clipData?.itemCount ?: 0))
            .mapNotNull { index -> incoming.clipData?.getItemAt(index)?.uri }
        val uris = (streams + clipUris + listOfNotNull(incoming.data)).distinct()
        if (uris.isNotEmpty()) {
            sharedMediaRequest.value = SharedMediaImportRequest(
                requestId = nextShareRequestId.incrementAndGet(),
                uriStrings = uris.map(Uri::toString),
            )
        }
    }
}

enum class AppDestination(
    val route: String,
    val label: String,
    val icon: ImageVector,
    val showInBottomBar: Boolean,
) {
    DASHBOARD("dashboard", "Dashboard", Icons.Default.Dashboard, true),
    LIBRARY("library", "Library", Icons.Default.Folder, true),
    QUEUE("queue", "Queue", Icons.Default.Queue, true),
    HISTORY("history", "History", Icons.Default.History, true),
    RECOVERY("recovery", "Recovery", Icons.Default.Restore, false),
    TELEGRAM("telegram", "Telegram", Icons.Default.AccountCircle, false),
    SETTINGS("settings", "Settings", Icons.Default.Settings, true),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UploaderAppShell(
    ambiguousCount: Int,
    shareImportRequest: SharedMediaImportRequest? = null,
) {
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: AppDestination.DASHBOARD.route
    val currentDestination = AppDestination.entries.firstOrNull { it.route == currentRoute } ?: AppDestination.DASHBOARD

    LaunchedEffect(shareImportRequest?.requestId) {
        if (shareImportRequest != null) {
            navController.navigate(AppDestination.LIBRARY.route) {
                launchSingleTop = true
            }
        }
    }

    fun navigateTo(dest: AppDestination) {
        navController.navigate(dest.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
        scope.launch { drawerState.close() }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet {
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "Telegram Video Uploader",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                AppDestination.entries.forEach { dest ->
                    NavigationDrawerItem(
                        icon = {
                            if (dest == AppDestination.RECOVERY && ambiguousCount > 0) {
                                BadgedBox(badge = { Badge { Text(ambiguousCount.toString()) } }) {
                                    Icon(dest.icon, contentDescription = null)
                                }
                            } else {
                                Icon(dest.icon, contentDescription = null)
                            }
                        },
                        label = { Text(dest.label) },
                        selected = currentRoute == dest.route,
                        onClick = { navigateTo(dest) },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                    )
                }
            }
        },
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(currentDestination.label) },
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(Icons.Default.Menu, contentDescription = "Open menu")
                        }
                    },
                    actions = {
                        IconButton(onClick = { navigateTo(AppDestination.RECOVERY) }) {
                            if (ambiguousCount > 0) {
                                BadgedBox(badge = { Badge { Text(ambiguousCount.toString()) } }) {
                                    Icon(Icons.Default.Restore, contentDescription = "Recovery")
                                }
                            } else {
                                Icon(Icons.Default.Restore, contentDescription = "Recovery")
                            }
                        }
                        IconButton(onClick = { navigateTo(AppDestination.TELEGRAM) }) {
                            Icon(Icons.Default.AccountCircle, contentDescription = "Telegram Setup")
                        }
                    },
                )
            },
            bottomBar = {
                NavigationBar {
                    AppDestination.entries.filter { it.showInBottomBar }.forEach { dest ->
                        NavigationBarItem(
                            icon = { Icon(dest.icon, contentDescription = null) },
                            label = { Text(dest.label) },
                            selected = currentRoute == dest.route,
                            onClick = { navigateTo(dest) },
                        )
                    }
                }
            },
        ) { innerPadding ->
            NavHost(
                navController = navController,
                startDestination = AppDestination.DASHBOARD.route,
                modifier = Modifier.padding(innerPadding),
            ) {
                composable(AppDestination.DASHBOARD.route) {
                    DashboardRoute(
                        onOpenLibrary = { navigateTo(AppDestination.LIBRARY) },
                        onOpenRecovery = { navigateTo(AppDestination.RECOVERY) },
                        onOpenTelegramSetup = { navigateTo(AppDestination.TELEGRAM) },
                    )
                }
                composable(AppDestination.LIBRARY.route) { LibraryRoute(shareImportRequest = shareImportRequest) }
                composable(AppDestination.QUEUE.route) { QueueRoute() }
                composable(AppDestination.HISTORY.route) {
                    HistoryRoute(onOpenRecovery = { navigateTo(AppDestination.RECOVERY) })
                }
                composable(AppDestination.RECOVERY.route) { RecoveryRoute() }
                composable(AppDestination.TELEGRAM.route) {
                    TelegramAuthRoute(onContinueToLibrary = { navigateTo(AppDestination.LIBRARY) })
                }
                composable(AppDestination.SETTINGS.route) { SettingsRoute() }
            }
        }
    }
}
