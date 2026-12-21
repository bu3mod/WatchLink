package dev.watchlink.app

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** User settings, persisted locally. Nothing ever leaves the phone. */
data class Settings(
    val notificationForwarding: Boolean = true,
    /** Packages the user explicitly turned OFF (default: forward). */
    val disabledPackages: Set<String> = emptySet(),
    val autoTimeSync: Boolean = true,
    val autoReconnect: Boolean = true,
    /**
     * Keep-alive anchor: foreground service + restart alarms + periodic
     * revival worker, so Xiaomi/Samsung battery management cannot quietly
     * kill the connection. Turning this off stops all of that.
     */
    val keepAlive: Boolean = true,
    /**
     * After forwarding a notification, also send the find-watch command
     * so the watch rings/vibrates noticeably (its own notification buzz
     * is easy to miss). Default ON (v1.2.0, user request).
     */
    val ringOnNotification: Boolean = true,
    /** How many times to ring per notification (1-3). */
    val ringRepeatCount: Int = 1
)

object Prefs {
    private lateinit var prefs: SharedPreferences

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    /**
     * Listener diagnostics (v1.2.2): when the listener last SAW a phone
     * notification (before any filtering) and when one last reached the
     * watch. Persisted so the values survive process death; the gap
     * between them is what separates "not picked up" from "not sent".
     */
    private val _lastNotificationReceivedMillis = MutableStateFlow(0L)
    val lastNotificationReceivedMillis: StateFlow<Long> =
        _lastNotificationReceivedMillis.asStateFlow()

    private val _lastNotificationForwardedMillis = MutableStateFlow(0L)
    val lastNotificationForwardedMillis: StateFlow<Long> =
        _lastNotificationForwardedMillis.asStateFlow()

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext
            .getSharedPreferences("watchlink", Context.MODE_PRIVATE)
        _settings.value = Settings(
            notificationForwarding = prefs.getBoolean(KEY_FORWARD, true),
            disabledPackages = prefs.getStringSet(KEY_DISABLED, emptySet())?.toSet()
                ?: emptySet(),
            autoTimeSync = prefs.getBoolean(KEY_AUTO_TIME, true),
            autoReconnect = prefs.getBoolean(KEY_AUTO_RECONNECT, true),
            keepAlive = prefs.getBoolean(KEY_KEEP_ALIVE, true),
            ringOnNotification = prefs.getBoolean(KEY_RING_ON_NOTIFICATION, true),
            ringRepeatCount = prefs.getInt(KEY_RING_REPEAT_COUNT, 1).coerceIn(1, 3)
        )
        _lastNotificationReceivedMillis.value =
            prefs.getLong(KEY_LAST_NOTIFICATION_RECEIVED, 0L)
        _lastNotificationForwardedMillis.value =
            prefs.getLong(KEY_LAST_NOTIFICATION_FORWARDED, 0L)
        // v1.0.0 -> v1.1.0 migration: the scan flow stored the device
        // address under KEY_ADDRESS; normalize it into the MAC setting.
        val saved = prefs.getString(KEY_ADDRESS, null)
        val migrated = MacAddress.migrateSaved(saved)
        if (saved != null && migrated != saved) {
            if (migrated == null) {
                prefs.edit().remove(KEY_ADDRESS).remove(KEY_NAME).apply()
            } else {
                prefs.edit().putString(KEY_ADDRESS, migrated).apply()
            }
        }
    }

    private fun update(transform: (Settings) -> Settings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit()
            .putBoolean(KEY_FORWARD, next.notificationForwarding)
            .putStringSet(KEY_DISABLED, next.disabledPackages)
            .putBoolean(KEY_AUTO_TIME, next.autoTimeSync)
            .putBoolean(KEY_AUTO_RECONNECT, next.autoReconnect)
            .putBoolean(KEY_KEEP_ALIVE, next.keepAlive)
            .putBoolean(KEY_RING_ON_NOTIFICATION, next.ringOnNotification)
            .putInt(KEY_RING_REPEAT_COUNT, next.ringRepeatCount.coerceIn(1, 3))
            .apply()
    }

    fun setNotificationForwarding(on: Boolean) =
        update { it.copy(notificationForwarding = on) }

    fun setAppForwarding(packageName: String, on: Boolean) = update {
        it.copy(
            disabledPackages = if (on) it.disabledPackages - packageName
            else it.disabledPackages + packageName
        )
    }

    fun setAutoTimeSync(on: Boolean) = update { it.copy(autoTimeSync = on) }
    fun setAutoReconnect(on: Boolean) = update { it.copy(autoReconnect = on) }
    fun setKeepAlive(on: Boolean) = update { it.copy(keepAlive = on) }
    fun setRingOnNotification(on: Boolean) =
        update { it.copy(ringOnNotification = on) }
    fun setRingRepeatCount(count: Int) =
        update { it.copy(ringRepeatCount = count.coerceIn(1, 3)) }

    // ---- remembered watch ----

    val deviceAddress: String? get() = prefs.getString(KEY_ADDRESS, null)
    val deviceName: String? get() = prefs.getString(KEY_NAME, null)

    /**
     * Saves the user-entered MAC (already normalized). The remembered name
     * is kept only when the address is unchanged; a new watch gets its
     * name from the next successful connection.
     */
    fun setMacAddress(address: String) {
        val same = prefs.getString(KEY_ADDRESS, null) == address
        val edit = prefs.edit().putString(KEY_ADDRESS, address)
        if (!same) edit.remove(KEY_NAME)
        edit.apply()
    }

    fun rememberDevice(address: String, name: String?) {
        prefs.edit()
            .putString(KEY_ADDRESS, address)
            .putString(KEY_NAME, name)
            .putBoolean(KEY_MANUAL_DISCONNECT, false)
            .apply()
    }

    fun forgetDevice() {
        prefs.edit()
            .remove(KEY_ADDRESS)
            .remove(KEY_NAME)
            .putBoolean(KEY_MANUAL_DISCONNECT, false)
            .apply()
    }

    /** User pressed 切断: do not auto-reconnect until they connect again. */
    var manualDisconnect: Boolean
        get() = prefs.getBoolean(KEY_MANUAL_DISCONNECT, false)
        set(value) = prefs.edit().putBoolean(KEY_MANUAL_DISCONNECT, value).apply()

    // ---- bond token (same convention as the test app) ----

    fun bondTimeMillis(): Long {
        var t = prefs.getLong(KEY_BOND_TIME, 0L)
        if (t == 0L) {
            t = System.currentTimeMillis()
            prefs.edit().putLong(KEY_BOND_TIME, t).apply()
        }
        return t
    }

    // ---- last known values (shown before the first read completes) ----

    var lastSyncMillis: Long
        get() = prefs.getLong(KEY_LAST_SYNC, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_SYNC, value).apply()

    var lastBattery: Int
        get() = prefs.getInt(KEY_LAST_BATTERY, -1)
        set(value) = prefs.edit().putInt(KEY_LAST_BATTERY, value).apply()

    /** Listener saw a notification (pre-filter). Never moves backwards. */
    fun recordNotificationReceived(millis: Long) {
        if (millis <= _lastNotificationReceivedMillis.value) return
        _lastNotificationReceivedMillis.value = millis
        prefs.edit().putLong(KEY_LAST_NOTIFICATION_RECEIVED, millis).apply()
    }

    /** A phone notification's write to the watch completed. */
    fun recordNotificationForwarded(millis: Long) {
        if (millis <= _lastNotificationForwardedMillis.value) return
        _lastNotificationForwardedMillis.value = millis
        prefs.edit().putLong(KEY_LAST_NOTIFICATION_FORWARDED, millis).apply()
    }

    // ---- persistent notification queue / history / seen instances ----
    // Survive process death so Xiaomi/Samsung kills do not silently
    // drop queued notifications or the decision history (v1.2.1).

    var queueRaw: String?
        get() = prefs.getString(KEY_QUEUE, null)
        set(value) = prefs.edit().putString(KEY_QUEUE, value).apply()

    var historyRaw: String?
        get() = prefs.getString(KEY_HISTORY, null)
        set(value) = prefs.edit().putString(KEY_HISTORY, value).apply()

    fun seenNotificationIds(): MutableSet<String> =
        (prefs.getStringSet(KEY_SEEN, emptySet()) ?: emptySet()).toMutableSet()

    fun saveSeenNotificationIds(ids: Set<String>) {
        // Bounded: keep the most recent ~200 (insertion order approx).
        prefs.edit().putStringSet(KEY_SEEN, ids.toList().takeLast(200).toSet()).apply()
    }

    private const val KEY_QUEUE = "pending_notification_queue"
    private const val KEY_HISTORY = "notification_history"
    private const val KEY_SEEN = "seen_notification_ids"
    private const val KEY_FORWARD = "forward_notifications"
    private const val KEY_DISABLED = "disabled_packages"
    private const val KEY_AUTO_TIME = "auto_time_sync"
    private const val KEY_AUTO_RECONNECT = "auto_reconnect"
    private const val KEY_KEEP_ALIVE = "keep_alive"
    private const val KEY_RING_ON_NOTIFICATION = "ring_on_notification"
    private const val KEY_RING_REPEAT_COUNT = "ring_repeat_count"
    private const val KEY_ADDRESS = "device_address"
    private const val KEY_NAME = "device_name"
    private const val KEY_MANUAL_DISCONNECT = "manual_disconnect"
    private const val KEY_BOND_TIME = "bond_time"
    private const val KEY_LAST_SYNC = "last_sync_millis"
    private const val KEY_LAST_BATTERY = "last_battery"
    private const val KEY_LAST_NOTIFICATION_RECEIVED = "last_notification_received_millis"
    private const val KEY_LAST_NOTIFICATION_FORWARDED = "last_notification_forwarded_millis"
}
