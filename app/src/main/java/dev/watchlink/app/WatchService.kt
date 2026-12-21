package dev.watchlink.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat

/**
 * Foreground service (connectedDevice) — the always-on anchor that keeps
 * the BLE connection and auto-reconnect alive while the UI is closed,
 * including on Xiaomi/Samsung where background processes are killed
 * aggressively.
 *
 * Layers, all gated by [WatchManager.shouldKeepAlive] so an explicit
 * user disconnect / setting-off is never fought:
 * - START_STICKY + ongoing low-importance notification (state + 切断).
 * - A 60s watchdog loop that revives a dropped connection.
 * - onTaskRemoved (swiped from recents): immediate restart attempt plus
 *   an AlarmManager backstop a few seconds later.
 * - Boot / package-replaced receiver and a 15-min WorkManager revival
 *   worker cover process death and reboots.
 */
class WatchService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val watchdog = object : Runnable {
        override fun run() {
            if (!WatchManager.shouldKeepAlive()) {
                stopSelf()
                return
            }
            WatchManager.watchdogTick()
            NotificationForwarderService.ensureBound(this@WatchService)
            refreshNotification(this@WatchService)
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        WatchManager.init(this)
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // If we were started with startForegroundService(), the system
        // kills the app with ForegroundServiceDidNotStartInTimeException
        // unless startForeground() is called promptly — so foreground
        // FIRST, before any early return (nothing to keep alive).
        // v1.1.1 hardening; start() also refuses to launch the FGS at
        // all when BLUETOOTH_CONNECT is not granted, because Android 14+
        // rejects the connectedDevice type without it.
        // Exception: the 切断 notification action arrives via plain
        // startService() while already foregrounded, so it may skip
        // straight to disconnecting.
        if (intent?.action == ACTION_DISCONNECT && running) {
            WatchManager.disconnect()
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel(this)
        try {
            val notification = buildNotification(this)
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            WatchManager.log("フォアグラウンドサービス開始失敗: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_DISCONNECT) {
            WatchManager.disconnect()
            stopSelf()
            return START_NOT_STICKY
        }
        Prefs.init(this)
        if (!WatchManager.shouldKeepAlive()) {
            // Nothing to keep alive (no MAC / user turned it off).
            stopSelf()
            return START_NOT_STICKY
        }
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
        WatchManager.maybeAutoReconnect(immediate = true)
        return START_STICKY
    }

    /**
     * Swiped away from recents — on Xiaomi this is exactly when the
     * process gets killed. Restart right away and arm an alarm backstop.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Prefs.init(this)
        if (WatchManager.shouldKeepAlive()) {
            WatchManager.log("タスク削除を検出: 常駐サービスを再起動します")
            scheduleRestart(this, delayMs = 3_000)
            start(this)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacks(watchdog)
        // If the system killed us while we should be alive, arm the
        // alarm backstop (START_STICKY alone is unreliable on MIUI).
        try {
            Prefs.init(this)
            if (WatchManager.shouldKeepAlive()) scheduleRestart(this, delayMs = 5_000)
        } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "watch_connection"
        private const val NOTIFICATION_ID = 1001
        private const val WATCHDOG_INTERVAL_MS = 60_000L
        private const val RESTART_REQUEST_CODE = 2001
        const val ACTION_DISCONNECT = "dev.watchlink.app.action.DISCONNECT"
        const val ACTION_RESTART = "dev.watchlink.app.action.RESTART"

        @Volatile
        var running: Boolean = false
            private set

        /**
         * Starts the service if possible. Background-start restrictions
         * (Android 12+) may reject this from some entry points; the BLE
         * pending connection and the other revival layers still apply,
         * and battery-optimization exemption (which we ask the user for)
         * is itself an exemption from those restrictions.
         */
        fun start(context: Context) {
            // Android 14+ rejects a connectedDevice FGS when
            // BLUETOOTH_CONNECT is not granted (SecurityException from
            // startForeground, then DidNotStartInTime kill). Do not
            // launch the FGS at all in that state; the pending
            // autoConnect GATT and the next UI open still apply, and
            // ensureKeepAlive() retries once permission is granted.
            if (Build.VERSION.SDK_INT >= 31 &&
                context.checkSelfPermission(
                    android.Manifest.permission.BLUETOOTH_CONNECT
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                WatchManager.log("Bluetooth権限が無いため常駐サービス開始を保留")
                return
            }
            try {
                val intent = Intent(context, WatchService::class.java)
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                WatchManager.log("サービス開始を保留: ${e.javaClass.simpleName}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, WatchService::class.java))
            } catch (_: Exception) {}
        }

        /** AlarmManager backstop that revives the service after a kill. */
        fun scheduleRestart(context: Context, delayMs: Long) {
            try {
                val alarm = context.getSystemService(Context.ALARM_SERVICE)
                    as? AlarmManager ?: return
                val pending = PendingIntent.getBroadcast(
                    context, RESTART_REQUEST_CODE,
                    Intent(context, RestartReceiver::class.java)
                        .setAction(ACTION_RESTART),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                // Inexact on purpose: no SCHEDULE_EXACT_ALARM permission,
                // a few seconds of slop is fine for revival.
                alarm.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + delayMs,
                    pending
                )
            } catch (_: Exception) {}
        }

        fun cancelRestart(context: Context) {
            try {
                val alarm = context.getSystemService(Context.ALARM_SERVICE)
                    as? AlarmManager ?: return
                val pending = PendingIntent.getBroadcast(
                    context, RESTART_REQUEST_CODE,
                    Intent(context, RestartReceiver::class.java)
                        .setAction(ACTION_RESTART),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
                )
                if (pending != null) {
                    alarm.cancel(pending)
                    pending.cancel()
                }
            } catch (_: Exception) {}
        }

        fun refreshNotification(context: Context) {
            if (!running) return
            ensureChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            try {
                nm.notify(NOTIFICATION_ID, buildNotification(context))
            } catch (_: Exception) {}
        }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID, "ウォッチ接続", NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "スマートウォッチとの接続状態（常駐）"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }

        private fun buildNotification(context: Context): Notification {
            val state = WatchManager.state.value
            val name = state.deviceName ?: state.rememberedName ?: "ウォッチ"
            val text = when (state.conn) {
                ConnState.READY -> "$name と接続中" +
                    (state.battery?.let { " ・ バッテリー $it%" } ?: "")
                ConnState.CONNECTING, ConnState.SETUP -> "$name に接続中…"
                ConnState.DISCONNECTED -> "$name との再接続を待っています"
            }
            val openIntent = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val disconnectIntent = PendingIntent.getService(
                context, 1,
                Intent(context, WatchService::class.java).setAction(ACTION_DISCONNECT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_watch)
                .setContentTitle("WatchLink")
                .setContentText(text)
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(0, "切断", disconnectIntent)
                .build()
        }
    }
}

/** Alarm backstop receiver: revive FGS + connection after a kill. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Prefs.init(context)
        if (!WatchManager.shouldKeepAlive()) return
        WatchManager.init(context)
        WatchManager.log("再起動アラーム: 常駐サービスを復帰")
        WatchService.start(context)
        WatchManager.maybeAutoReconnect(immediate = true)
        KeepAliveWorker.schedule(context)
    }
}

/**
 * After reboot / app update, resume auto-reconnect to the saved MAC.
 * QUICKBOOT_POWERON covers HTC/Xiaomi-style quick boot on some ROMs.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED -> Unit
            else -> return
        }
        Prefs.init(context)
        if (!WatchManager.shouldKeepAlive()) return
        WatchManager.init(context)
        WatchManager.log("ブート/更新を検出: 自動再接続を開始")
        WatchService.start(context)
        WatchManager.maybeAutoReconnect(immediate = true)
        KeepAliveWorker.schedule(context)
        NotificationForwarderService.ensureBound(context)
    }
}
