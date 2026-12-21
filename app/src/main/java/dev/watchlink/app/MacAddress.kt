package dev.watchlink.app

/**
 * Bluetooth MAC address parsing for the settings screen.
 *
 * The user types the watch's MAC by hand, so be liberal in what we accept:
 * "AA:BB:CC:DD:EE:FF", "aa-bb-cc-dd-ee-ff", "aabbccddeeff", with stray
 * spaces — all normalize to the canonical uppercase colon form that
 * BluetoothAdapter.getRemoteDevice() expects.
 */
object MacAddress {

    private val hex12 = Regex("^[0-9A-Fa-f]{12}$")

    /** Returns the canonical "AA:BB:CC:DD:EE:FF" form, or null if invalid. */
    fun normalize(input: String?): String? {
        if (input == null) return null
        val compact = input.trim().replace(":", "").replace("-", "").replace(" ", "")
        if (!hex12.matches(compact)) return null
        // 00:00:00:00:00:00 and FF:FF:FF:FF:FF:FF are never a real watch.
        if (compact.all { it == '0' } || compact.all { it == 'F' || it == 'f' }) return null
        return compact.uppercase().chunked(2).joinToString(":")
    }

    fun isValid(input: String?): Boolean = normalize(input) != null

    /**
     * Migration from v1.0.0: the scan-based flow stored the chosen device
     * address under the same preference key, so an existing value simply
     * becomes the configured MAC. Returns the normalized form or null.
     */
    fun migrateSaved(savedAddress: String?): String? = normalize(savedAddress)
}

/** Phone maker families with aggressive background battery management. */
enum class MakerFamily { XIAOMI, SAMSUNG, OTHER }

object MakerDetect {
    fun detect(manufacturer: String?, brand: String?): MakerFamily {
        val m = (manufacturer ?: "").lowercase()
        val b = (brand ?: "").lowercase()
        return when {
            m.contains("xiaomi") || b in setOf("xiaomi", "redmi", "poco") ||
                m.contains("redmi") || m.contains("poco") -> MakerFamily.XIAOMI
            m.contains("samsung") || b == "samsung" -> MakerFamily.SAMSUNG
            else -> MakerFamily.OTHER
        }
    }
}

/** Exponential backoff for reconnect attempts: 5s, 10s, 20s, 40s, then 60s. */
object ReconnectBackoff {
    fun delayMillis(attempt: Int): Long {
        val shift = attempt.coerceIn(0, 4)
        return minOf(60_000L, 5_000L shl shift)
    }
}
