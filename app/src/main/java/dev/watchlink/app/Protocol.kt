package dev.watchlink.app

import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Clean-room implementation of the BLE wire protocol facts extracted from
 * a user-supplied Dare Fit APK (com.watch.darefit v2.9.2-2).
 * Only protocol facts (UUIDs, packet framing, command numbers, payload
 * layouts) are reproduced; all code here is original.
 *
 * Framing (observed in the command-builder class):
 *   [0]=0xFE [1]=0xEA [2]=flags/length-high [3]=total-length-low
 *   [4]=command [5..]=payload
 *   byte2: 0x10 when the negotiated chunk size is the default 20 (V1),
 *          otherwise 0x20 | (totalLength >> 8) when totalLength > 255,
 *          else 0x20.
 * There is no checksum byte.
 */
object Protocol {
    // GATT service / characteristic short UUIDs (16-bit, Bluetooth base UUID)
    const val SERVICE_MAIN = "0000feea-0000-1000-8000-00805f9b34fb"
    const val CHAR_STEP = "0000fee1-0000-1000-8000-00805f9b34fb"      // read + notify: step info
    const val CHAR_WRITE = "0000fee2-0000-1000-8000-00805f9b34fb"     // write: command channel
    const val CHAR_NOTIFY = "0000fee3-0000-1000-8000-00805f9b34fb"    // notify: FE EA responses
    const val CHAR_WRITE_ALT1 = "0000fee5-0000-1000-8000-00805f9b34fb" // file-transfer channel 1
    const val CHAR_WRITE_ALT2 = "0000fee6-0000-1000-8000-00805f9b34fb" // file-transfer channel 2
    const val CHAR_ECG1 = "0000fee7-0000-1000-8000-00805f9b34fb"      // notify: ECG stream
    const val CHAR_ECG2 = "0000fee8-0000-1000-8000-00805f9b34fb"      // notify: ECG stream (alt)
    const val CHAR_HS = "0000fee9-0000-1000-8000-00805f9b34fb"        // notify: HiSilicon channel
    const val CHAR_HS_WRITE = "0000feea-0000-1000-8000-00805f9b34fb"  // write: HiSilicon (if present)

    const val SERVICE_DEVICE_INFO = "0000180a-0000-1000-8000-00805f9b34fb"
    const val CHAR_MANUFACTURER = "00002a29-0000-1000-8000-00805f9b34fb" // protocol version string
    const val CHAR_MODEL = "00002a24-0000-1000-8000-00805f9b34fb"
    const val CHAR_SW_REV = "00002a28-0000-1000-8000-00805f9b34fb"
    const val SERVICE_BATTERY = "0000180f-0000-1000-8000-00805f9b34fb"
    const val CHAR_BATTERY = "00002a19-0000-1000-8000-00805f9b34fb"
    const val SERVICE_HEART_RATE = "0000180d-0000-1000-8000-00805f9b34fb"
    const val CHAR_HEART_RATE = "00002a37-0000-1000-8000-00805f9b34fb"
    const val SERVICE_3802 = "00003802-0000-1000-8000-00805f9b34fb"
    const val CHAR_4A02 = "00004a02-0000-1000-8000-00805f9b34fb"
    const val CCCD = "00002902-0000-1000-8000-00805f9b34fb"

    /** Characteristics the original enables notifications on, in order. */
    val NOTIFY_CHARS = listOf(
        CHAR_NOTIFY, CHAR_HEART_RATE, CHAR_ECG1, CHAR_ECG2, CHAR_STEP, CHAR_4A02, CHAR_HS
    )

    // Command numbers (byte 4). Values >127 are written as signed bytes.
    object Cmd {
        const val QUERY_FUNCTION = 37          // payload [0xFF]
        const val QUERY_DEVICE_VERSION = 46    // no payload; reply payload[0]
        const val SYNC_TIME = 49               // payload: epoch BE(4) + [8]
        const val SLEEP_TODAY = 50             // no payload
        const val HISTORY = 51                 // payload [day] step / [3|4] sleep
        const val TIMING_HR = 53               // payload [index]
        const val HR_24H = 54                  // payload [day]
        const val MESSAGE = 65                 // payload [type] + UTF-8 text
        const val BOUND_VIBRATION = 83         // payload [12]
        const val VERSION_STRING = 90          // payload [0]=protocol [1]=firmware [4]=UI
        const val FIND_DEVICE = 97             // no payload
        const val FIND_PHONE = 98              // device -> phone
        const val HR_DYNAMIC = 104             // payload [0]=start [0xFF]=stop
        const val BP = 105
        const val SPO2 = 107                   // payload [0]=start [0xFF]=stop; reply [percent]
        const val HR_ONCE = 109                // payload [0]=start [0xFF]=stop; reply [bpm]
        const val BOND = 119                   // payload [4] + bond token(6)
        const val DEVICE_INFO = 0xBA           // -70; payload [0]; reply see parseDeviceInfo
        const val TIMEZONE = 0xBB              // -69; payload [7,0] + offset LE(4)
        const val HISTORY_EXT = 0xB2           // -74; payload [0,day]=step [1,day]=sleep [2,day,x]=HR
    }

    /** Build one FE EA packet. [chunkSize] is the negotiated write chunk (20 = V1 default). */
    fun packet(command: Int, payload: ByteArray? = null, chunkSize: Int = 20): ByteArray {
        val body = payload ?: ByteArray(0)
        val total = body.size + 5
        val out = ByteArray(total)
        out[0] = 0xFE.toByte()
        out[1] = 0xEA.toByte()
        out[3] = total.toByte()
        out[2] = when {
            chunkSize == 20 -> 0x10
            total > 255 -> ((total shr 8) + 0x20).toByte()
            else -> 0x20
        }
        out[4] = command.toByte()
        System.arraycopy(body, 0, out, 5, body.size)
        return out
    }

    /** Total length declared by a packet header, or -1 if not an FE EA header. */
    fun declaredLength(header: ByteArray): Int {
        if (header.size < 4) return -1
        if (header[0] != 0xFE.toByte() || header[1] != 0xEA.toByte()) return -1
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        return if (b2 == 0x10) b3 else ((b2 and 0x01) shl 8) + b3
    }

    /**
     * Time-sync payload, reproducing the original's convention: the local
     * wall-clock time reinterpreted as GMT+8, as big-endian epoch seconds,
     * followed by a constant 8 byte.
     */
    fun syncTimePayload(now: Date = Date()): ByteArray {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val wall = fmt.format(now)
        fmt.timeZone = TimeZone.getTimeZone("GMT+8")
        val epochSec = (fmt.parse(wall)?.time ?: now.time) / 1000
        val out = ByteArray(5)
        out[0] = (epochSec shr 24).toByte()
        out[1] = (epochSec shr 16).toByte()
        out[2] = (epochSec shr 8).toByte()
        out[3] = epochSec.toByte()
        out[4] = 8
        return out
    }

    /** Timezone payload: [7, 0] + UTC offset seconds little-endian. */
    fun timezonePayload(offsetSeconds: Int): ByteArray {
        val out = ByteArray(6)
        out[0] = 7
        out[1] = 0
        out[2] = offsetSeconds.toByte()
        out[3] = (offsetSeconds shr 8).toByte()
        out[4] = (offsetSeconds shr 16).toByte()
        out[5] = (offsetSeconds shr 24).toByte()
        return out
    }

    /** Bond token: last 6 bytes of the big-endian bond timestamp (millis). */
    fun bondToken(bondTimeMillis: Long): ByteArray {
        val full = ByteBuffer.allocate(8).putLong(bondTimeMillis).array()
        return full.copyOfRange(2, 8)
    }

    fun bondPayload(bondTimeMillis: Long): ByteArray =
        byteArrayOf(4) + bondToken(bondTimeMillis)

    /** Notification/message payload: [type] + UTF-8, truncated to [maxBytes]. */
    fun messagePayload(type: Int, text: String, maxBytes: Int = 230): ByteArray {
        var t = text
        while (t.toByteArray(Charsets.UTF_8).size > maxBytes && t.isNotEmpty()) {
            t = t.dropLast(1)
        }
        return byteArrayOf(type.toByte()) + t.toByteArray(Charsets.UTF_8)
    }

    // ---- parsing ----

    data class StepInfo(val steps: Int, val distance: Int, val calories: Int, val time: Int)

    private fun le24(b: ByteArray, off: Int): Int {
        if (off + 2 >= b.size) return 0
        if (b[off] == 0xFF.toByte() && b[off + 1] == 0xFF.toByte() && b[off + 2] == 0xFF.toByte()) return 0
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16)
    }

    /** FEE1 value / history-step payload: 3-byte LE groups steps, distance, calories, time. */
    fun parseStep(b: ByteArray): StepInfo? {
        if (b.isEmpty() || b.size % 3 != 0 || b.size < 9) return null
        return StepInfo(
            steps = le24(b, 0),
            distance = le24(b, 3),
            calories = le24(b, 6),
            time = if (b.size > 9) le24(b, 9) else 0
        )
    }

    data class DeviceInfo(
        val firmwareType: String,
        val mcuPlatform: Int,
        val chipId: Int,
        val feature: Int
    )

    /** Reply to Cmd.DEVICE_INFO payload[0]=0: [0] + fwType(3 ASCII) + platform + chip + feature LE. */
    fun parseDeviceInfo(b: ByteArray): DeviceInfo? {
        if (b.size < 7) return null
        val fw = String(b, 1, 3, Charsets.US_ASCII)
        val feature = if (b.size > 7) {
            (b[6].toInt() and 0xFF) or ((b[7].toInt() and 0xFF) shl 8)
        } else {
            b[6].toInt() and 0xFF
        }
        return DeviceInfo(fw, b[4].toInt() and 0xFF, b[5].toInt() and 0xFF, feature)
    }

    data class SleepSummary(
        val soberMin: Int,
        val lightMin: Int,
        val deepMin: Int,
        val remMin: Int,
        val segments: List<String>
    ) {
        val totalMin: Int get() = lightMin + deepMin + remMin
    }

    /**
     * Sleep payload: 3-byte records [state, hour, minute] marking segment
     * starts. state 0=awake 1=light 2=deep(restful) 3=REM. A segment runs
     * until the next record's clock time.
     */
    fun parseSleep(b: ByteArray): SleepSummary? {
        if (b.isEmpty() || b.size % 3 != 0) return null
        var sober = 0; var light = 0; var deep = 0; var rem = 0
        val segments = mutableListOf<String>()
        var prevState = -1; var prevHour = 0; var prevMin = 0
        var i = 0
        while (i + 2 < b.size + 1 && i + 2 <= b.size - 1) {
            val state = b[i].toInt() and 0xFF
            val hour = (b[i + 1].toInt() and 0xFF) % 24
            val min = b[i + 2].toInt() and 0xFF
            if (prevState >= 0) {
                var endHour = hour
                if (prevHour > endHour) endHour += 24
                val dur = (endHour - prevHour) * 60 + min - prevMin
                if (dur >= 0) {
                    when (prevState) {
                        0 -> sober += dur
                        1 -> light += dur
                        2 -> deep += dur
                        3 -> rem += dur
                    }
                    segments += "%02d:%02d-%02d:%02d %s %d分".format(
                        prevHour, prevMin, hour, min, sleepStateName(prevState), dur
                    )
                }
            }
            prevState = state; prevHour = hour; prevMin = min
            i += 3
        }
        return SleepSummary(sober, light, deep, rem, segments)
    }

    fun sleepStateName(state: Int): String = when (state) {
        0 -> "覚醒"
        1 -> "浅い睡眠"
        2 -> "深い睡眠"
        3 -> "REM"
        else -> "状態$state"
    }

    /** Scan-record service data for the main service: EA FE + fwType(3) + platform + chip + function LE. */
    data class ScanInfo(val firmwareType: String, val platform: Int, val chipId: Int, val function: Int)

    fun parseScanServiceData(data: ByteArray?): ScanInfo? {
        if (data == null || data.size < 8) return null
        if (data[0] != 0xEA.toByte() || data[1] != 0xFE.toByte()) return null
        val fw = String(data, 2, 3, Charsets.US_ASCII)
        val function = if (data.size > 8) {
            (data[7].toInt() and 0xFF) or ((data[8].toInt() and 0xFF) shl 8)
        } else {
            data[7].toInt() and 0xFF
        }
        return ScanInfo(fw, data[5].toInt() and 0xFF, data[6].toInt() and 0xFF, function)
    }

    fun hex(b: ByteArray?): String =
        b?.joinToString(" ") { "%02x".format(it) } ?: "null"
}

/**
 * Reassembles FE EA packets fragmented across BLE notifications.
 *
 * Streaming: bytes are accumulated and every complete packet is returned,
 * so a single notification may finish one packet and start (or contain)
 * the next. Leftover bytes are retained for the next feed() call instead
 * of being discarded.
 */
class PacketReassembler {
    private var pending = ByteArray(0)

    /** Feeds one notification chunk; returns all packets completed by it. */
    fun feed(chunk: ByteArray): List<ByteArray> {
        if (chunk.isNotEmpty()) pending += chunk
        val done = mutableListOf<ByteArray>()
        while (true) {
            if (pending.size < 4) break
            val len = Protocol.declaredLength(pending)
            if (len < 5) {
                // Not an FE EA header (or a corrupt length): resynchronise by
                // dropping bytes up to the next possible FE EA header.
                var next = -1
                for (i in 1 until pending.size - 1) {
                    if (pending[i] == 0xFE.toByte() && pending[i + 1] == 0xEA.toByte()) {
                        next = i
                        break
                    }
                }
                pending = when {
                    next > 0 -> pending.copyOfRange(next, pending.size)
                    // Keep a trailing 0xFE: it may be half of a split header.
                    pending.isNotEmpty() && pending[pending.size - 1] == 0xFE.toByte() ->
                        byteArrayOf(0xFE.toByte())
                    else -> ByteArray(0)
                }
                if (next <= 0) break
                continue
            }
            if (pending.size < len) break
            done += pending.copyOfRange(0, len)
            pending = pending.copyOfRange(len, pending.size)
        }
        return done
    }

    fun reset() {
        pending = ByteArray(0)
    }
}
