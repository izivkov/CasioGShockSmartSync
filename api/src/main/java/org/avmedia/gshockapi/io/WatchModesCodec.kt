package org.avmedia.gshockapi.io

/**
 * The watch mode list of the H5600 family (0x52): the functions the watch steps through with its mode button, in that
 * order. 19 slots after the code byte, one function code each, the used ones first, then 00 to the end; no count, no
 * flags. The whole frame is written at once: a function left out is hidden on the watch and the rest move up. Which
 * functions a model offers is not in the frame (it comes from the vendor's server), so a caller offers only codes the
 * watch itself has sent. Time and date (01) is always first. Not checked on a watch yet: that a write is kept, and
 * what the watch does with a frame it does not like.
 */
object WatchModesCodec {
    const val CODE = 0x52
    const val SLOTS = 19
    const val TIME = 0x01

    /** The frame bytes a write may change: the 19 slots. */
    val BYTES: Set<Int> = (1..SLOTS).toSet()

    /** Function code to its English name, as the watch's manuals name the modes. */
    val NAMES: Map<Int, String> = linkedMapOf(
        0x01 to "Time and date", 0x02 to "Heart rate", 0x03 to "Life log", 0x04 to "Stress", 0x05 to "Nightly Recharge",
        0x06 to "Activity log", 0x07 to "Cardio load status", 0x08 to "Breathing exercise", 0x09 to "Notification",
        0x0A to "Blood oxygen", 0x0B to "Altimeter", 0x0C to "Barometer", 0x0D to "Compass", 0x0E to "Stopwatch",
        0x0F to "Timer", 0x10 to "World time", 0x11 to "Almanac", 0x12 to "QR", 0x13 to "Tide graph",
    )

    fun name(code: Int): String = NAMES[code] ?: "0x%02X".format(code)

    /** The functions in [frame], in the watch's order (empty slots left out); null when it is no full 0x52 answer. */
    fun parse(frame: ByteArray): List<Int>? {
        if (frame.size < 1 + SLOTS || (frame[0].toInt() and 0xFF) != CODE) return null
        return (1..SLOTS).map { frame[it].toInt() and 0xFF }.filter { it != 0 }
    }

    /** Why [codes] may not be written, null when they may: Time first, each once, known codes, at most [SLOTS]. */
    fun refusal(codes: List<Int>): String? = when {
        codes.isEmpty() -> "no function"
        codes.first() != TIME -> "Time and date must be first"
        codes.size > SLOTS -> "at most $SLOTS functions"
        codes.toSet().size != codes.size -> "a function twice"
        codes.any { it !in NAMES } -> "unknown function " + codes.first { it !in NAMES }.let { "0x%02X".format(it) }
        else -> null
    }

    /** [frame] with its slots set to [codes] from slot 1 and 00 after them; bytes after the slots stay. Null when refused. */
    fun encode(frame: ByteArray, codes: List<Int>): ByteArray? {
        if (parse(frame) == null || refusal(codes) != null) return null
        val out = frame.copyOf()
        for (i in 0 until SLOTS) out[1 + i] = (codes.getOrNull(i) ?: 0).toByte()
        return out
    }

    /** "01 Time and date, 09 Notification", for a log line. */
    fun describe(codes: List<Int>): String = codes.joinToString(", ") { "%02X %s".format(it, name(it)) }
}
