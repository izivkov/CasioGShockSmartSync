package org.avmedia.gshockapi.io

/**
 * The countdown timer of the H5600 family (0x18), code byte first: bytes 1, 2 and 3 are hours, minutes and seconds of the
 * timer's start time; byte 5 is the breathing exercise length in minutes (the data file's `breathing.duration_min`) and
 * byte 6 the seconds of that length (0 in practice). The watch sets the
 * timer in 1 second steps up to 60 minutes; how 60:00 is written is not known (by the layout likely `01 00 00`), so this
 * codec writes 0:01 to 59:59 with hours 0. Every other byte stays as read.
 */
object CountdownTimerCodec {
    const val CODE = 0x18
    val RANGE: IntRange = 1..3599
    val BYTES: Set<Int> = setOf(1, 2, 3)
    const val BREATHING_MINUTES_POSITION = 5
    const val BREATHING_SECONDS_POSITION = 6

    /** The breathing exercise length in minutes (byte 5); null for a frame of another code or too short. */
    fun breathingMinutes(frame: ByteArray): Int? =
        frame.takeIf { it.size > BREATHING_MINUTES_POSITION && (it[0].toInt() and 0xFF) == CODE }?.let { it[BREATHING_MINUTES_POSITION].toInt() and 0xFF }

    /** The start time in seconds; null for a frame of another code, too short, or with a minute or second above 59. */
    fun seconds(frame: ByteArray): Int? {
        if (frame.size < 4 || (frame[0].toInt() and 0xFF) != CODE) return null
        val h = frame[1].toInt() and 0xFF
        val m = frame[2].toInt() and 0xFF
        val s = frame[3].toInt() and 0xFF
        if (h > 23 || m > 59 || s > 59) return null
        return h * 3600 + m * 60 + s
    }

    /** [frame] with the start time [seconds]; null when the frame is not readable or the value is outside [RANGE]. */
    fun withSeconds(frame: ByteArray, seconds: Int): ByteArray? {
        if (seconds(frame) == null || seconds !in RANGE) return null
        return frame.copyOf().also {
            it[1] = 0
            it[2] = (seconds / 60).toByte()
            it[3] = (seconds % 60).toByte()
        }
    }
}

/**
 * The version answer (0x20) of the H5600 family, after the code byte: 0 DST rules, 1 DST id, 2 protect version,
 * 3 main software, 12 Bluetooth firmware, 16 second processor software. The main software byte equals the version of
 * the main processor file the vendor's update server holds for the model (0x12 on the GBX-H5600).
 */
object H5600Version {
    data class Version(val main: Int, val sub: Int?, val bluetooth: Int?)

    fun decode(frame: ByteArray): Version? {
        if (frame.size < 5 || (frame[0].toInt() and 0xFF) != 0x20) return null
        fun at(i: Int) = frame.getOrNull(i + 1)?.let { it.toInt() and 0xFF }
        return Version(at(3)!!, at(16), at(12))
    }

    /** "18", the main software as a whole number. */
    fun text(v: Version): String = v.main.toString()
}

/**
 * The activity settings frame (0x57): byte 1 is a command, 0 nothing, 2 reset the stride the watch learned (back to the
 * stride worked out from the height). The rest is written back as read. After the reset the watch may answer byte 1 as
 * 0 again, so the read-back compares the other bytes only. Not checked on a watch yet.
 */
object StrideResetCodec {
    const val CODE = 0x57
    const val RESET = 2
    val BYTES: Set<Int> = setOf(1)

    fun withReset(frame: ByteArray): ByteArray? {
        if (frame.size < 2 || (frame[0].toInt() and 0xFF) != CODE) return null
        return frame.copyOf().also { it[1] = RESET.toByte() }
    }

    /** The read-back after a reset: same size, every byte but the command equal. */
    fun matches(back: ByteArray, expected: ByteArray): Boolean =
        back.size == expected.size && back.indices.all { it == 1 || back[it] == expected[it] }
}
