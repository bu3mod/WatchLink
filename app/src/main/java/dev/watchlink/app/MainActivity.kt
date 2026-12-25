package dev.watchlink.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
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

/**
 * Liquid Glass shell (v1.3.0): layered blob background, content scrolls
 * under a floating glass top bar and a floating glass tab bar whose
 * selection travels as a refracting lens. The bars redraw the recorded
 * content blurred (API 31+) with AGSL lens refraction (API 33+).
 */
@Composable
fun WatchLinkApp() {
    var selected by remember { mutableIntStateOf(0) }
    var showDiagnostics by remember { mutableStateOf(false) }
    val controller = rememberBackdropController()
    val scheme = MaterialTheme.colorScheme

    val tabs = listOf(
        GlassTab("ホーム") { tint ->
            Icon(Icons.Filled.Home, contentDescription = "ホーム", tint = tint)
        },
        GlassTab("通知") { tint ->
            Icon(
                Icons.Filled.Notifications,
                contentDescription = "通知",
                tint = tint
            )
        },
        GlassTab("設定") { tint ->
            Icon(Icons.Filled.Settings, contentDescription = "設定", tint = tint)
        }
    )

    Box(modifier = Modifier.fillMaxSize()) {
        // Recorded layer: background + scrolling screen. The floating
        // bars sample this for real backdrop blur / refraction.
        BackdropSource(controller, Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxSize()) {
                GlassBackground(tabIndex = selected)
                val contentModifier = Modifier
                    .fillMaxSize()
                    .padding(top = 84.dp, bottom = 104.dp)
                when {
                    showDiagnostics -> DiagnosticsScreen(contentModifier)
                    selected == 0 -> HomeScreen(
                        contentModifier,
                        goToNotifications = { selected = 1 },
                        goToSettings = { selected = 2 }
                    )
                    selected == 1 -> NotificationsScreen(contentModifier)
                    else -> SettingsScreen(
                        contentModifier,
                        openDiagnostics = { showDiagnostics = true }
                    )
                }
            }
        }

        // Floating glass top bar.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .fillMaxWidth()
                .height(56.dp)
                .onGloballyPositioned { coords ->
                    val pos = coords.positionInRoot()
                    controller.topBarBounds = Rect(
                        pos.x, pos.y,
                        pos.x + coords.size.width,
                        pos.y + coords.size.height
                    )
                }
        ) {
            BarBackdrop(
                controller = controller,
                bounds = controller.topBarBounds,
                cornerRadiusPx = 28.dp.value *
                    androidx.compose.ui.platform.LocalDensity.current.density
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(
                        1.dp, specularRim(),
                        RoundedCornerShape(percent = 50)
                    )
                    .shadow(
                        elevation = 12.dp,
                        shape = RoundedCornerShape(percent = 50),
                        clip = false,
                        ambientColor = Color.Black.copy(alpha = 0.2f),
                        spotColor = Color.Black.copy(alpha = 0.2f)
                    )
            )
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showDiagnostics) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clickable(role = Role.Button) {
                                showDiagnostics = false
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "戻る",
                            tint = scheme.onSurface
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                } else {
                    Icon(
                        painter = painterResource(R.drawable.watch_check_24),
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                }
                Text(
                    if (showDiagnostics) "診断ログ" else "WatchLink",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface
                )
            }
        }

        // Floating glass tab bar with travelling refraction lens.
        if (!showDiagnostics) {
            GlassTabBar(
                controller = controller,
                tabs = tabs,
                selected = selected,
                onSelect = { selected = it },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 20.dp, vertical = 20.dp)
            )
        }
    }
}
