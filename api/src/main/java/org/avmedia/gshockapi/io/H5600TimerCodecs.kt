package org.avmedia.gshockapi.io

/**
 * DW-H5600 family timer frame (0x18): index 0 to 2 are hours, minutes and seconds of the countdown timer's start time,
 * index 4 the breathing exercise length in minutes. The watch sets the timer in 1 second steps up to 60 minutes; the
 * hours byte is written 0. Every other byte stays as read, so a timer change keeps the breathing length (a fresh 0x18
 * frame would set it to 0). Checked on a GBX-H5600: 10'00", 10'30", 3'00", 0'10" and 56'10" written and kept, and the
 * breathing length 3 and 4 written and kept.
 */
object CountdownTimerCodec {
    const val CODE = 0x18
    private const val BREATHING_INDEX = 4
    val SECONDS_RANGE: IntRange = 1..3599
    val BREATHING_RANGE: IntRange = 1..10

    /** The start time in seconds; null for a frame of another code, too short, or with a minute or second above 59. */
    fun seconds(frame: ByteArray): Int? {
        if (!Frame.hasIndex(frame, CODE, BREATHING_INDEX)) return null
        val h = Frame.u8(frame, 0) ?: return null
        val m = Frame.u8(frame, 1) ?: return null
        val s = Frame.u8(frame, 2) ?: return null
        if (h > 23 || m > 59 || s > 59) return null
        return h * 3600 + m * 60 + s
    }

    /** The breathing exercise length in minutes, as the watch has it. */
    fun breathingMinutes(frame: ByteArray): Int? = if (seconds(frame) == null) null else Frame.u8(frame, BREATHING_INDEX)

    /** [frame] with the start time [seconds] (hours 0); null when the frame is not readable or the value is outside [SECONDS_RANGE]. */
    fun withSeconds(
        frame: ByteArray,
        seconds: Int,
    ): ByteArray? {
        if (seconds(frame) == null || seconds !in SECONDS_RANGE) return null
        return Frame.withBytes(frame, mapOf(0 to 0, 1 to seconds / 60, 2 to seconds % 60))
    }

    /** [frame] with the breathing exercise length [minutes] ([BREATHING_RANGE]); the timer stays. */
    fun withBreathingMinutes(
        frame: ByteArray,
        minutes: Int,
    ): ByteArray? {
        if (seconds(frame) == null || minutes !in BREATHING_RANGE) return null
        return Frame.withBytes(frame, mapOf(BREATHING_INDEX to minutes))
    }

    val TIMER_BYTES: Set<Int> = setOf(1, 2, 3)
    val BREATHING_BYTES: Set<Int> = setOf(BREATHING_INDEX + 1)
}

/**
 * Program timer (0x2A), the interval timer's own settings. Read with the bare code; the answer is 17 bytes:
 * `2A <repeat> <timer 1> ... <timer 5>`, each timer 3 bytes: seconds (BCD), minutes (BCD) and a third byte that a
 * change never touches. The repeat byte is a plain
 * number (10 is 0x0A). A write is the whole frame as read, with only the changed bytes. Checked on a GBX-H5600:
 * `2A 01 00 10 00 ...` is repeat 1, timer 1 10'00" as the watch shows it; 30'00" written as `00 30` was kept, and a
 * minutes byte that is not BCD (0x1E) came back corrected (0x24), so only BCD is written.
 */
object ProgramTimerCodec {
    const val CODE = 0x2A
    const val SIZE = 17
    const val TIMERS = 5
    val REPEAT_RANGE = 1..10
    val MINUTE_RANGE = 0..59
    val SECOND_RANGE = 0..59

    private const val REPEAT_AT = 1
    private const val FIRST_TIMER_AT = 2
    private const val TIMER_SIZE = 3

    /** [kind] is the timer's third byte, kept as read. */
    data class Timer(val minutes: Int, val seconds: Int, val kind: Int) {
        val totalSeconds: Int get() = minutes * 60 + seconds
    }

    data class Setting(val repeat: Int, val timers: List<Timer>)

    private fun at(n: Int): Int = FIRST_TIMER_AT + TIMER_SIZE * (n - 1)

    private fun bcd(b: Byte): Int? {
        val v = b.toInt() and 0xFF
        val hi = v shr 4
        val lo = v and 0x0F
        return if (hi > 9 || lo > 9) null else hi * 10 + lo
    }

    private fun toBcd(v: Int): Byte = (((v / 10) shl 4) or (v % 10)).toByte()

    /** The setting, or null when the frame is not the known layout (wrong code, too short, a byte that is not BCD). */
    fun parse(frame: ByteArray): Setting? {
        if (frame.size < SIZE || frame[0] != CODE.toByte()) return null
        val timers =
            (1..TIMERS).map { n ->
                val i = at(n)
                Timer(bcd(frame[i + 1]) ?: return null, bcd(frame[i]) ?: return null, frame[i + 2].toInt() and 0xFF)
            }
        return Setting(frame[REPEAT_AT].toInt() and 0xFF, timers)
    }

    /** Repeat 1 to 10; anything else is refused. */
    fun withRepeat(
        frame: ByteArray,
        repeat: Int,
    ): ByteArray? = if (parse(frame) == null || repeat !in REPEAT_RANGE) null else frame.copyOf().also { it[REPEAT_AT] = repeat.toByte() }

    /** Timer [n] (1 to 5) to [minutes] and [seconds] (0 to 59 each); its kind byte stays as read. */
    fun withTimer(
        frame: ByteArray,
        n: Int,
        minutes: Int,
        seconds: Int,
    ): ByteArray? {
        if (parse(frame) == null || n !in 1..TIMERS || minutes !in MINUTE_RANGE || seconds !in SECOND_RANGE) return null
        return frame.copyOf().also {
            it[at(n)] = toBcd(seconds)
            it[at(n) + 1] = toBcd(minutes)
        }
    }

    val REPEAT_BYTES: Set<Int> = setOf(REPEAT_AT)

    /** The bytes a change of timer [n] may touch (seconds and minutes, never the kind). */
    fun timerBytes(n: Int): Set<Int> = setOf(at(n), at(n) + 1)
}

/**
 * Timer name (0x44): the name of each of the interval timer's five timers ([ProgramTimerCodec]). Read with the timer's
 * number (`44 01` to `44 05`); the answer is `44 <n> <name>`: the name in ASCII, filled with 00 to the end of the frame
 * (20 bytes on a GBX-H5600). The watch's own names are WORKOUT_1 to WORKOUT_5, as read from a GBX-H5600.
 *
 * A name is up to [MAX] characters: A to Z, 0 to 9 and the signs in [SIGNS]. A write is the frame as read with only the
 * name bytes changed, at its read length. Checked on a GBX-H5600: a new name for timer 1 was kept and shown in the
 * interval timer, and WORKOUT_1 written back restored it.
 */
object TimerNameCodec {
    const val CODE = 0x44
    const val TIMERS = 5
    const val MAX = 14

    /** The signs a name may hold besides A to Z and 0 to 9. */
    const val SIGNS = "/+-_?&"

    private const val INDEX_AT = 1
    private const val NAME_AT = 2

    data class Name(val timer: Int, val name: String)

    fun request(n: Int): ByteArray = byteArrayOf(CODE.toByte(), n.toByte())

    /** The watch's own name of timer [n]. */
    fun default(n: Int): String = "WORKOUT_$n"

    fun allowed(c: Char): Boolean = c in 'A'..'Z' || c in '0'..'9' || c in SIGNS

    /** A name the watch takes: 1 to [MAX] characters, each [allowed]. */
    fun valid(name: String): Boolean = name.length in 1..MAX && name.all(::allowed)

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
     * [frame] with the name [name], filled with 00 to the read length; null when the frame is not the known layout, the
     * name is not [valid] or does not fit the frame.
     */
    fun withName(
        frame: ByteArray,
        name: String,
    ): ByteArray? {
        if (parse(frame) == null || !valid(name)) return null
        val text = name.toByteArray(Charsets.US_ASCII)
        if (text.size > frame.size - NAME_AT) return null
        return frame.copyOf().also {
            it.fill(0, NAME_AT)
            text.copyInto(it, NAME_AT)
        }
    }

    /** The bytes a name change of [frame] may touch: all after the timer's number. */
    fun nameBytes(frame: ByteArray): Set<Int> = (NAME_AT until frame.size).toSet()
}
