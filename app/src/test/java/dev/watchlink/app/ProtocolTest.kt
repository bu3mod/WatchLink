package dev.watchlink.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class ProtocolTest {

    @Test
    fun findDevicePacketV1() {
        // cmd 97, no payload, chunk 20 -> fe ea 10 05 61
        assertArrayEquals(
            byteArrayOf(0xFE.toByte(), 0xEA.toByte(), 0x10, 0x05, 97),
            Protocol.packet(Protocol.Cmd.FIND_DEVICE, null, chunkSize = 20)
        )
    }

    @Test
    fun packetHeaderV2() {
        val p = Protocol.packet(Protocol.Cmd.MESSAGE, byteArrayOf(128.toByte(), 0x41), chunkSize = 244)
        assertEquals(0x20, p[2].toInt() and 0xFF)
        assertEquals(7, p[3].toInt() and 0xFF)
        assertEquals(7, Protocol.declaredLength(p))
    }

    @Test
    fun declaredLengthLongPacket() {
        val payload = ByteArray(300)
        val p = Protocol.packet(65, payload, chunkSize = 244)
        assertEquals(305, p.size)
        assertEquals(305, Protocol.declaredLength(p))
    }

    @Test
    fun syncTimePayload() {
        // 2026-12-20 16:48:00 JST wall clock reinterpreted as GMT+8.
        // The implementation formats in the device default timezone
        // (as the original does), so pin the default zone for the test.
        val original = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        try {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Tokyo"))
        cal.set(2026, Calendar.DECEMBER, 20, 16, 48, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val payload = Protocol.syncTimePayload(cal.time)
        assertEquals(5, payload.size)
        assertEquals(8, payload[4].toInt())
        val epoch = ((payload[0].toLong() and 0xFF) shl 24) or
            ((payload[1].toLong() and 0xFF) shl 16) or
            ((payload[2].toLong() and 0xFF) shl 8) or
            (payload[3].toLong() and 0xFF)
        // Expected: 2026-12-20T16:48:00+08:00
        val expected = Calendar.getInstance(TimeZone.getTimeZone("GMT+8")).apply {
            set(2026, Calendar.DECEMBER, 20, 16, 48, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis / 1000
        assertEquals(expected, epoch)
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun bondTokenIsLastSixBytes() {
        val token = Protocol.bondToken(0x0102030405060708L)
        assertArrayEquals(byteArrayOf(3, 4, 5, 6, 7, 8), token)
        assertArrayEquals(byteArrayOf(4, 3, 4, 5, 6, 7, 8), Protocol.bondPayload(0x0102030405060708L))
    }

    @Test
    fun parseStepLe24() {
        // steps=10000 (0x2710), distance=7000, calories=300, time=60
        val b = byteArrayOf(
            0x10, 0x27, 0x00,
            0x58, 0x1B, 0x00,
            0x2C, 0x01, 0x00,
            0x3C, 0x00, 0x00
        )
        val s = Protocol.parseStep(b)!!
        assertEquals(10000, s.steps)
        assertEquals(7000, s.distance)
        assertEquals(300, s.calories)
        assertEquals(60, s.time)
    }

    @Test
    fun parseDeviceInfo() {
        val b = byteArrayOf(0, 'A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 2, 5, 0x34, 0x12)
        val d = Protocol.parseDeviceInfo(b)!!
        assertEquals("ABC", d.firmwareType)
        assertEquals(2, d.mcuPlatform)
        assertEquals(5, d.chipId)
        assertEquals(0x1234, d.feature)
    }

    @Test
    fun parseSleep() {
        // 23:00 light, 23:30 deep, 00:30 awake(end marker)
        val b = byteArrayOf(1, 23, 0, 2, 23, 30, 0, 0, 30)
        val s = Protocol.parseSleep(b)!!
        assertEquals(30, s.lightMin)
        assertEquals(60, s.deepMin)
        assertEquals(90, s.totalMin)
    }

    @Test
    fun parseScanServiceData() {
        val b = byteArrayOf(
            0xEA.toByte(), 0xFE.toByte(),
            'X'.code.toByte(), 'Y'.code.toByte(), 'Z'.code.toByte(),
            1, 7, 0x34, 0x12
        )
        val s = Protocol.parseScanServiceData(b)!!
        assertEquals("XYZ", s.firmwareType)
        assertEquals(1, s.platform)
        assertEquals(7, s.chipId)
        assertEquals(0x1234, s.function)
        assertNull(Protocol.parseScanServiceData(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun reassemblerFragments() {
        val packet = Protocol.packet(Protocol.Cmd.HR_ONCE, byteArrayOf(72), chunkSize = 20)
        val r = PacketReassembler()
        assertTrue(r.feed(packet.copyOfRange(0, 3)).isEmpty())
        val done = r.feed(packet.copyOfRange(3, packet.size))
        assertEquals(1, done.size)
        assertArrayEquals(packet, done[0])
    }

    @Test
    fun reassemblerTailPlusNextHeadInOneNotification() {
        // Notification = tail of packet A + head of packet B: both must
        // survive (previously this reset and discarded both).
        val a = Protocol.packet(Protocol.Cmd.HR_ONCE, byteArrayOf(72), chunkSize = 20)
        val b = Protocol.packet(Protocol.Cmd.SPO2, byteArrayOf(98), chunkSize = 20)
        val r = PacketReassembler()
        assertTrue(r.feed(a.copyOfRange(0, 4)).isEmpty())
        val first = r.feed(a.copyOfRange(4, a.size) + b.copyOfRange(0, 3))
        assertEquals(1, first.size)
        assertArrayEquals(a, first[0])
        val second = r.feed(b.copyOfRange(3, b.size))
        assertEquals(1, second.size)
        assertArrayEquals(b, second[0])
    }

    @Test
    fun reassemblerTwoPacketsInOneNotification() {
        val a = Protocol.packet(Protocol.Cmd.HR_ONCE, byteArrayOf(72), chunkSize = 244)
        val b = Protocol.packet(Protocol.Cmd.FIND_PHONE, null, chunkSize = 244)
        val r = PacketReassembler()
        val done = r.feed(a + b)
        assertEquals(2, done.size)
        assertArrayEquals(a, done[0])
        assertArrayEquals(b, done[1])
    }

    @Test
    fun reassemblerChunkLargerThanRemainingKeepsLeftover() {
        // One chunk contains a whole packet plus the start of a longer
        // next packet, delivered byte-by-byte afterwards.
        val a = Protocol.packet(Protocol.Cmd.SLEEP_TODAY, ByteArray(30) { it.toByte() }, chunkSize = 244)
        val b = Protocol.packet(Protocol.Cmd.MESSAGE, ByteArray(40) { (it + 1).toByte() }, chunkSize = 244)
        val r = PacketReassembler()
        val done = r.feed(a + b.copyOfRange(0, 10))
        assertEquals(1, done.size)
        assertArrayEquals(a, done[0])
        var rest: List<ByteArray> = emptyList()
        for (i in 10 until b.size) {
            val out = r.feed(byteArrayOf(b[i]))
            if (out.isNotEmpty()) rest = out
        }
        assertEquals(1, rest.size)
        assertArrayEquals(b, rest[0])
    }

    @Test
    fun reassemblerResyncsAfterGarbage() {
        val a = Protocol.packet(Protocol.Cmd.HR_ONCE, byteArrayOf(65), chunkSize = 20)
        val r = PacketReassembler()
        val done = r.feed(byteArrayOf(0x01, 0x02, 0x03) + a)
        assertEquals(1, done.size)
        assertArrayEquals(a, done[0])
    }

    @Test
    fun messagePayloadTruncates() {
        val p = Protocol.messagePayload(128, "あ".repeat(100), maxBytes = 30)
        assertEquals(128, p[0].toInt() and 0xFF)
        assertEquals(true, p.size <= 31)
    }
}
