package dev.watchlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationLogicTest {

    @Test
    fun typeMapping() {
        assertEquals(
            NotificationLogic.Type.LINE,
            NotificationLogic.typeFor("jp.naver.line.android", "msg")
        )
        assertEquals(
            NotificationLogic.Type.SMS,
            NotificationLogic.typeFor("com.google.android.apps.messaging", "msg")
        )
        assertEquals(
            NotificationLogic.Type.PHONE,
            NotificationLogic.typeFor("com.example.app", "call")
        )
        assertEquals(
            NotificationLogic.Type.OTHER,
            NotificationLogic.typeFor("com.example.app", "msg")
        )
    }

    @Test
    fun buildWatchTextBasic() {
        assertEquals(
            "LINE\n田中さん\nこんにちは",
            NotificationLogic.buildWatchText("LINE", "田中さん", "こんにちは")
        )
        assertEquals(
            "Gmail\n件名",
            NotificationLogic.buildWatchText("Gmail", "件名", null)
        )
        assertEquals("", NotificationLogic.buildWatchText(null, null, null))
        assertEquals("", NotificationLogic.buildWatchText(" ", "", "  "))
    }

    @Test
    fun buildWatchTextDropsRepeatedTitle() {
        assertEquals(
            "LINE\n田中さん\nこんにちは",
            NotificationLogic.buildWatchText("LINE", "田中さん", "田中さん: こんにちは")
        )
        assertEquals(
            "アプリ\n同じ",
            NotificationLogic.buildWatchText("アプリ", "同じ", "同じ")
        )
    }

    @Test
    fun buildWatchTextTruncatesBodyFirst() {
        val longBody = "あ".repeat(200) // 600 bytes
        val result = NotificationLogic.buildWatchText("LINE", "田中さん", longBody)
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= NotificationLogic.MAX_TEXT_BYTES)
        assertTrue(result.startsWith("LINE\n田中さん\n"))
        // No broken surrogate / replacement characters at the cut.
        assertFalse(result.contains('�'))
    }

    @Test
    fun truncateUtf8CodePointSafe() {
        // 😀 is 4 bytes; budget 9 fits two emoji (8) but not three.
        assertEquals("😀😀", NotificationLogic.truncateUtf8("😀😀😀", 9))
        assertEquals("あい", NotificationLogic.truncateUtf8("あいう", 7))
        assertEquals("", NotificationLogic.truncateUtf8("あ", 2))
        assertEquals("abc", NotificationLogic.truncateUtf8("abc", 10))
    }

    @Test
    fun deduperSuppressesRapidRepeats() {
        val d = NotificationDeduper(windowMillis = 15_000)
        assertFalse(d.isDuplicate("pkg|hello", 1_000))
        assertTrue(d.isDuplicate("pkg|hello", 5_000))
        assertFalse(d.isDuplicate("pkg|other", 5_000))
        // After the window it is accepted again.
        assertFalse(d.isDuplicate("pkg|hello", 20_000))
    }

    @Test
    fun notificationPacketShape() {
        // The forwarded text becomes cmd 65 payload [type] + UTF-8.
        val text = NotificationLogic.buildWatchText("LINE", "田中さん", "こんにちは")
        val payload = Protocol.messagePayload(NotificationLogic.Type.LINE, text)
        val packet = Protocol.packet(Protocol.Cmd.MESSAGE, payload, chunkSize = 20)
        assertEquals(0xFE, packet[0].toInt() and 0xFF)
        assertEquals(0xEA, packet[1].toInt() and 0xFF)
        assertEquals(65, packet[4].toInt() and 0xFF)
        assertEquals(9, packet[5].toInt() and 0xFF)
        assertEquals(packet.size, Protocol.declaredLength(packet))
    }
}
