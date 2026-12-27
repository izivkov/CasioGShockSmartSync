package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.AppNotification
import org.avmedia.gshockapi.NotificationType

// ============================================================================
// Pure Functional Core: Notification Encoding & Decoding
// ============================================================================

/**
 * Pure functional core for notification packet processing.
 *
 * All methods are pure: no mutable state, no side effects.
 * Handles XOR encoding/decoding and length-prefixed string serialization.
 */
object AppNotificationIOFunctional {
    /**
     * Pure decoder: XOR decodes a hex string buffer.
     *
     * Converts hex string to bytes and applies XOR operation with key.
     * No side effects - pure transformation.
     */
    fun xorDecodeBuffer(
        buffer: String,
        key: Int = 0xFF,
    ): ByteArray =
        buffer.chunked(2)
            .map { it.toInt(16).toByte() }
            .map { (it.toInt() xor key).toByte() }
            .toByteArray()

    /**
     * Pure encoder: XOR encodes byte array.
     *
     * Applies XOR operation on all bytes with the given key.
     * No side effects - pure transformation.
     */
    fun xorEncodeBuffer(
        decodedBytes: ByteArray,
        key: Int = 0xFF,
    ): ByteArray =
        decodedBytes
            .map { (it.toInt() xor key).toByte() }
            .toByteArray()

    /**
     * Pure encoder: XOR encodes byte array to hex string.
     *
     * Encodes bytes and converts result to hex string representation.
     * No side effects - pure transformation.
     */
    fun xorEncodeBufferStr(
        decodedBytes: ByteArray,
        key: Int = 0xFF,
    ): String =
        xorEncodeBuffer(decodedBytes, key)
            .joinToString("") { "%02x".format(it) }

    /**
     * Pure parser: Reads length-prefixed string from buffer at offset.
     *
     * Format: [1 byte length][1 byte null][UTF-8 string content]
     * Returns the parsed string and the offset after the string.
     * No side effects - pure parsing.
     */
    fun readLengthPrefixedString(
        buf: ByteArray,
        offset: Int,
    ): Pair<String, Int> {
        require(offset + 2 <= buf.size) { "Not enough data to read length prefix" }
        require(buf[offset + 1] == 0x00.toByte()) { "Expected null second byte in length prefix" }

        val length = buf[offset].toUByte().toInt()

        val start = offset + 2
        val end = start + length
        require(end <= buf.size) { "String length exceeds buffer" }

        val string = buf.copyOfRange(start, end).toString(Charsets.UTF_8)
        return string to end
    }

    /**
     * Pure decoder: Decodes notification packet from byte array.
     *
     * Parses protocol buffer format:
     * - Header (6 bytes): id (4, low byte first), 00, 01
     * - Type (1 byte), Timestamp (15 bytes), then 4 length-prefixed strings
     * No side effects - pure transformation.
     */
    fun decodeNotificationPacket(buf: ByteArray): AppNotification {
        var offset = 0
        require(buf.size >= 6) { "Buffer too short" }
        val id = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8) or
            ((buf[2].toInt() and 0xFF) shl 16) or ((buf[3].toInt() and 0xFF) shl 24)
        offset += 6

        val typeByte = buf[offset++].toInt()
        val notifyType =
            NotificationType.entries.getOrNull(typeByte)
                ?: throw IllegalArgumentException("Invalid NotificationType: $typeByte")

        val timestamp = buf.copyOfRange(offset, offset + 15).toString(Charsets.US_ASCII)
        offset += 15

        val (app, offset1) = readLengthPrefixedString(buf, offset)
        val (title, offset2) = readLengthPrefixedString(buf, offset1)
        val (shortText, offset3) = readLengthPrefixedString(buf, offset2)
        val (text, _) = readLengthPrefixedString(buf, offset3)

        return AppNotification(
            type = notifyType,
            timestamp = timestamp,
            app = app,
            title = title,
            shortText = shortText,
            text = text,
            id = id,
        )
    }

    /**
     * Pure encoder: Encodes string to length-prefixed byte format.
     *
     * Format: [1 byte length][1 byte null][UTF-8 string]
     * No side effects - pure transformation.
     *
     * @throws IllegalArgumentException if UTF-8 encoded string exceeds 255 bytes
     */
    fun writeLengthPrefixedString(text: String): ByteArray {
        val encoded = text.toByteArray(Charsets.UTF_8)
        require(encoded.size <= 255) { "Encoded string too long" }
        return byteArrayOf(encoded.size.toByte(), 0x00) + encoded
    }

    /**
     * Pure encoder: Encodes AppNotification to protocol buffer format.
     *
     * Builds complete notification packet:
     * - Header (6 bytes): 00 00 00 00 00 01
     * - Type (1 byte), Timestamp (15 bytes)
     * - App name, title, short text, and full text as length-prefixed strings
     * No side effects - pure transformation.
     *
     * @throws IllegalArgumentException if any encoded string exceeds 255 bytes
     */
    fun idBytes(id: Int): ByteArray =
        byteArrayOf(id.toByte(), (id shr 8).toByte(), (id shr 16).toByte(), (id shr 24).toByte())

    /** The sizes the GBX-H5600 gives in its 0x3D 30 answer: app name, title and short text 40 bytes, text 250. */
    val WATCH_LIMITS = listOf("app" to 40, "title" to 40, "short" to 40, "text" to 250)

    /**
     * What a frame holds, for the log: id, add or delete, alert, type, time and each field's size in bytes, with the
     * fields over the watch's limits. Never the words. [inverted]: the frame as written (each byte xor 0xFF).
     */
    fun describe(inverted: ByteArray): String = runCatching {
        val b = inverted.map { (it.toInt() xor 0xFF) and 0xFF }
        val id = b[0] or (b[1] shl 8) or (b[2] shl 16) or (b[3] shl 24)
        val event = when (b[4]) { 0 -> "add"; 2 -> "delete"; else -> "event ${b[4]}" }
        val type = NotificationType.entries.firstOrNull { it.value == b[6] }?.name ?: "type ${b[6]}"
        // A delete frame has no time (15 zero bytes) and no fields.
        if (b[4] == 2 && b.size == 30 && b.subList(5, 30).all { it == 0 }) return@runCatching "id ${id.toLong() and 0xFFFFFFFFL}, delete"
        val time = b.subList(7, 22).map { it.toChar() }.joinToString("")
        var at = 22
        val sizes = WATCH_LIMITS.map { (name, _) ->
            val n = b[at] or (b[at + 1] shl 8)
            at += 2 + n
            name to n
        }
        val over = sizes.zip(WATCH_LIMITS).filter { (s, l) -> s.second > l.second }.map { it.first.first }
        "id ${id.toLong() and 0xFFFFFFFFL}, $event, ${if (b[5] == 1) "alert" else "silent (${b[5]})"}, $type, time $time, " +
            sizes.joinToString(", ") { "${it.first} ${it.second} B" } +
            (if (over.isEmpty()) "" else "; over the watch's limit: " + over.joinToString()) +
            (if (at != b.size) "; ${b.size - at} bytes left over" else "")
    }.getOrElse { "frame not readable (${inverted.size} bytes)" }

    /**
     * [text] cut to [maxBytes] of UTF-8 on whole characters, nothing added (as the watch's own app cuts each field to
     * the size the watch gives in 0x3D 30). A longer field is not shown by the watch.
     */
    fun cut(text: String, maxBytes: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        var bytes = 0
        var end = 0
        while (end < text.length) {
            val cp = text.codePointAt(end)
            val n = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
            if (bytes + n > maxBytes) break
            bytes += n
            end += Character.charCount(cp)
        }
        return text.substring(0, end)
    }

    /**
     * The frame that takes notification [id] off the watch's list, as its own app sends it when the notification is
     * gone from the phone: the id, event 2, then zeros (no alert, type 0, no time, four empty fields). 30 bytes.
     */
    fun encodeDeletePacket(id: Int): ByteArray = idBytes(id) + byteArrayOf(0x02) + ByteArray(25)

    fun encodeNotificationPacket(data: AppNotification): ByteArray =
        buildList {
            // Bytes 0-3: the notification id, low byte first (the watch keeps notifications in its list by id; every
            // frame had id 0). Byte 4: 0 = add (2 = delete). Byte 5: 1 = alert. Field meaning learned from Gadgetbridge's GBX-100 behaviour; unproven on the H5600.
            addAll(idBytes(data.id).toList())
            add(0x00)
            add(if (data.alert) 0x01 else 0x00)
            add(data.type.value.toByte())
            addAll(data.timestamp.toByteArray(Charsets.US_ASCII).toList())
            // Each field cut to the watch's size for it (40, 40, 40 and 250 bytes on the GBX-H5600).
            val fields = listOf(data.app, data.title, data.shortText, data.text)
            fields.zip(WATCH_LIMITS).forEach { (text, limit) -> addAll(writeLengthPrefixedString(cut(text, limit.second)).toList()) }
        }.toByteArray()
}

object AppNotificationIO {
    fun xorDecodeBuffer(
        buffer: String,
        key: Int = 0xFF,
    ): ByteArray = AppNotificationIOFunctional.xorDecodeBuffer(buffer, key)

    fun xorEncodeBuffer(
        decodedBytes: ByteArray,
        key: Int = 0xFF,
    ): ByteArray = AppNotificationIOFunctional.xorEncodeBuffer(decodedBytes, key)

    fun xorEncodeBufferStr(
        decodedBytes: ByteArray,
        key: Int = 0xFF,
    ): String = AppNotificationIOFunctional.xorEncodeBufferStr(decodedBytes, key)

    fun decodeNotificationPacket(buf: ByteArray): AppNotification = AppNotificationIOFunctional.decodeNotificationPacket(buf)

    fun idBytes(id: Int): ByteArray =
        byteArrayOf(id.toByte(), (id shr 8).toByte(), (id shr 16).toByte(), (id shr 24).toByte())

    fun encodeNotificationPacket(data: AppNotification): ByteArray = AppNotificationIOFunctional.encodeNotificationPacket(data)
}
