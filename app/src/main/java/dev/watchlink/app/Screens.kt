package dev.watchlink.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.provider.Settings
import android.widget.ImageView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DirectionsWalk
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------- shared helpers ----------

/** Re-reads permission / listener status every time the app resumes. */
@Composable
private fun rememberResumeTick(): Int {
    var tick by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) tick++
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return tick
}

/** Connect-only (MAC address, no scanning): no SCAN, no location. */
private fun bluetoothPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS
        )
    } else {
        arrayOf(Manifest.permission.BLUETOOTH)
    }

private fun notificationAccessEnabled(context: Context): Boolean =
    NotificationManagerCompat.getEnabledListenerPackages(context)
        .contains(context.packageName)

private fun openNotificationAccessSettings(context: Context) {
    val component = ComponentName(context, NotificationForwarderService::class.java)
    val detail = if (Build.VERSION.SDK_INT >= 30) {
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
    } else null
    try {
        context.startActivity(detail ?: Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    } catch (_: Exception) {
        try {
            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (_: Exception) {}
    }
}

private fun formatTime(millis: Long): String =
    if (millis <= 0) "まだ同期していません"
    else SimpleDateFormat("M/d HH:mm", Locale.JAPAN).format(Date(millis))

private fun formatDateTime(millis: Long, emptyLabel: String): String =
    if (millis <= 0) emptyLabel
    else SimpleDateFormat("M/d HH:mm:ss", Locale.JAPAN).format(Date(millis))

@Composable
private fun SectionCard(
    modifier: Modifier = Modifier,
    containerColor: androidx.compose.ui.graphics.Color =
        MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
    }
}

@Composable
private fun SwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

// ---------- home ----------

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(modifier: Modifier, goToNotifications: () -> Unit, goToSettings: () -> Unit) {
    val context = LocalContext.current
    val state by WatchManager.state.collectAsStateWithLifecycle()
    val settings by Prefs.settings.collectAsStateWithLifecycle()
    val tick = rememberResumeTick()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { WatchManager.maybeAutoReconnect(immediate = true) }

    val hasBtPermission = remember(tick) { WatchManager.hasBluetoothPermission() }
    val listenerEnabled = remember(tick) { notificationAccessEnabled(context) }
    val listenerBound by NotificationForwarderService.bound.collectAsStateWithLifecycle()
    val listenerState = listenerUiState(listenerEnabled, listenerBound)
    val watchKnown = state.rememberedAddress != null
    val batteryExempt = remember(tick) { BackgroundGuide.isBatteryExempt(context) }
    // Permission alone is not setup-complete: the listener must be
    // actually bound or notifications silently go nowhere (v1.2.2).
    val setupDone = hasBtPermission &&
        listenerState == ListenerUiState.BOUND && watchKnown && batteryExempt

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        state.statusMessage?.let { msg ->
            item {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        msg,
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
        }

        if (!setupDone) {
            item {
                SectionCard(containerColor = MaterialTheme.colorScheme.primaryContainer) {
                    Text(
                        "はじめに設定しましょう",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    SetupStep(
                        done = hasBtPermission,
                        title = "Bluetoothの許可",
                        subtitle = "ウォッチと接続するために必要です",
                        actionLabel = "許可する",
                        onAction = { permissionLauncher.launch(bluetoothPermissions()) }
                    )
                    SetupStep(
                        done = listenerState == ListenerUiState.BOUND,
                        title = "通知へのアクセス",
                        subtitle = when (listenerState) {
                            ListenerUiState.NO_PERMISSION ->
                                "スマホの通知をウォッチへ転送するために必要です"
                            ListenerUiState.PERMISSION_NOT_BOUND ->
                                "許可済みですが、通知リスナーが接続されていません。" +
                                    "この状態では通知がウォッチへ届きません"
                            ListenerUiState.BOUND ->
                                "通知リスナー接続中です"
                        },
                        actionLabel = when (listenerState) {
                            ListenerUiState.PERMISSION_NOT_BOUND -> "再接続する"
                            else -> "設定を開く"
                        },
                        onAction = {
                            if (listenerState == ListenerUiState.PERMISSION_NOT_BOUND) {
                                NotificationForwarderService.requestRebindManual(context)
                            } else {
                                openNotificationAccessSettings(context)
                            }
                        }
                    )
                    SetupStep(
                        done = watchKnown,
                        title = "ウォッチのMACアドレスを入力",
                        subtitle = if (watchKnown)
                            "登録済み: ${state.rememberedAddress}"
                        else
                            "設定タブで入力します（スキャンはしません）",
                        actionLabel = "設定で入力",
                        onAction = goToSettings
                    )
                    SetupStep(
                        done = batteryExempt,
                        title = "バッテリー最適化の除外",
                        subtitle = "裏で止められないために必要です" +
                            "（Xiaomi/Samsungは特に重要）",
                        actionLabel = "許可する",
                        onAction = { BackgroundGuide.requestBatteryExemption(context) }
                    )
                }
            }
        }

        item { ConnectionCard(state, goToSettings) }

        // Dashboard
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                MetricCard(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Filled.DirectionsWalk,
                    title = "歩数",
                    value = state.steps?.let { "%,d".format(it.steps) } ?: "—",
                    subtitle = state.steps?.let {
                        "距離 ${it.distance} ・ %,d kcal".format(it.calories)
                    } ?: "接続すると取得します"
                )
                MetricCard(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Filled.Favorite,
                    title = "心拍数",
                    value = state.heartRate?.let { "$it bpm" } ?: "—",
                    subtitle = if (state.measuringHr) "測定中…" else "タップで測定",
                    onClick = {
                        if (state.conn == ConnState.READY) {
                            WatchManager.measureHeartRate(!state.measuringHr)
                        }
                    }
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                MetricCard(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Filled.BatteryFull,
                    title = "血中酸素",
                    value = state.spo2?.let { "$it %" } ?: "—",
                    subtitle = if (state.measuringSpo2) "測定中…" else "タップで測定",
                    onClick = {
                        if (state.conn == ConnState.READY) {
                            WatchManager.measureSpo2(!state.measuringSpo2)
                        }
                    }
                )
                MetricCard(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Filled.Bedtime,
                    title = "睡眠",
                    value = state.sleep?.let {
                        "${it.totalMin / 60}時間${it.totalMin % 60}分"
                    } ?: "—",
                    subtitle = state.sleep?.let {
                        "深い ${it.deepMin}分 ・ REM ${it.remMin}分"
                    } ?: "タップで取得",
                    onClick = {
                        if (state.conn == ConnState.READY) WatchManager.fetchSleep()
                    }
                )
            }
        }

        item {
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (settings.notificationForwarding &&
                            listenerState == ListenerUiState.BOUND
                        ) Icons.Filled.Notifications else Icons.Filled.NotificationsOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text("通知転送", style = MaterialTheme.typography.titleMedium)
                        Text(
                            when {
                                listenerState == ListenerUiState.NO_PERMISSION ->
                                    "通知アクセスが未許可です"
                                listenerState == ListenerUiState.PERMISSION_NOT_BOUND ->
                                    "許可済みですがリスナー未接続です。通知は届きません"
                                !settings.notificationForwarding -> "オフになっています"
                                else -> "リスナー接続中。スマホの通知をウォッチへ送ります"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = goToNotifications) { Text("設定") }
                }
            }
        }

        if (state.conn == ConnState.READY || state.firmware != null ||
            state.deviceInfo != null
        ) {
            item {
                SectionCard {
                    Text("デバイス情報", style = MaterialTheme.typography.titleMedium)
                    InfoRow("プロトコル", state.protocolVersion ?: "—")
                    InfoRow("ファームウェア", state.firmware ?: "—")
                    state.deviceInfo?.let {
                        InfoRow("機種タイプ", it.firmwareType)
                    }
                    InfoRow("アドレス", state.deviceAddress ?: state.rememberedAddress ?: "—")
                }
            }
        }
    }
}

@Composable
private fun SetupStep(
    done: Boolean,
    title: String,
    subtitle: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (done) Icons.Filled.CheckCircle else Icons.Filled.Watch,
            contentDescription = null,
            tint = if (done) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onPrimaryContainer
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
        if (!done) {
            FilledTonalButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConnectionCard(state: WatchState, goToSettings: () -> Unit) {
    val context = LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {}
    val name = state.deviceName ?: state.rememberedName ?: "スマートウォッチ"
    SectionCard(
        containerColor = when (state.conn) {
            ConnState.READY -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        }
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(64.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    when (state.conn) {
                        ConnState.CONNECTING, ConnState.SETUP ->
                            LoadingIndicator(
                                Modifier.size(36.dp),
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        else -> Icon(
                            if (state.bluetoothOn) Icons.Filled.Watch
                            else Icons.Filled.BluetoothDisabled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    when {
                        !state.bluetoothOn -> "Bluetoothがオフです"
                        state.conn == ConnState.READY -> "接続中" +
                            (state.protocolVersion?.let { " ・ $it" } ?: "")
                        state.conn == ConnState.CONNECTING -> "接続しています…"
                        state.conn == ConnState.SETUP -> "準備しています…"
                        state.rememberedAddress != null -> "未接続（自動で再接続します）"
                        else -> "未接続（MACアドレス未登録）"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "時刻同期: ${formatTime(state.lastSyncMillis)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        state.battery?.let { battery ->
            Column {
                Row {
                    Text(
                        "バッテリー",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f)
                    )
                    Text("$battery%", style = MaterialTheme.typography.titleSmall)
                }
                Spacer(Modifier.height(6.dp))
                LinearWavyProgressIndicator(
                    progress = { battery / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        when (state.conn) {
            ConnState.READY -> {
                ButtonGroup(
                    overflowIndicator = { menuState ->
                        FilledIconButton(
                            onClick = {
                                if (menuState.isShowing) menuState.dismiss()
                                else menuState.show()
                            }
                        ) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "その他")
                        }
                    }
                ) {
                    clickableItem(
                        onClick = { WatchManager.syncTime() },
                        label = "時刻同期",
                        icon = { Icon(Icons.Filled.Schedule, contentDescription = null) }
                    )
                    clickableItem(
                        onClick = { WatchManager.findWatch() },
                        label = "探す",
                        icon = { Icon(Icons.Filled.Vibration, contentDescription = null) }
                    )
                    clickableItem(
                        onClick = { WatchManager.refreshData() },
                        label = "更新",
                        icon = { Icon(Icons.Filled.Refresh, contentDescription = null) }
                    )
                }
                TextButton(onClick = { WatchManager.disconnect() }) {
                    Icon(Icons.Filled.LinkOff, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("切断する")
                }
            }
            ConnState.CONNECTING, ConnState.SETUP -> {
                OutlinedButton(onClick = { WatchManager.disconnect() }) {
                    Text("キャンセル")
                }
            }
            ConnState.DISCONNECTED -> {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (state.rememberedAddress != null) {
                        Button(
                            onClick = {
                                if (WatchManager.hasBluetoothPermission()) {
                                    WatchManager.connectSaved()
                                } else {
                                    permissionLauncher.launch(bluetoothPermissions())
                                }
                            },
                            enabled = state.bluetoothOn
                        ) {
                            Icon(Icons.Filled.Link, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("再接続")
                        }
                        FilledTonalButton(onClick = goToSettings) {
                            Icon(Icons.Filled.Bluetooth, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("MACを変更")
                        }
                    } else {
                        Button(onClick = goToSettings) {
                            Icon(Icons.Filled.Bluetooth, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("設定でMACアドレスを入力")
                        }
                    }
                }
                if (!state.bluetoothOn) {
                    Text(
                        "スマホのBluetoothをオンにしてください。",
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricCard(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    title: String,
    value: String,
    subtitle: String,
    onClick: (() -> Unit)? = null
) {
    val cardModifier = modifier
    val shape = MaterialTheme.shapes.extraLarge
    val colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    )
    val body: @Composable () -> Unit = {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    icon, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(title, style = MaterialTheme.typography.titleSmall)
            }
            Text(
                value,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    if (onClick != null) {
        Card(onClick = onClick, modifier = cardModifier, shape = shape, colors = colors) {
            body()
        }
    } else {
        Card(modifier = cardModifier, shape = shape, colors = colors) {
            body()
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

// ---------- notifications ----------

private data class AppEntry(
    val packageName: String,
    val label: String,
    val icon: Drawable?
)

private fun loadLaunchableApps(context: Context): List<AppEntry> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = try {
        if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
    } catch (_: Exception) {
        emptyList()
    }
    return resolved
        .mapNotNull { it.activityInfo?.packageName }
        .distinct()
        .filter { it != context.packageName }
        .map { pkg ->
            val label = try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Exception) {
                pkg
            }
            val icon = try {
                pm.getApplicationIcon(pkg)
            } catch (_: Exception) {
                null
            }
            AppEntry(pkg, label, icon)
        }
        .sortedBy { it.label.lowercase() }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NotificationsScreen(modifier: Modifier) {
    val context = LocalContext.current
    val state by WatchManager.state.collectAsStateWithLifecycle()
    val settings by Prefs.settings.collectAsStateWithLifecycle()
    val forwarded by WatchManager.forwarded.collectAsStateWithLifecycle()
    val tick = rememberResumeTick()
    val listenerEnabled = remember(tick) { notificationAccessEnabled(context) }
    val listenerBound by NotificationForwarderService.bound.collectAsStateWithLifecycle()
    val listenerState = listenerUiState(listenerEnabled, listenerBound)
    val lastReceived by Prefs.lastNotificationReceivedMillis.collectAsStateWithLifecycle()
    val lastForwarded by Prefs.lastNotificationForwardedMillis.collectAsStateWithLifecycle()
    var rebindFeedback by remember { mutableStateOf<String?>(null) }

    var apps by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var appsLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { loadLaunchableApps(context) }
        appsLoaded = true
    }
    var query by remember { mutableStateOf("") }
    val visibleApps = remember(apps, query) {
        if (query.isBlank()) apps
        else apps.filter {
            it.label.contains(query, ignoreCase = true) ||
                it.packageName.contains(query, ignoreCase = true)
        }
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            SectionCard(
                containerColor = when (listenerState) {
                    ListenerUiState.BOUND ->
                        MaterialTheme.colorScheme.surfaceContainerLow
                    ListenerUiState.PERMISSION_NOT_BOUND ->
                        MaterialTheme.colorScheme.tertiaryContainer
                    ListenerUiState.NO_PERMISSION ->
                        MaterialTheme.colorScheme.errorContainer
                }
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        when (listenerState) {
                            ListenerUiState.BOUND -> Icons.Filled.Notifications
                            ListenerUiState.PERMISSION_NOT_BOUND ->
                                Icons.Filled.LinkOff
                            ListenerUiState.NO_PERMISSION ->
                                Icons.Filled.NotificationsOff
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when (listenerState) {
                                ListenerUiState.BOUND -> "リスナー: 接続中"
                                ListenerUiState.PERMISSION_NOT_BOUND ->
                                    "リスナー: 未接続（許可済み）"
                                ListenerUiState.NO_PERMISSION ->
                                    "通知アクセスが必要です"
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            when (listenerState) {
                                ListenerUiState.BOUND ->
                                    "スマホの通知を受け取ってウォッチへ転送できます"
                                ListenerUiState.PERMISSION_NOT_BOUND ->
                                    "通知アクセスは許可されていますが、リスナーが" +
                                        "接続されていないため通知を受け取れていません"
                                ListenerUiState.NO_PERMISSION ->
                                    "設定でWatchLinkの通知アクセスを許可してください"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    when (listenerState) {
                        ListenerUiState.NO_PERMISSION -> {
                            Button(onClick = { openNotificationAccessSettings(context) }) {
                                Text("設定を開く")
                            }
                        }
                        ListenerUiState.PERMISSION_NOT_BOUND -> {
                            Button(onClick = {
                                val sent = NotificationForwarderService
                                    .requestRebindManual(context)
                                rebindFeedback = if (sent) {
                                    "再接続を要求しました。数秒待って" +
                                        "「リスナー: 接続中」に変わるか確認してください"
                                } else {
                                    "再接続要求に失敗しました。設定で通知アクセスを" +
                                        "一度オフ→オンし直してください"
                                }
                            }) {
                                Text("リスナーを再接続")
                            }
                        }
                        ListenerUiState.BOUND -> {}
                    }
                }
                rebindFeedback?.let { feedback ->
                    Text(
                        feedback,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    "最後に通知を受け取った時刻: " +
                        formatDateTime(lastReceived, "まだありません"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "最後にウォッチへ転送した時刻: " +
                        formatDateTime(lastForwarded, "まだありません"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                HorizontalDivider()
                SwitchRow(
                    icon = Icons.Filled.Notifications,
                    title = "通知をウォッチへ転送",
                    subtitle = "オフにすると一切転送しません",
                    checked = settings.notificationForwarding,
                    onCheckedChange = { Prefs.setNotificationForwarding(it) }
                )
                HorizontalDivider()
                SwitchRow(
                    icon = Icons.Filled.Vibration,
                    title = "通知時にウォッチを鳴らす",
                    subtitle = "通知のあとに「時計を探す」を鳴らして気づきやすくします。" +
                        "短時間に続いた通知は1回にまとめます",
                    checked = settings.ringOnNotification,
                    onCheckedChange = { Prefs.setRingOnNotification(it) }
                )
                if (settings.ringOnNotification) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "鳴らす回数",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        (1..3).forEach { count ->
                            FilterChip(
                                selected = settings.ringRepeatCount == count,
                                onClick = { Prefs.setRingRepeatCount(count) },
                                label = { Text("${count}回") }
                            )
                        }
                    }
                }
                FilledTonalButton(
                    onClick = {
                        WatchManager.sendWatchNotification(
                            NotificationLogic.Type.OTHER,
                            "WatchLink\nテスト通知です",
                            "WatchLink",
                            isTest = true
                        )
                    },
                    enabled = state.conn == ConnState.READY
                ) {
                    Text(
                        if (state.conn == ConnState.READY) "テスト通知をウォッチへ送る"
                        else "テスト通知（未接続）"
                    )
                }
                Text(
                    if (settings.ringOnNotification)
                        "テスト通知でもウォッチが鳴ります"
                    else
                        "「通知時にウォッチを鳴らす」がオフのため、テスト通知では鳴りません",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (forwarded.isNotEmpty()) {
            item {
                SectionCard {
                    Text("最近の通知（結果つき）", style = MaterialTheme.typography.titleMedium)
                    forwarded.take(12).forEach { item ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                when {
                                    item.outcome.startsWith("転送") ->
                                        Icons.Filled.CheckCircle
                                    item.outcome.startsWith("保留") ->
                                        Icons.Filled.Schedule
                                    else -> Icons.Filled.NotificationsOff
                                },
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    item.text.replace("\n", " ・ "),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2
                                )
                                Text(
                                    "${item.appLabel} ・ ${formatTime(item.atMillis)}" +
                                        " ・ ${item.outcome}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("アプリごとの転送", style = MaterialTheme.typography.titleLarge)
                Text(
                    "オフにしたアプリの通知はウォッチへ送りません。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("アプリを検索") },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (!appsLoaded) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        LoadingIndicator(Modifier.size(28.dp))
                        Text("アプリ一覧を読み込み中…")
                    }
                }
            }
        }

        items(visibleApps, key = { it.packageName }) { app ->
            val enabled = app.packageName !in settings.disabledPackages
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (app.icon != null) {
                        AndroidView(
                            factory = { ctx -> ImageView(ctx) },
                            update = { it.setImageDrawable(app.icon) },
                            modifier = Modifier.size(40.dp)
                        )
                        Spacer(Modifier.width(14.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(app.label, style = MaterialTheme.typography.titleMedium)
                        Text(
                            app.packageName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { Prefs.setAppForwarding(app.packageName, it) }
                    )
                }
            }
        }
    }
}

// ---------- settings ----------

@Composable
fun SettingsScreen(modifier: Modifier, openDiagnostics: () -> Unit) {
    val context = LocalContext.current
    val state by WatchManager.state.collectAsStateWithLifecycle()
    val settings by Prefs.settings.collectAsStateWithLifecycle()
    val tick = rememberResumeTick()
    var confirmForget by remember { mutableStateOf(false) }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("ウォッチの登録を解除しますか？") },
            text = {
                Text("接続を切り、保存したMACアドレスを削除して自動再接続と常駐を止めます。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmForget = false
                        WatchManager.forget()
                    }
                ) { Text("解除する") }
            },
            dismissButton = {
                TextButton(onClick = { confirmForget = false }) { Text("キャンセル") }
            }
        )
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item { MacAddressCard(state) }

        item {
            SectionCard {
                Text("同期と接続", style = MaterialTheme.typography.titleLarge)
                SwitchRow(
                    icon = Icons.Filled.Schedule,
                    title = "接続時に時刻を同期",
                    subtitle = "接続のたびにウォッチの時刻を合わせます",
                    checked = settings.autoTimeSync,
                    onCheckedChange = { Prefs.setAutoTimeSync(it) }
                )
                SwitchRow(
                    icon = Icons.Filled.Link,
                    title = "自動再接続",
                    subtitle = "切断したら自動でつなぎ直します",
                    checked = settings.autoReconnect,
                    onCheckedChange = {
                        Prefs.setAutoReconnect(it)
                        WatchManager.applyKeepAliveSettings()
                    }
                )
                SwitchRow(
                    icon = Icons.Filled.Notifications,
                    title = "通知をウォッチへ転送",
                    subtitle = "アプリごとの設定は「通知」タブにあります",
                    checked = settings.notificationForwarding,
                    onCheckedChange = { Prefs.setNotificationForwarding(it) }
                )
                SwitchRow(
                    icon = Icons.Filled.Vibration,
                    title = "通知時にウォッチを鳴らす",
                    subtitle = "通知のあとに「時計を探す」を鳴らします。回数は「通知」タブで変更できます",
                    checked = settings.ringOnNotification,
                    onCheckedChange = { Prefs.setRingOnNotification(it) }
                )
            }
        }

        item { BackgroundPersistenceCard(tick) }

        item {
            SectionCard {
                Text("ウォッチ", style = MaterialTheme.typography.titleLarge)
                InfoRow(
                    "登録中のウォッチ",
                    state.rememberedName ?: state.rememberedAddress ?: "未登録"
                )
                InfoRow("最終時刻同期", formatTime(state.lastSyncMillis))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(
                        onClick = { WatchManager.bond() },
                        enabled = state.conn == ConnState.READY
                    ) {
                        Icon(Icons.Filled.Bluetooth, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("ボンド")
                    }
                    if (state.rememberedAddress != null) {
                        OutlinedButton(onClick = { confirmForget = true }) {
                            Text("登録を解除")
                        }
                    }
                }
                Text(
                    "通知や時刻同期に反応しない機種では、ボンドが必要な場合があります。" +
                        "ウォッチ側に確認が出たら許可してください。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            SectionCard {
                Text("このアプリについて", style = MaterialTheme.typography.titleLarge)
                Text(
                    "WatchLink 1.2.0（非公式）\n" +
                        "本家サーバーには一切接続しません。インターネット権限自体が無く、" +
                        "Bluetoothとスマホ内だけの処理で動きます。",
                    style = MaterialTheme.typography.bodyLarge
                )
                OutlinedButton(onClick = openDiagnostics) {
                    Text("診断ログを見る")
                }
            }
        }
    }
}

/**
 * MAC address entry (v1.1.0: connection is by MAC, never by scanning).
 * Accepts AA:BB:CC:DD:EE:FF / aa-bb-… / aabbccddeeff and normalizes.
 */
@Composable
private fun MacAddressCard(state: WatchState) {
    var input by remember(state.rememberedAddress) {
        mutableStateOf(state.rememberedAddress ?: "")
    }
    var error by remember { mutableStateOf<String?>(null) }
    var savedMessage by remember { mutableStateOf<String?>(null) }

    fun submit(connectNow: Boolean) {
        val normalized = MacAddress.normalize(input)
        if (normalized == null) {
            error = "MACアドレスの形式が正しくありません。" +
                "16進数12桁で入力してください（例: AA:BB:CC:DD:EE:FF）"
            savedMessage = null
            return
        }
        error = null
        input = normalized
        if (WatchManager.saveMac(normalized, connectNow)) {
            savedMessage = if (connectNow) "保存して接続しています…" else "保存しました"
        }
    }

    SectionCard {
        Text("ウォッチのMACアドレス", style = MaterialTheme.typography.titleLarge)
        Text(
            "スキャンではなく、このMACアドレスへ直接接続します。" +
                "小文字・ハイフン区切り・区切りなしでも入力できます。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = input,
            onValueChange = {
                input = it
                error = null
                savedMessage = null
            },
            label = { Text("Bluetooth MACアドレス") },
            placeholder = { Text("AA:BB:CC:DD:EE:FF") },
            singleLine = true,
            isError = error != null,
            supportingText = {
                when {
                    error != null -> Text(error!!)
                    savedMessage != null -> Text(savedMessage!!)
                    state.rememberedAddress != null -> Text(
                        "保存済み: ${state.rememberedAddress} ・ " + when (state.conn) {
                            ConnState.READY -> "接続中"
                            ConnState.CONNECTING, ConnState.SETUP -> "接続中…"
                            ConnState.DISCONNECTED -> "未接続"
                        }
                    )
                    else -> Text("未登録です")
                }
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                keyboardType = KeyboardType.Ascii,
                autoCorrectEnabled = false
            ),
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { submit(connectNow = true) }) {
                Icon(Icons.Filled.Link, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("保存して接続")
            }
            FilledTonalButton(onClick = { submit(connectNow = false) }) {
                Text("保存のみ")
            }
        }
        Text(
            "MACアドレスの調べ方:\n" +
                "・ウォッチ本体の設定 → このデバイスについて / デバイス情報\n" +
                "・本家アプリのデバイス情報画面\n" +
                "・ペアリング済みならスマホのBluetooth設定でウォッチの詳細を開く\n" +
                "接続前に本家アプリとテスト用アプリは終了しておいてください。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * Background-persistence checklist, tailored to the phone maker.
 * Xiaomi/Samsung kill background apps hard; each row opens the exact
 * settings page that matters (with graceful fallbacks).
 */
@Composable
private fun BackgroundPersistenceCard(tick: Int) {
    val context = LocalContext.current
    val settings by Prefs.settings.collectAsStateWithLifecycle()
    val batteryExempt = remember(tick) { BackgroundGuide.isBatteryExempt(context) }
    val listenerEnabled = remember(tick) { notificationAccessEnabled(context) }
    val maker = BackgroundGuide.maker

    SectionCard {
        Text("バックグラウンドで止まらないために", style = MaterialTheme.typography.titleLarge)
        Text(
            when (maker) {
                MakerFamily.XIAOMI ->
                    "Xiaomi（MIUI/HyperOS）は裏のアプリを強く止めます。" +
                        "下の項目をすべて設定してください。"
                MakerFamily.SAMSUNG ->
                    "Samsung（One UI）は裏のアプリを強く止めます。" +
                        "下の項目をすべて設定してください。"
                MakerFamily.OTHER ->
                    "接続を維持するため、下の項目を設定してください。"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SwitchRow(
            icon = Icons.Filled.Watch,
            title = "常駐して接続を維持",
            subtitle = "フォアグラウンドサービス＋自動復帰で裏でも動き続けます",
            checked = settings.keepAlive,
            onCheckedChange = {
                Prefs.setKeepAlive(it)
                WatchManager.applyKeepAliveSettings()
            }
        )
        HorizontalDivider()
        GuideRow(
            done = batteryExempt,
            title = "バッテリー最適化の除外",
            subtitle = if (batteryExempt) "除外済みです"
            else "「許可」を押してWatchLinkを除外してください",
            actionLabel = if (batteryExempt) "設定を開く" else "許可する",
            onAction = { BackgroundGuide.requestBatteryExemption(context) }
        )
        GuideRow(
            done = listenerEnabled,
            title = "通知へのアクセス",
            subtitle = if (listenerEnabled) "許可済みです"
            else "通知転送に必要です。切れたら自動で再バインドも試みます",
            actionLabel = "設定を開く",
            onAction = { openNotificationAccessSettings(context) }
        )
        when (maker) {
            MakerFamily.XIAOMI -> {
                GuideRow(
                    done = null,
                    title = "自動起動を許可（Xiaomi）",
                    subtitle = "開いた画面でWatchLinkの自動起動をONにしてください",
                    actionLabel = "開く",
                    onAction = { BackgroundGuide.openXiaomiAutostart(context) }
                )
                GuideRow(
                    done = null,
                    title = "バッテリーセーバーを「制限なし」に（Xiaomi）",
                    subtitle = "開いた画面でWatchLinkを「制限なし」にしてください",
                    actionLabel = "開く",
                    onAction = { BackgroundGuide.openXiaomiBattery(context) }
                )
                Text(
                    "さらに: 最近のアプリ画面でWatchLinkを長押し → ロック（鍵マーク）" +
                        "しておくと、まとめて消しても残ります。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            MakerFamily.SAMSUNG -> {
                GuideRow(
                    done = null,
                    title = "バッテリーを「制限なし」に（Samsung）",
                    subtitle = "設定 → アプリ → WatchLink → バッテリー → 制限なし",
                    actionLabel = "開く",
                    onAction = { BackgroundGuide.openAppDetails(context) }
                )
                GuideRow(
                    done = null,
                    title = "「スリープさせないアプリ」に追加（Samsung）",
                    subtitle = "デバイスケア → バッテリー → バックグラウンド使用制限 → " +
                        "スリープさせないアプリ にWatchLinkを追加してください",
                    actionLabel = "開く",
                    onAction = { BackgroundGuide.openSamsungBattery(context) }
                )
                Text(
                    "さらに: 最近のアプリ画面でWatchLinkを長押し → " +
                        "「開いたままにする」を選ぶと残りやすくなります。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            MakerFamily.OTHER -> {
                GuideRow(
                    done = null,
                    title = "バッテリー設定を確認",
                    subtitle = "WatchLinkのバックグラウンド動作を制限しないでください",
                    actionLabel = "開く",
                    onAction = { BackgroundGuide.openBatterySettings(context) }
                )
            }
        }
    }
}

@Composable
private fun GuideRow(
    done: Boolean?,
    title: String,
    subtitle: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (done == true) Icons.Filled.CheckCircle else Icons.Filled.BatteryFull,
            contentDescription = null,
            tint = if (done == true) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        FilledTonalButton(onClick = onAction) { Text(actionLabel) }
    }
}

// ---------- diagnostics (secondary) ----------

@Composable
fun DiagnosticsScreen(modifier: Modifier) {
    val log by WatchManager.log.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val crashLog = remember { CrashLog.read(context) }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        item {
            Text(
                "うまく動かないときは、このログを開発者に見せてください。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
        }
        if (crashLog != null) {
            item {
                Text(
                    "前回のクラッシュログ",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error
                )
                Text(
                    crashLog,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.height(8.dp))
            }
        }
        items(log) { line ->
            Text(
                line,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}
