package org.avmedia.gshockapi.driver

import org.avmedia.gshockapi.io.WatchModesCodec

/**
 * The watch mode list ([Keys.WATCH_MODES], 0x52) as a frame setting of the H5600 family: the value is the list of
 * function codes in the watch's order, written as one frame and read back. Checked on a GBX-H5600.
 */
object WatchModesSetting : FrameSetting {
    override val key: String get() = Keys.WATCH_MODES.id
    override val code: Int = WatchModesCodec.CODE
    override val touched: Set<Int> = WatchModesCodec.BYTES

    override fun decode(frame: ByteArray): Any? = WatchModesCodec.parse(frame)

    override fun encode(frame: ByteArray, value: Any): ByteArray? {
        val codes = (value as? List<*>)?.map { it as? Int ?: return null } ?: return null
        return WatchModesCodec.encode(frame, codes)
    }
}
