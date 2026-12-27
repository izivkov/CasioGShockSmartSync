package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.log.LibraryLog

/**
 * The phone's distance during a watch workout (code `0x48` on the all-features characteristic): a watch without GPS asks
 * for it when a workout with "use the phone's location" (0x40 byte 0 bit 3) starts, and corrects its own distance with it.
 *
 * The watch sends `48 cmd`: [START] 0, [STOP] 1, [RESUME] 6, [SUSPEND] 7. The phone answers with 16 bytes after the code:
 * `cmd 00 C8 00 14 0A dLo dHi 34 01 40 01 01 00 DC 05`, cmd [READY] 3, [CANNOT] 4 (no GPS) or [DISTANCE] 5 with the metres
 * between this phone position and the one before (u16 little-endian; 0 in the other answers). The other bytes are fixed.
 */
object RunLocationFrames {
    const val CODE = 0x48
    const val START = 0
    const val STOP = 1
    const val RESUME = 6
    const val SUSPEND = 7
    const val READY = 3
    const val CANNOT = 4
    const val DISTANCE = 5
    const val MAX_METERS = 0xFFFF

    private val FIXED_HEAD = intArrayOf(0x00, 0xC8, 0x00, 0x14, 0x0A)
    private val FIXED_TAIL = intArrayOf(0x34, 0x01, 0x40, 0x01, 0x01, 0x00, 0xDC, 0x05)

    /**
     * Called with the watch's link key, the watch's command and the way to answer that watch (a frame written on its link).
     * Null: nobody answers (the app is not ready).
     */
    @Volatile var listener: ((watch: String, command: Int, reply: (ByteArray) -> Unit) -> Unit)? = null

    /** The command of a frame of the watch (`48 00`), null for another frame. */
    fun commandOf(frame: ByteArray): Int? =
        if (frame.size >= 2 && (frame[0].toInt() and 0xFF) == CODE) frame[1].toInt() and 0xFF else null

    /** The phone's frame, code first: [command] and, for [DISTANCE], [meters] (0 to [MAX_METERS]). */
    fun answer(command: Int, meters: Int = 0): ByteArray {
        val m = meters.coerceIn(0, MAX_METERS)
        val values = intArrayOf(CODE, command) + FIXED_HEAD + intArrayOf(m and 0xFF, (m shr 8) and 0xFF) + FIXED_TAIL
        return ByteArray(values.size) { values[it].toByte() }
    }

    fun name(command: Int): String = when (command) {
        START -> "start"; STOP -> "stop"; RESUME -> "resume"; SUSPEND -> "suspend"
        READY -> "ready"; CANNOT -> "no GPS"; DISTANCE -> "distance"
        else -> "0x%02X".format(command)
    }

    /** A frame of [watch]'s link: to the [listener] with its own reply. */
    internal fun onFrame(watch: String, frame: ByteArray, reply: (ByteArray) -> Unit) {
        val command = commandOf(frame) ?: return
        val l = listener
        if (l == null) {
            LibraryLog.log(LibraryLog.Source.Watch, "48 ${name(command)} from the watch: nobody answers")
            return
        }
        runCatching { l(watch, command, reply) }.onFailure { LibraryLog.log(LibraryLog.Source.Watch, "48 ${name(command)}: the answer failed (${it.javaClass.simpleName})") }
    }
}
