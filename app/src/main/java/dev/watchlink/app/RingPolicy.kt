package dev.watchlink.app

/** Why a forwarded notification did or did not ring the watch. */
enum class RingDecision {
    RING,
    SKIP_DISABLED,
    SKIP_STALE,
    SKIP_COALESCED
}

/**
 * Pure (Android-free) decision logic for "ring the watch after forwarding
 * a notification" (v1.2.0): the watch's own notification buzz is easy to
 * miss, so after the message packet we also send the find-watch command
 * (cmd 97), which rings/vibrates noticeably.
 *
 * Anti-annoyance rules:
 * - bursts coalesce: at most one ring per [coalesceWindowMillis];
 * - stale queued notifications (forwarded more than [staleWindowMillis]
 *   after they arrived, e.g. flushed on a late reconnect) do not ring,
 *   so the watch does not suddenly ring for old news;
 * - test notifications bypass coalescing/staleness so the user can always
 *   verify the feature, but still respect the on/off setting. A test ring
 *   does start the coalescing window, so a real notification right after
 *   a test does not double-ring.
 *
 * Filtered/deduped notifications never reach this policy (they are not
 * forwarded), so they never ring.
 */
class RingAfterNotificationPolicy(
    private val coalesceWindowMillis: Long = COALESCE_WINDOW_MILLIS,
    private val staleWindowMillis: Long = STALE_WINDOW_MILLIS
) {
    private var lastRingAtMillis: Long? = null

    fun decide(
        enabled: Boolean,
        arrivedAtMillis: Long,
        forwardedAtMillis: Long,
        isTest: Boolean = false
    ): RingDecision {
        if (!enabled) return RingDecision.SKIP_DISABLED
        if (!isTest && forwardedAtMillis - arrivedAtMillis > staleWindowMillis) {
            return RingDecision.SKIP_STALE
        }
        val last = lastRingAtMillis
        if (!isTest && last != null &&
            forwardedAtMillis - last < coalesceWindowMillis
        ) {
            return RingDecision.SKIP_COALESCED
        }
        lastRingAtMillis = forwardedAtMillis
        return RingDecision.RING
    }

    fun reset() {
        lastRingAtMillis = null
    }

    companion object {
        /** At most one ring per this window (5s since v1.2.1: 10s
         *  swallowed distinct notifications users expected to hear). */
        const val COALESCE_WINDOW_MILLIS = 5_000L

        /** Queued notifications older than this are forwarded silently
         *  (5 min since v1.2.1, matching the persistent queue). */
        const val STALE_WINDOW_MILLIS = 300_000L

        /** Delay after the notification write so the watch shows it first. */
        const val RING_DELAY_MILLIS = 1_000L

        /** Spacing between repeat rings (repeat count setting: 1-3). */
        const val REPEAT_INTERVAL_MILLIS = 4_000L
    }
}
