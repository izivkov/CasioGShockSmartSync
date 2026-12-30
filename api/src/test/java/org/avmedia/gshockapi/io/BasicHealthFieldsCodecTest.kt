package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wear detection in the basic settings (0x13 frame byte 12 bit 0x40): only that bit changes. */
class BasicHealthFieldsCodecTest {
    private fun frame(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    // Light on, km, step reminder on, night window 22:30 to 07:15.
    private val basic = frame(0x13, 0x01, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 22, 30, 7, 15)

    @Test
    fun wearDetectionIsBitSixOfTheUnitByte() {
        assertFalse(BasicHealthFieldsCodec.parse(basic)!!.wearDetection)
        val on = BasicHealthFieldsCodec.withWearDetection(basic, true)!!
        assertEquals(0x42, on[12].toInt())
        for (i in basic.indices) if (i != 12) assertEquals("byte $i", basic[i], on[i])
        val fields = BasicHealthFieldsCodec.parse(on)!!
        assertTrue(fields.wearDetection)
        assertTrue(fields.stepReminder)
        assertEquals(LengthUnit.KM, fields.unit)
        assertEquals(0x02, BasicHealthFieldsCodec.withWearDetection(on, false)!![12].toInt())
    }

    @Test
    fun aShortFrameIsNotChanged() {
        assertNull(BasicHealthFieldsCodec.withWearDetection(frame(0x13, 0x01, 0x01), true))
    }
}
