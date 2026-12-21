package dev.watchlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.2: listener permission vs actual bind state must not be conflated. */
class ListenerStateTest {

    @Test
    fun `permission and bound derive three distinct states`() {
        assertEquals(
            ListenerUiState.NO_PERMISSION,
            listenerUiState(permissionGranted = false, bound = false)
        )
        // Bound flag without permission cannot happen in practice, but
        // permission is the gate the user must fix first.
        assertEquals(
            ListenerUiState.NO_PERMISSION,
            listenerUiState(permissionGranted = false, bound = true)
        )
        assertEquals(
            ListenerUiState.PERMISSION_NOT_BOUND,
            listenerUiState(permissionGranted = true, bound = false)
        )
        assertEquals(
            ListenerUiState.BOUND,
            listenerUiState(permissionGranted = true, bound = true)
        )
    }

    @Test
    fun `auto rebind is throttled to once a minute`() {
        val now = 1_000_000L
        assertTrue(RebindThrottle.shouldRequest(0L, now))
        assertFalse(RebindThrottle.shouldRequest(now - 1_000L, now))
        assertFalse(
            RebindThrottle.shouldRequest(
                now - RebindThrottle.MIN_INTERVAL_MILLIS + 1, now
            )
        )
        assertTrue(
            RebindThrottle.shouldRequest(
                now - RebindThrottle.MIN_INTERVAL_MILLIS, now
            )
        )
        assertTrue(RebindThrottle.shouldRequest(now - 10 * 60_000L, now))
    }
}
