package org.avmedia.gshockapi.io

/**
 * Timer name 0x44 of the DW-H5600 family: the name of each of the Interval timer's five timers (0x2A). Read with the
 * timer's number (`44 01` to `44 05`); the answer is `44 <n> <name>`: the name in ASCII, filled with 00 to the end of
 * the frame (20 bytes on a GBX-H5600: 18 name bytes). The watch's own names are WORKOUT_1 to WORKOUT_5; an empty name
 * stands for that default. A name is up to [MAX] characters: A to Z, 0 to 9 and `/+-_?&`. A write is the whole frame
 * as read with only the name bytes changed, at its read length. Writing is checked on a GBX-H5600.
 */
object TimerNameCodec {
    const val CODE = 0x44
    const val TIMERS = 5
    const val MAX = 14

    /** The characters the watch can show in a name besides A to Z and 0 to 9. */
    const val SIGNS = "/+-_?&"

    private const val INDEX_AT = 1
    private const val NAME_AT = 2

    /** The watch's own name of timer [n]: WORKOUT_1 to WORKOUT_5. */
    fun default(n: Int): String = "WORKOUT_$n"

    fun request(n: Int): ByteArray = byteArrayOf(CODE.toByte(), n.toByte())

    fun allowed(c: Char): Boolean = c in 'A'..'Z' || c in '0'..'9' || c in SIGNS

    /** [text] as the watch can take it: upper case, only the allowed characters, at most [MAX]. */
    fun clean(text: String): String = text.uppercase().filter(::allowed).take(MAX)

    /** A name the watch takes: [MAX] characters at most, each one allowed (empty is the default). */
    fun valid(name: String): Boolean = name.length <= MAX && name.all(::allowed)

    data class Name(val timer: Int, val name: String) {
        /** The name the watch shows: its own default while empty. */
        val shown: String get() = name.ifEmpty { default(timer) }
    }

    /** The timer and its name, or null when the frame is not the known layout (wrong code, timer outside 1 to 5, no name bytes). */
    fun parse(frame: ByteArray): Name? {
        if (frame.size <= NAME_AT || frame[0] != CODE.toByte()) return null
        val n = frame[INDEX_AT].toInt() and 0xFF
        if (n !in 1..TIMERS) return null
        val bytes = frame.copyOfRange(NAME_AT, frame.size)
        val end = bytes.indexOf(0).let { if (it < 0) bytes.size else it }
        return Name(n, String(bytes, 0, end, Charsets.US_ASCII))
    }

    /**
     * The frame as read with the name [name] (empty: the watch's default, written as WORKOUT_n), filled with 00 to the
     * read length; null when the frame is not the known layout, the name is not [valid] or does not fit.
     */
    fun withName(frame: ByteArray, name: String): ByteArray? {
        val now = parse(frame) ?: return null
        if (!valid(name)) return null
        val text = name.ifEmpty { default(now.timer) }.toByteArray(Charsets.US_ASCII)
        if (text.size > frame.size - NAME_AT) return null
        return frame.copyOf().also {
            for (i in NAME_AT until it.size) it[i] = 0
            text.copyInto(it, NAME_AT)
        }
    }

    /** The bytes a name change may touch: all after the timer's number (as far as any frame of this code reaches). */
    val NAME_BYTES: Set<Int> = (NAME_AT until 64).toSet()

    fun hex(frame: ByteArray): String = frame.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
