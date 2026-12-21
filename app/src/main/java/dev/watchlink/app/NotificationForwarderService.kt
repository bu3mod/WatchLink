package dev.watchlink.app

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Forwards phone notifications to the watch (core feature).
 *
 * Reliability (v1.2.1 — intermittent misses existed before the ring
 * feature): every decision is recorded in history with its reason,
 * low-importance (but not minimum) notifications are forwarded,
 * messaging-style extras are read, identity includes key+postTime so
 * updated/repeated messages are not deduped away, and on (re)bind the
 * listener catches up on still-visible recent notifications it missed
 * while Xiaomi/Samsung had it unbound.
 */
class NotificationForwarderService : NotificationListenerService() {

    private val deduper = NotificationDeduper()
    private val labelCache = HashMap<String, String>()

    override fun onListenerConnected() {
        setBound(true)
        WatchManager.init(this)
        WatchManager.log("通知リスナー接続")
        WatchManager.maybeAutoReconnect(immediate = true)
        catchUpMissed()
    }

    override fun onListenerDisconnected() {
        setBound(false)
        WatchManager.log("通知リスナー切断。再バインドを要求します")
        requestRebindThrottled(this, source = "切断コールバック")
    }

    companion object {
        private val _bound = MutableStateFlow(false)

        /**
         * Actual bind state, live for the UI (v1.2.2). Permission
         * granted alone must never be shown as "forwarding works".
         */
        val bound: StateFlow<Boolean> = _bound.asStateFlow()

        val connected: Boolean get() = _bound.value

        private fun setBound(value: Boolean) {
            _bound.value = value
        }

        private const val CATCH_UP_WINDOW_MILLIS = 5 * 60_000L
        private const val CATCH_UP_MAX = 5

        @Volatile
        private var lastRebindAttemptMillis: Long = 0L

        fun permissionGranted(context: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)

        /**
         * Automatic healing (app open / watchdog / worker): request a
         * rebind when permission is granted but the service is unbound,
         * throttled so the layers cannot spam the system.
         */
        fun ensureBound(context: Context) {
            try {
                if (connected) return
                if (!permissionGranted(context)) return
                requestRebindThrottled(context, source = "自動復帰")
            } catch (_: Exception) {}
        }

        /** Manual button: always attempts, returns whether it was sent. */
        fun requestRebindManual(context: Context): Boolean {
            WatchManager.init(context)
            return try {
                lastRebindAttemptMillis = System.currentTimeMillis()
                requestRebind(
                    ComponentName(context, NotificationForwarderService::class.java)
                )
                WatchManager.log("通知リスナーの再接続を手動で要求")
                true
            } catch (e: Exception) {
                WatchManager.log("通知リスナー再接続要求に失敗: ${e.message}")
                false
            }
        }

        private fun requestRebindThrottled(context: Context, source: String) {
            val now = System.currentTimeMillis()
            if (!RebindThrottle.shouldRequest(lastRebindAttemptMillis, now)) {
                WatchManager.log("通知リスナー再バインド要求を抑制（直近に要求済み）: $source")
                return
            }
            try {
                lastRebindAttemptMillis = now
                WatchManager.log("通知リスナーが未接続のため再バインド要求: $source")
                requestRebind(
                    ComponentName(context, NotificationForwarderService::class.java)
                )
            } catch (e: Exception) {
                WatchManager.log("通知リスナー再バインド要求に失敗: ${e.message}")
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        try {
            handle(sbn, isCatchUp = false)
        } catch (e: Exception) {
            WatchManager.log("通知転送エラー: ${e.message}")
        }
    }

    /**
     * Notifications posted while the listener was dead are still in the
     * shade: forward the recent unseen ones (newest last) so a kill by
     * battery management does not silently eat them.
     */
    private fun catchUpMissed() {
        try {
            val now = System.currentTimeMillis()
            val recent = (activeNotifications ?: emptyArray())
                .filter { now - it.postTime in 0..CATCH_UP_WINDOW_MILLIS }
                .sortedBy { it.postTime }
                .takeLast(CATCH_UP_MAX)
            if (recent.isEmpty()) return
            WatchManager.log("通知リスナー復帰: 直近${recent.size}件を確認")
            recent.forEach { sbn ->
                try { handle(sbn, isCatchUp = true) } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            WatchManager.log("通知キャッチアップ失敗: ${e.message}")
        }
    }

    private fun handle(sbn: StatusBarNotification, isCatchUp: Boolean) {
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        Prefs.init(this)
        // Diagnostic (v1.2.2): the listener SAW this notification,
        // recorded before any filtering. If this timestamp does not
        // advance, pickup is broken; if it advances but the watch
        // gets nothing, filtering/sending is.
        Prefs.recordNotificationReceived(
            if (isCatchUp && sbn.postTime > 0) sbn.postTime
            else System.currentTimeMillis()
        )
        val settings = Prefs.settings.value
        val appLabel = appLabel(pkg)
        val notification = sbn.notification ?: return
        val flags = notification.flags
        val category = notification.category

        val extras = notification.extras
        val title = firstText(extras,
            Notification.EXTRA_TITLE, Notification.EXTRA_TITLE_BIG)
        val body = extractBody(notification, extras)
        val watchText = NotificationLogic.buildWatchText(appLabel, title, body)

        var importance: Int? = null
        try {
            val ranking = Ranking()
            if (currentRanking?.getRanking(sbn.key, ranking) == true) {
                importance = ranking.importance
            }
        } catch (_: Exception) {}

        val reason = NotificationFilter.reason(
            forwardingEnabled = settings.notificationForwarding,
            appEnabled = pkg !in settings.disabledPackages,
            isGroupSummary = flags and Notification.FLAG_GROUP_SUMMARY != 0,
            isOngoing = flags and Notification.FLAG_ONGOING_EVENT != 0,
            category = category,
            importance = importance,
            hasText = watchText.isNotBlank()
        )
        if (reason != null) {
            // Catch-up re-scans the shade; do not spam history with
            // exclusions for notifications already sitting there.
            if (!isCatchUp) {
                WatchManager.recordExclusion(
                    appLabel, watchText.ifBlank { appLabel }, reason
                )
            }
            return
        }

        // Identity = instance (key+postTime), not content: a second
        // identical message, or an update carrying a new message, is
        // a new notification and must forward + ring.
        val instanceId = notificationInstanceId(pkg, sbn.key, sbn.postTime)
        val seen = Prefs.seenNotificationIds()
        if (instanceId in seen) {
            if (!isCatchUp) {
                WatchManager.recordExclusion(appLabel, watchText, FilterReason.DUPLICATE)
            }
            return
        }
        val dedupeKey = "$instanceId|$watchText"
        if (deduper.isDuplicate(dedupeKey, System.currentTimeMillis())) {
            WatchManager.recordExclusion(appLabel, watchText, FilterReason.DUPLICATE)
            return
        }
        seen.add(instanceId)
        Prefs.saveSeenNotificationIds(seen)

        WatchManager.init(this)
        val type = NotificationLogic.typeFor(pkg, category)
        val arrivedAt = if (sbn.postTime in 1..System.currentTimeMillis()) {
            sbn.postTime
        } else {
            System.currentTimeMillis()
        }
        WatchManager.log(
            "通知転送${if (isCatchUp) "（キャッチアップ）" else ""}: $appLabel type=$type"
        )
        WatchManager.sendWatchNotification(type, watchText, appLabel,
            arrivedAtMillis = arrivedAt)
    }

    private fun firstText(extras: Bundle?, vararg keys: String): String? {
        if (extras == null) return null
        for (key in keys) {
            val v = try {
                extras.getCharSequence(key)?.toString()
            } catch (_: Exception) { null }
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    private fun extractBody(notification: Notification, extras: Bundle?): String? {
        if (extras == null) return notification.tickerText?.toString()
        val candidates = mutableListOf<String>()
        // MessagingStyle: latest message (some chat apps put text only here).
        try {
            @Suppress("DEPRECATION")
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            messages?.lastOrNull()?.let { parcel ->
                (parcel as? Bundle)?.let { bundle ->
                    val sender = bundle.getCharSequence("sender")?.toString()
                    val text = bundle.getCharSequence("text")?.toString()
                    if (!text.isNullOrBlank()) {
                        candidates += if (!sender.isNullOrBlank()) {
                            "$sender: $text"
                        } else text
                    }
                }
            }
        } catch (_: Exception) {}
        listOf(
            Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_TEXT,
            Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_INFO_TEXT,
            Notification.EXTRA_SUMMARY_TEXT
        ).forEach { key ->
            firstText(extras, key)?.let { candidates += it }
        }
        try {
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.joinToString("\n") { it.toString() }
                ?.takeIf { it.isNotBlank() }?.let { candidates += it }
        } catch (_: Exception) {}
        notification.tickerText?.toString()
            ?.takeIf { it.isNotBlank() }?.let { candidates += it }
        return candidates.maxByOrNull { it.length }
    }

    private fun appLabel(pkg: String): String {
        labelCache[pkg]?.let { return it }
        val label = try {
            val pm = packageManager
            val info = if (Build.VERSION.SDK_INT >= 33) {
                pm.getApplicationInfo(
                    pkg,
                    PackageManager.ApplicationInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
            pm.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg
        }
        labelCache[pkg] = label
        return label
    }

}
