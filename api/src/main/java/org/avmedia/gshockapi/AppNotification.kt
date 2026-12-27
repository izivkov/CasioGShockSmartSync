package org.avmedia.gshockapi

import androidx.annotation.Keep

/**
 * The category byte of a notification frame. The names are older than what is known of the values; what the watch's
 * own app means by them: 0 other, 1 incoming call (deleted when the ringing stops), 2 missed call, 3 voicemail,
 * 4 social and messages, 5 schedule and alarm, 6 email (it also sends messages as 6). So [EMAIL] is voicemail on the
 * watch and [EMAIL_SMS] is email.
 */
@Keep
enum class NotificationType(val value: Int) {
    GENERIC(0),
    PHONE_CALL_URGENT(1),
    PHONE_CALL(2),
    EMAIL(3),
    MESSAGE(4),
    CALENDAR(5),
    EMAIL_SMS(6),
}

@Keep
data class AppNotification(
    val type: NotificationType,
    val timestamp: String,
    val app: String,
    val title: String,
    val text: String,
    val shortText: String = "",
    /** The watch's notification id (frame bytes 0-3, low byte first); 0 = not set yet, [NotificationIds.assign] gives one. */
    val id: Int = 0,
    /** Frame byte 5 bit 0: the watch pops the notification up and buzzes. False for one sent again after a new link: it only goes back into the list. */
    val alert: Boolean = true,
    /** What the sender knows it by (the phone's notification key); not sent to the watch. */
    val key: String? = null,
) {
    companion object {
        private const val MAX_TEXT_BYTES = 193
        private const val MAX_SHORT_TEXT_BYTES = 40
        private const val MAX_COMBINED_BYTES = 206

        fun create(
            type: NotificationType,
            timestamp: String,
            app: String,
            title: String,
            text: String,
            shortText: String = "",
        ): AppNotification {
            val truncatedShortText = truncateUtf8Bytes(shortText, MAX_SHORT_TEXT_BYTES)
            val truncatedText = truncateUtf8Bytes(text, MAX_TEXT_BYTES)
            val adjustedText = adjustTextLength(truncatedText, truncatedShortText)

            return AppNotification(
                type = type,
                timestamp = timestamp,
                app = app,
                title = title,
                text = adjustedText,
                shortText = truncatedShortText,
            )
        }

        private fun truncateUtf8Bytes(
            input: String,
            maxBytes: Int,
        ): String {
            val bytes = input.encodeToByteArray()
            return if (bytes.size <= maxBytes) {
                input
            } else {
                bytes.copyOf(maxBytes).toString(Charsets.UTF_8)
            }
        }

        private fun adjustTextLength(
            text: String,
            shortText: String,
        ): String {
            val textBytes = text.encodeToByteArray()
            val shortTextBytes = shortText.encodeToByteArray()
            val totalBytes = textBytes.size + shortTextBytes.size

            return if (totalBytes > MAX_COMBINED_BYTES) {
                val allowedTextBytes = (MAX_COMBINED_BYTES - shortTextBytes.size).coerceAtLeast(0)
                textBytes.copyOf(allowedTextBytes).toString(Charsets.UTF_8)
            } else {
                text
            }
        }
    }

    fun toMap(): Map<String, Any> =
        mapOf(
            "type" to type,
            "timestamp" to timestamp,
            "app" to app,
            "title" to title,
            "text" to text,
            "short_text" to shortText,
            "id" to id,
        )
}
