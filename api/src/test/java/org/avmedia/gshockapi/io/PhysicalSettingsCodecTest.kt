package org.avmedia.gshockapi.io

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The "set by the user" bits of 0x4F (frame byte 6): only the asked bit changes, the value bytes stay. */
class PhysicalSettingsCodecTest {
    private fun frame(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    // Background 2, bedtime 23:00, wake-up 07:00, all three bits set, max 190, resting 55, VO2max 48.
    private val all = frame(0x4F, 2, 23, 0, 7, 0, 0x07, 190, 55, 48)

    @Test
    fun clearingABitHandsOnlyThatValueBackToTheWatch() {
        val out = PhysicalSettingsCodec.withAuto(all, PhysicalSettingsCodec.Measured.RESTING_HR)!!
        assertEquals(0x05, out[6].toInt())
        for (i in all.indices) if (i != 6) assertEquals("byte $i", all[i], out[i])
        val body = PhysicalSettingsCodec.parseBody(out)!!
        assertTrue(body.maxHrByUser)
        assertFalse(body.restingHrByUser)
        assertTrue(body.vo2maxByUser)
        assertEquals(55, body.restingHr)
    }

    @Test
    fun eachValueHasItsOwnBit() {
        val none = frame(0x4F, 2, 23, 0, 7, 0, 0x00, 190, 55, 48)
        assertEquals(0x01, PhysicalSettingsCodec.withByUser(none, PhysicalSettingsCodec.Measured.MAX_HR, true)!![6].toInt())
        assertEquals(0x02, PhysicalSettingsCodec.withByUser(none, PhysicalSettingsCodec.Measured.RESTING_HR, true)!![6].toInt())
        assertEquals(0x04, PhysicalSettingsCodec.withByUser(none, PhysicalSettingsCodec.Measured.VO2MAX, true)!![6].toInt())
        assertArrayEquals(none, PhysicalSettingsCodec.withAuto(none, PhysicalSettingsCodec.Measured.VO2MAX))
    }

    @Test
    fun otherFlagBitsStay() {
        val high = frame(0x4F, 2, 23, 0, 7, 0, 0xF1, 190, 55, 48)
        assertEquals(0xF0, PhysicalSettingsCodec.withAuto(high, PhysicalSettingsCodec.Measured.MAX_HR)!![6].toInt() and 0xFF)
    }

    @Test
    fun aShortOrForeignFrameIsNotChanged() {
        assertNull(PhysicalSettingsCodec.withAuto(frame(0x4F, 2, 23, 0), PhysicalSettingsCodec.Measured.MAX_HR))
        assertNull(PhysicalSettingsCodec.withAuto(frame(0x41, 2, 23, 0, 7, 0, 7, 190, 55, 48), PhysicalSettingsCodec.Measured.MAX_HR))
    }
}
