package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.utils.Utils
import timber.log.Timber

/**
 * The phone's distance during a watch workout (0x48 on the all-features characteristic): a DW-H5600 family watch, which
 * has no GPS, asks for it when a workout with "use the phone's location" ([RunMeasurementCodec.withPhoneLocation]) starts.
 *
 * The watch sends `48 cmd`: [START] 0, [STOP] 1, [RESUME] 6, [SUSPEND] 7. The phone answers with 16 bytes after the code:
 * `cmd 00 C8 00 14 0A dLo dHi 34 01 40 01 01 00 DC 05`, cmd [READY] 3, [CANNOT] 4 (no GPS) or [DISTANCE] 5 with the metres
 * since the answer before (u16 little-endian; 0 in the other answers). The other bytes are fixed. Checked on a GBX-H5600:
 * runs with the phone's distance, the watch's start answered ready and the distance sent while the workout runs.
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
     * Supplied by the app: called with the watch's command and the way to answer it. Null: the watch's frames are not
     * answered.
     */
    @Volatile
    var listener: ((command: Int, reply: (ByteArray) -> Unit) -> Unit)? = null

    /** The command of a frame of the watch (`48 00`), null for another frame. */
    fun commandOf(frame: ByteArray): Int? = if (frame.size >= 2 && (frame[0].toInt() and 0xFF) == CODE) frame[1].toInt() and 0xFF else null

    /** The phone's frame, code first: [command] and, for [DISTANCE], [meters] (0 to [MAX_METERS]). */
    fun answer(
        command: Int,
        meters: Int = 0,
    ): ByteArray {
        val m = meters.coerceIn(0, MAX_METERS)
        val values = intArrayOf(CODE, command) + FIXED_HEAD + intArrayOf(m and 0xFF, (m shr 8) and 0xFF) + FIXED_TAIL
        return Utils.byteArrayOfIntArray(values)
    }

    /** A 0x48 frame from the watch: to the [listener], answered on the all-features characteristic. */
    fun onReceived(data: String) {
        val frame = runCatching { Utils.toIntArray(data).map { it.toByte() }.toByteArray() }.getOrNull() ?: return
        onFrame(frame) { RawSettingIO.write(IntArray(it.size) { i -> it[i].toInt() and 0xFF }) }
    }

    internal fun onFrame(
        frame: ByteArray,
        reply: (ByteArray) -> Unit,
    ) {
        val command = commandOf(frame) ?: return
        val l = listener
        if (l == null) {
            Timber.i("48 %02X from the watch: nobody answers", command)
            return
        }
        runCatching { l(command, reply) }.onFailure { Timber.e(it, "48 %02X: the answer failed", command) }
    }
}
