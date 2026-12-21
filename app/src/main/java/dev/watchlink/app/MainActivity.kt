package dev.watchlink.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatchManager.init(this)
        // Returning to the app is a natural reconnect moment.
        WatchManager.maybeAutoReconnect(immediate = true)
        enableEdgeToEdge()
        setContent {
            WatchLinkTheme {
                WatchLinkApp()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Returning to the app revives every keep-alive layer and is a
        // natural reconnect moment.
        WatchManager.init(this)
        WatchManager.ensureKeepAlive()
        WatchManager.maybeAutoReconnect(immediate = true)
        NotificationForwarderService.ensureBound(this)
    }
}

private data class Tab(val label: String, val icon: ImageVector)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WatchLinkApp() {
    val tabs = listOf(
        Tab("ホーム", Icons.Filled.Home),
        Tab("通知", Icons.Filled.Notifications),
        Tab("設定", Icons.Filled.Settings)
    )
    var selected by remember { mutableIntStateOf(0) }
    var showDiagnostics by remember { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!showDiagnostics) {
                            Icon(
                                painter = painterResource(R.drawable.watch_check_24),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(28.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                        }
                        Text(if (showDiagnostics) "診断ログ" else "WatchLink")
                    }
                },
                navigationIcon = {
                    if (showDiagnostics) {
                        IconButton(onClick = { showDiagnostics = false }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "戻る")
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (!showDiagnostics) {
                NavigationBar {
                    tabs.forEachIndexed { index, tab ->
                        NavigationBarItem(
                            selected = selected == index,
                            onClick = { selected = index },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        }
    ) { padding ->
        val modifier = Modifier
            .fillMaxSize()
            .padding(padding)
        when {
            showDiagnostics -> DiagnosticsScreen(modifier)
            selected == 0 -> HomeScreen(
                modifier,
                goToNotifications = { selected = 1 },
                goToSettings = { selected = 2 }
            )
            selected == 1 -> NotificationsScreen(modifier)
            else -> SettingsScreen(modifier, openDiagnostics = { showDiagnostics = true })
        }
    }
}
