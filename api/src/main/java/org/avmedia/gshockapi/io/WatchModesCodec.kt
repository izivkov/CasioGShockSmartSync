package org.avmedia.gshockapi.io

/**
 * DW-H5600 family watch mode list (0x52): the functions the mode button steps through, in that order. 19 slots after the
 * code byte, one function code each, the used ones first, then 00 to the end; no count, no flags. The whole frame is
 * written at once: a function left out is hidden on the watch and the ones after it move up. Which functions a model has
 * is not in the frame, so offer only codes the watch itself has sent. Time and date (01) is always first.
 *
 * Checked on a GBX-H5600: a new order is kept (read back the same, and still so on the next connection).
 */
object WatchModesCodec {
    const val CODE = 0x52
    const val SLOTS = 19
    const val TIME = 0x01

    /** Frame bytes a write may change: the 19 slots. */
    val BYTES: Set<Int> = (1..SLOTS).toSet()

    /** Function code to its name, as the watches' manuals name the modes. */
    val NAMES: Map<Int, String> =
        linkedMapOf(
            0x01 to "Time and date",
            0x02 to "Heart rate",
            0x03 to "Life log",
            0x04 to "Stress",
            0x05 to "Nightly Recharge",
            0x06 to "Activity log",
            0x07 to "Cardio load status",
            0x08 to "Breathing exercise",
            0x09 to "Notification",
            0x0A to "Blood oxygen",
            0x0B to "Altimeter",
            0x0C to "Barometer",
            0x0D to "Compass",
            0x0E to "Stopwatch",
            0x0F to "Timer",
            0x10 to "World time",
            0x11 to "Almanac",
            0x12 to "QR",
            0x13 to "Tide graph",
        )

    fun name(code: Int): String = NAMES[code] ?: "0x%02X".format(code)

    /** The functions in [frame], in the watch's order (empty slots left out); null when it is not a full 0x52 answer. */
    fun parse(frame: ByteArray): List<Int>? {
        if (frame.size < 1 + SLOTS || (frame[0].toInt() and 0xFF) != CODE) return null
        return (1..SLOTS).map { frame[it].toInt() and 0xFF }.filter { it != 0 }
    }

    /** Why [codes] may not be written, null when they may: Time and date first, each once, known codes, at most [SLOTS]. */
    fun refusal(codes: List<Int>): String? =
        when {
            codes.isEmpty() -> "no function"
            codes.first() != TIME -> "Time and date must be first"
            codes.size > SLOTS -> "at most $SLOTS functions"
            codes.toSet().size != codes.size -> "a function twice"
            codes.any { it !in NAMES } -> "unknown function " + "0x%02X".format(codes.first { it !in NAMES })
            else -> null
        }

    /** [frame] with its slots set to [codes] from slot 1 and 00 after them; bytes after the slots stay. Null when refused. */
    fun encode(
        frame: ByteArray,
        codes: List<Int>,
    ): ByteArray? {
        if (parse(frame) == null || refusal(codes) != null) return null
        val out = frame.copyOf()
        for (i in 0 until SLOTS) out[1 + i] = (codes.getOrNull(i) ?: 0).toByte()
        return out
    }
}
