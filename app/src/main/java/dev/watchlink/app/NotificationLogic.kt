package dev.watchlink.app

/**
 * Pure (Android-free) logic for turning a phone notification into the
 * text sent to the watch. Kept separate so it is unit-testable on the JVM.
 */
object NotificationLogic {

    /** Watch message-type codes observed in the protocol (cmd 65 payload[0]). */
    object Type {
        const val PHONE = 0
        const val SMS = 1
        const val LINE = 9
        const val OTHER = 128
    }

    /**
     * Max UTF-8 bytes of message text. The original caps message payloads
     * around this size; the packet itself can carry more on V2/V3, but
     * watch-side display buffers are the real limit, so stay conservative.
     */
    const val MAX_TEXT_BYTES = 230

    private val LINE_PACKAGES = setOf("jp.naver.line.android")
    private val SMS_PACKAGES = setOf(
        "com.google.android.apps.messaging",
        "com.android.mms",
        "com.samsung.android.messaging",
        "org.thoughtcrime.securesms"
    )
    private val PHONE_PACKAGES = setOf(
        "com.google.android.dialer",
        "com.android.dialer",
        "com.samsung.android.dialer",
        "com.android.incallui",
        "com.samsung.android.incallui"
    )

    /** Message type for a package / notification category. */
    fun typeFor(packageName: String, category: String?): Int = when {
        packageName in LINE_PACKAGES -> Type.LINE
        packageName in SMS_PACKAGES -> Type.SMS
        packageName in PHONE_PACKAGES -> Type.PHONE
        category == "call" -> Type.PHONE
        else -> Type.OTHER
    }

    /**
     * Builds the watch text: "アプリ名\nタイトル\n本文", dropping empty or
     * duplicated lines, truncated to [maxBytes] UTF-8 bytes. The body is
     * truncated first so app name and title survive.
     */
    fun buildWatchText(
        appLabel: String?,
        title: String?,
        text: String?,
        maxBytes: Int = MAX_TEXT_BYTES
    ): String {
        val app = appLabel?.trim().orEmpty()
        val head = title?.trim().orEmpty()
        var body = text?.trim().orEmpty()
        // Messaging apps often repeat the title at the start of the body.
        if (head.isNotEmpty() && body.startsWith(head)) {
            body = body.removePrefix(head).trimStart(' ', ':', '：', '\n')
        }
        if (body == head) body = ""
        val lines = listOf(app, head, body).filter { it.isNotEmpty() }.distinct()
        if (lines.isEmpty()) return ""
        val joined = lines.joinToString("\n")
        if (joined.utf8Size() <= maxBytes) return joined
        // Over budget: shrink the last line (body) first, then the title.
        val fixed = lines.dropLast(1).joinToString("\n")
        val lastBudget = maxBytes - fixed.utf8Size() - if (fixed.isEmpty()) 0 else 1
        if (lastBudget >= 12) {
            return (if (fixed.isEmpty()) "" else "$fixed\n") +
                truncateUtf8(lines.last(), lastBudget)
        }
        return truncateUtf8(joined, maxBytes)
    }

    /** Truncates to at most [maxBytes] UTF-8 bytes without splitting a code point. */
    fun truncateUtf8(s: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (s.utf8Size() <= maxBytes) return s
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val cpBytes = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (used + cpBytes > maxBytes) break
            sb.appendCodePoint(cp)
            used += cpBytes
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size
}

/**
 * Suppresses rapid repeats of the same notification (apps often re-post
 * the same content several times, e.g. while a message syncs).
 */
class NotificationDeduper(
    private val windowMillis: Long = 15_000,
    private val maxEntries: Int = 64
) {
    private val seen = LinkedHashMap<String, Long>()

    /** True if [key] was already accepted within the window. Records it otherwise. */
    fun isDuplicate(key: String, nowMillis: Long): Boolean {
        val last = seen[key]
        if (last != null && nowMillis - last < windowMillis) return true
        seen[key] = nowMillis
        // Evict expired / oldest entries to bound memory.
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMillis - e.value >= windowMillis || seen.size > maxEntries) it.remove()
            else break
        }
        return false
    }

    fun clear() = seen.clear()
}

/** Why a notification was not forwarded (shown in history, Japanese). */
enum class FilterReason(val label: String) {
    FORWARDING_OFF("除外（転送オフ）"),
    APP_DISABLED("除外（アプリ別オフ）"),
    GROUP_SUMMARY("除外（グループまとめ）"),
    ONGOING("除外（常駐通知）"),
    LOW_IMPORTANCE("除外（重要度が最低）"),
    EMPTY("除外（本文なし）"),
    DUPLICATE("除外（重複）")
}

object NotificationFilter {
    // NotificationManager.IMPORTANCE_MIN. LOW (2) is forwarded since
    // v1.2.1: some messaging apps post at LOW and were silently dropped
    // by the old "< IMPORTANCE_DEFAULT" rule.
    const val IMPORTANCE_MIN = 1

    fun reason(
        forwardingEnabled: Boolean,
        appEnabled: Boolean,
        isGroupSummary: Boolean,
        isOngoing: Boolean,
        category: String?,
        importance: Int?,
        hasText: Boolean
    ): FilterReason? = when {
        !forwardingEnabled -> FilterReason.FORWARDING_OFF
        !appEnabled -> FilterReason.APP_DISABLED
        isGroupSummary -> FilterReason.GROUP_SUMMARY
        isOngoing && category != "call" && category != "alarm" ->
            FilterReason.ONGOING
        importance != null && importance <= IMPORTANCE_MIN &&
            category != "call" -> FilterReason.LOW_IMPORTANCE
        !hasText -> FilterReason.EMPTY
        else -> null
    }
}

/**
 * Identity of one posted notification instance. Including the system
 * key + postTime means a *new* message that updates an existing
 * notification (LINE/messaging style) or repeats identical text is a
 * distinct notification, while a re-post of the same instance dedupes.
 */
fun notificationInstanceId(packageName: String, key: String?, postTime: Long): String =
    "$packageName|${key ?: ""}|$postTime"

/** A notification waiting for a BLE connection; persisted across death. */
data class QueuedNotification(
    val id: Long,
    val type: Int,
    val text: String,
    val appLabel: String,
    val queuedAt: Long
)

/** One history row: every forwarding decision, with its outcome. */
data class NotificationHistoryEntry(
    val id: Long,
    val appLabel: String,
    val text: String,
    val atMillis: Long,
    val outcome: String
)

/**
 * Line-based persistence encoding (Base64 fields) for the offline queue
 * and history, so both survive process death (Xiaomi/Samsung kills)
 * without a JSON dependency. Pure JVM/Android (java.util.Base64, API 26+).
 */
object NotificationStore {
    private fun enc(s: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(s.toByteArray(Charsets.UTF_8))

    private fun dec(s: String): String =
        String(java.util.Base64.getUrlDecoder().decode(s), Charsets.UTF_8)

    fun encodeQueue(items: List<QueuedNotification>): String =
        items.joinToString("\n") {
            listOf(it.id.toString(), it.type.toString(), it.queuedAt.toString(),
                enc(it.appLabel), enc(it.text)).joinToString("\t")
        }

    fun decodeQueue(raw: String?): List<QueuedNotification> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lines().mapNotNull { line ->
            try {
                val p = line.split("\t")
                if (p.size != 5) null else QueuedNotification(
                    p[0].toLong(), p[1].toInt(), dec(p[4]), dec(p[3]), p[2].toLong()
                )
            } catch (_: Exception) { null }
        }
    }

    fun encodeHistory(items: List<NotificationHistoryEntry>): String =
        items.joinToString("\n") {
            listOf(it.id.toString(), it.atMillis.toString(),
                enc(it.appLabel), enc(it.text), enc(it.outcome)).joinToString("\t")
        }

    fun decodeHistory(raw: String?): List<NotificationHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lines().mapNotNull { line ->
            try {
                val p = line.split("\t")
                if (p.size != 5) null else NotificationHistoryEntry(
                    p[0].toLong(), dec(p[2]), dec(p[3]), p[1].toLong(), dec(p[4])
                )
            } catch (_: Exception) { null }
        }
    }
}
