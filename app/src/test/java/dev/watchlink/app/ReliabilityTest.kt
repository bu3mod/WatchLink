package dev.watchlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.1: core forwarding reliability (pre-existing intermittent misses). */
class ReliabilityTest {

    @Test
    fun `low importance forwards, minimum is excluded with reason`() {
        // IMPORTANCE_LOW = 2 (some messaging apps): must forward now.
        assertNull(NotificationFilter.reason(
            forwardingEnabled = true, appEnabled = true,
            isGroupSummary = false, isOngoing = false,
            category = "msg", importance = 2, hasText = true))
        // IMPORTANCE_MIN = 1: excluded, with a visible reason.
        assertEquals(FilterReason.LOW_IMPORTANCE, NotificationFilter.reason(
            forwardingEnabled = true, appEnabled = true,
            isGroupSummary = false, isOngoing = false,
            category = "msg", importance = 1, hasText = true))
        // Unknown importance (no ranking): forward.
        assertNull(NotificationFilter.reason(
            forwardingEnabled = true, appEnabled = true,
            isGroupSummary = false, isOngoing = false,
            category = null, importance = null, hasText = true))
    }

    @Test
    fun `filter reasons are explicit`() {
        assertEquals(FilterReason.GROUP_SUMMARY, NotificationFilter.reason(
            true, true, isGroupSummary = true, isOngoing = false,
            category = "msg", importance = 3, hasText = true))
        assertEquals(FilterReason.ONGOING, NotificationFilter.reason(
            true, true, isGroupSummary = false, isOngoing = true,
            category = "progress", importance = 3, hasText = true))
        // Ongoing call still forwards.
        assertNull(NotificationFilter.reason(
            true, true, isGroupSummary = false, isOngoing = true,
            category = "call", importance = 3, hasText = true))
        assertEquals(FilterReason.APP_DISABLED, NotificationFilter.reason(
            true, appEnabled = false, isGroupSummary = false,
            isOngoing = false, category = "msg", importance = 3, hasText = true))
        assertEquals(FilterReason.EMPTY, NotificationFilter.reason(
            true, true, isGroupSummary = false, isOngoing = false,
            category = "msg", importance = 3, hasText = false))
    }

    @Test
    fun `identical repeated message is a distinct instance`() {
        // Same app, same text, but a new post (new postTime / key):
        // the old content-key dedupe suppressed the second one.
        val first = notificationInstanceId("jp.naver.line.android", "key1", 1000)
        val second = notificationInstanceId("jp.naver.line.android", "key1", 2000)
        assertFalse(first == second)
        val deduper = NotificationDeduper()
        assertFalse(deduper.isDuplicate("$first|同じ本文", 1000))
        assertFalse(deduper.isDuplicate("$second|同じ本文", 2000))
        // Same instance re-posted rapidly still dedupes.
        assertTrue(deduper.isDuplicate("$second|同じ本文", 2500))
    }

    @Test
    fun `queue and history survive encode-decode round trip`() {
        val queue = listOf(
            QueuedNotification(1, 9, "LINE\n太郎\nこんにちは", "LINE", 1234),
            QueuedNotification(2, 128, "タブ\t改行\n含む", "アプリ", 5678)
        )
        assertEquals(queue, NotificationStore.decodeQueue(
            NotificationStore.encodeQueue(queue)))
        val history = listOf(
            NotificationHistoryEntry(1, "LINE", "本文", 99, "転送＋鳴動"),
            NotificationHistoryEntry(2, "Gmail", "件名", 100, "除外（常駐通知）")
        )
        assertEquals(history, NotificationStore.decodeHistory(
            NotificationStore.encodeHistory(history)))
        assertEquals(emptyList<QueuedNotification>(),
            NotificationStore.decodeQueue(null))
        assertEquals(emptyList<NotificationHistoryEntry>(),
            NotificationStore.decodeHistory("garbage"))
    }
}
