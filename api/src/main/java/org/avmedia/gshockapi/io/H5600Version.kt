package org.avmedia.gshockapi.io

/**
 * The version answer (0x20) of the DW-H5600 family: value index 3 is the main software version. It equals the version
 * of the main processor file the vendor's update server holds for the model (0x12, shown as 18, on a GBX-H5600). The
 * other bytes are not decoded here.
 */
object H5600Version {
    const val CODE = 0x20
    private const val MAIN_INDEX = 3

    /** The main software version, or null for a frame of another code or too short. */
    fun main(frame: ByteArray): Int? = if (Frame.hasIndex(frame, CODE, MAIN_INDEX)) Frame.u8(frame, MAIN_INDEX) else null
}
