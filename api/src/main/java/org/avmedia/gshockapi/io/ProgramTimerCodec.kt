package org.avmedia.gshockapi.io

/**
 * Program timer 0x2A of the DW-H5600 family (the Interval timer workout's own settings). Read with the bare code; the
 * answer is 17 bytes: `2A <repeat> <timer 1> ... <timer 5>`, each timer 3 bytes: seconds (BCD), minutes (BCD) and a
 * kind byte (0 work A, 1 work B, 2 rush, 3 rest). The watch does not show the kind: a change never touches it.
 * The repeat byte is a plain number (10 is 0x0A). A write is the whole frame as read, with only the changed bytes, at
 * its read length. Read and write checked on a GBX-H5600: `2A 01 00 10 00 ...` is repeat 1, timer 1 10'00" as the
 * watch shows it; a minutes byte written as 0x1E came back as 0x24 (the watch corrects a byte that is not BCD), 0x30
 * was kept.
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

    data class Timer(val minutes: Int, val seconds: Int, val kind: Int) {
        val totalSeconds: Int get() = minutes * 60 + seconds
    }

    data class Setting(val repeat: Int, val timers: List<Timer>)

    fun request(): ByteArray = byteArrayOf(CODE.toByte())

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
        val timers = (1..TIMERS).map { n ->
            val i = at(n)
            Timer(bcd(frame[i + 1]) ?: return null, bcd(frame[i]) ?: return null, frame[i + 2].toInt() and 0xFF)
        }
        return Setting(frame[REPEAT_AT].toInt() and 0xFF, timers)
    }

    /** Repeat 1 to 10; anything else is refused. */
    fun withRepeat(frame: ByteArray, repeat: Int): ByteArray? =
        if (parse(frame) == null || repeat !in REPEAT_RANGE) null else frame.copyOf().also { it[REPEAT_AT] = repeat.toByte() }

    /** Timer [n] (1 to 5) to [minutes] and [seconds] (0 to 59 each); its kind byte stays as read. */
    fun withTimer(frame: ByteArray, n: Int, minutes: Int, seconds: Int): ByteArray? {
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
