package dev.watchlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RingPolicyTest {

    private val t0 = 1_700_000_000_000L

    @Test
    fun `rings when enabled and fresh`() {
        val policy = RingAfterNotificationPolicy()
        assertEquals(
            RingDecision.RING,
            policy.decide(enabled = true, arrivedAtMillis = t0, forwardedAtMillis = t0 + 300)
        )
    }

    @Test
    fun `does not ring when setting is off`() {
        val policy = RingAfterNotificationPolicy()
        assertEquals(
            RingDecision.SKIP_DISABLED,
            policy.decide(enabled = false, arrivedAtMillis = t0, forwardedAtMillis = t0)
        )
        // Even a test notification respects the off setting.
        assertEquals(
            RingDecision.SKIP_DISABLED,
            policy.decide(
                enabled = false, arrivedAtMillis = t0,
                forwardedAtMillis = t0, isTest = true
            )
        )
    }

    @Test
    fun `burst coalesces to one ring per window`() {
        val policy = RingAfterNotificationPolicy()
        assertEquals(
            RingDecision.RING,
            policy.decide(enabled = true, arrivedAtMillis = t0, forwardedAtMillis = t0)
        )
        // Second notification inside the 5s window: no ring.
        assertEquals(
            RingDecision.SKIP_COALESCED,
            policy.decide(
                enabled = true, arrivedAtMillis = t0 + 2_000,
                forwardedAtMillis = t0 + 2_000
            )
        )
        assertEquals(
            RingDecision.SKIP_COALESCED,
            policy.decide(
                enabled = true, arrivedAtMillis = t0 + 4_999,
                forwardedAtMillis = t0 + 4_999
            )
        )
        // After the 5s window (distinct notification at 6s), ring again:
        // the old 10s window swallowed these.
        assertEquals(
            RingDecision.RING,
            policy.decide(
                enabled = true, arrivedAtMillis = t0 + 6_000,
                forwardedAtMillis = t0 + 6_000
            )
        )
    }

    @Test
    fun `stale queued notification is forwarded silently`() {
        val policy = RingAfterNotificationPolicy()
        // Arrived while disconnected, flushed 6 min later: no ring.
        assertEquals(
            RingDecision.SKIP_STALE,
            policy.decide(
                enabled = true, arrivedAtMillis = t0,
                forwardedAtMillis = t0 + 360_000
            )
        )
        // A stale skip must not start the coalescing window: a fresh
        // notification right after still rings.
        assertEquals(
            RingDecision.RING,
            policy.decide(
                enabled = true, arrivedAtMillis = t0 + 360_000,
                forwardedAtMillis = t0 + 360_500
            )
        )
    }

    @Test
    fun `fresh queued notification still rings`() {
        val policy = RingAfterNotificationPolicy()
        // Queued for 90s (within the 5-min stale window): rings.
        // The old 60s rule silenced reconnect flushes like this.
        assertEquals(
            RingDecision.RING,
            policy.decide(
                enabled = true, arrivedAtMillis = t0,
                forwardedAtMillis = t0 + 90_000
            )
        )
    }

    @Test
    fun `test notification always rings when enabled`() {
        val policy = RingAfterNotificationPolicy()
        assertEquals(
            RingDecision.RING,
            policy.decide(enabled = true, arrivedAtMillis = t0, forwardedAtMillis = t0)
        )
        // Immediately again as a test: bypasses coalescing so the user
        // can verify repeatedly.
        assertEquals(
            RingDecision.RING,
            policy.decide(
                enabled = true, arrivedAtMillis = t0 + 1_000,
                forwardedAtMillis = t0 + 1_000, isTest = true
            )
        )
        // But the test ring starts the window: a real notification right
        // after does not double-ring.
        assertEquals(
            RingDecision.SKIP_COALESCED,
            policy.decide(
                enabled = true, arrivedAtMillis = t0 + 2_000,
                forwardedAtMillis = t0 + 2_000
            )
        )
    }

    @Test
    fun `deduped notification never reaches the ring policy`() {
        // The forwarder drops duplicates before forwarding, so no ring
        // decision is ever made for them. Model that composition here:
        // only non-duplicates are forwarded (and thus may ring).
        val deduper = NotificationDeduper()
        val policy = RingAfterNotificationPolicy()
        var rings = 0
        repeat(3) { i ->
            val now = t0 + i * 1_000L
            if (!deduper.isDuplicate("pkg|same text", now)) {
                if (policy.decide(true, now, now) == RingDecision.RING) rings++
            }
        }
        assertEquals(1, rings)
    }

    @Test
    fun `ring delay and repeat spacing are sane`() {
        // Notification shows first, then the ring; repeats are spaced
        // wider than the delay and inside the coalescing window span.
        assertTrue(RingAfterNotificationPolicy.RING_DELAY_MILLIS in 200..2_000)
        assertTrue(
            RingAfterNotificationPolicy.REPEAT_INTERVAL_MILLIS >
                RingAfterNotificationPolicy.RING_DELAY_MILLIS
        )
    }
}
