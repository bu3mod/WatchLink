package dev.watchlink.app

/**
 * Notification-listener health as the UI must present it (v1.2.2).
 *
 * Permission granted is NOT the same as the listener being bound:
 * Xiaomi/Samsung battery management can leave the permission in place
 * while the service is dead, and the old UI showed that as healthy
 * (live repro 2026-12-21: phone notification arrived, watch got
 * nothing, test notification worked). The three states must stay
 * visually distinct so one test settles which side is broken.
 */
enum class ListenerUiState {
    /** Notification access not granted in system settings. */
    NO_PERMISSION,

    /** Granted, but NotificationForwarderService is not bound. */
    PERMISSION_NOT_BOUND,

    /** Granted and actually bound: notifications are being received. */
    BOUND
}

fun listenerUiState(permissionGranted: Boolean, bound: Boolean): ListenerUiState =
    when {
        !permissionGranted -> ListenerUiState.NO_PERMISSION
        !bound -> ListenerUiState.PERMISSION_NOT_BOUND
        else -> ListenerUiState.BOUND
    }

/**
 * Throttle for automatic requestRebind calls so the watchdog / resume /
 * worker layers cannot spam the system. Manual button presses bypass
 * this (the user asked explicitly).
 */
object RebindThrottle {
    const val MIN_INTERVAL_MILLIS = 60_000L

    fun shouldRequest(
        lastAttemptMillis: Long,
        nowMillis: Long,
        minIntervalMillis: Long = MIN_INTERVAL_MILLIS
    ): Boolean =
        lastAttemptMillis <= 0L || nowMillis - lastAttemptMillis >= minIntervalMillis
}
