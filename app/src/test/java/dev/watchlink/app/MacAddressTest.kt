package dev.watchlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MacAddressTest {

    @Test
    fun normalizeCanonical() {
        assertEquals("AA:BB:CC:DD:EE:FF", MacAddress.normalize("AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun normalizeLowercaseAndDashAndBare() {
        assertEquals("AA:BB:CC:DD:EE:FF", MacAddress.normalize("aa:bb:cc:dd:ee:ff"))
        assertEquals("AA:BB:CC:DD:EE:FF", MacAddress.normalize("aa-bb-cc-dd-ee-ff"))
        assertEquals("AA:BB:CC:DD:EE:FF", MacAddress.normalize("aabbccddeeff"))
        assertEquals("01:23:45:67:89:AB", MacAddress.normalize(" 0123456789ab "))
        assertEquals("01:23:45:67:89:AB", MacAddress.normalize("01-23-45-67-89-ab"))
    }

    @Test
    fun normalizeRejectsInvalid() {
        assertNull(MacAddress.normalize(null))
        assertNull(MacAddress.normalize(""))
        assertNull(MacAddress.normalize("AA:BB:CC:DD:EE"))        // too short
        assertNull(MacAddress.normalize("AA:BB:CC:DD:EE:FF:00"))  // too long
        assertNull(MacAddress.normalize("GG:BB:CC:DD:EE:FF"))     // non-hex
        assertNull(MacAddress.normalize("AA.BB.CC.DD.EE.FF"))     // dot form
        assertNull(MacAddress.normalize("00:00:00:00:00:00"))     // all zero
        assertNull(MacAddress.normalize("FF:FF:FF:FF:FF:FF"))     // broadcast
        assertFalse(MacAddress.isValid("not a mac"))
        assertTrue(MacAddress.isValid("de:ad:be:ef:00:01"))
    }

    @Test
    fun migrationFromV100SavedAddress() {
        // v1.0.0 stored the scanned device address; it becomes the MAC.
        assertEquals("DE:AD:BE:EF:00:01", MacAddress.migrateSaved("DE:AD:BE:EF:00:01"))
        assertEquals("DE:AD:BE:EF:00:01", MacAddress.migrateSaved("de:ad:be:ef:00:01"))
        assertNull(MacAddress.migrateSaved(null))
        assertNull(MacAddress.migrateSaved("garbage"))
    }

    @Test
    fun makerDetection() {
        assertEquals(MakerFamily.XIAOMI, MakerDetect.detect("Xiaomi", "Redmi"))
        assertEquals(MakerFamily.XIAOMI, MakerDetect.detect("Xiaomi", "POCO"))
        assertEquals(MakerFamily.XIAOMI, MakerDetect.detect("xiaomi", "xiaomi"))
        assertEquals(MakerFamily.SAMSUNG, MakerDetect.detect("samsung", "samsung"))
        assertEquals(MakerFamily.SAMSUNG, MakerDetect.detect("Samsung", "galaxy"))
        assertEquals(MakerFamily.OTHER, MakerDetect.detect("Google", "google"))
        assertEquals(MakerFamily.OTHER, MakerDetect.detect(null, null))
    }

    @Test
    fun reconnectBackoff() {
        assertEquals(5_000L, ReconnectBackoff.delayMillis(0))
        assertEquals(10_000L, ReconnectBackoff.delayMillis(1))
        assertEquals(20_000L, ReconnectBackoff.delayMillis(2))
        assertEquals(40_000L, ReconnectBackoff.delayMillis(3))
        assertEquals(60_000L, ReconnectBackoff.delayMillis(4))
        assertEquals(60_000L, ReconnectBackoff.delayMillis(100))
        assertEquals(5_000L, ReconnectBackoff.delayMillis(-3))
    }
}
