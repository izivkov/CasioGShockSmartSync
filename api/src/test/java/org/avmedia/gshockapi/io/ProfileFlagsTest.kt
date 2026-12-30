package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wrist and energy unit bits of the profile (0x45 frame byte 1): only the asked bit changes. Made-up profile values. */
class ProfileFlagsTest {
    private fun frame(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    // 175 cm, 70 kg, born 1990-06-15, flags 0, as the watch keeps it (indices 1 to 8 inverted).
    private val profile = ProfileCodec.flip(frame(0x45, 0x00, 0x75, 0x01, 0x70, 0x00, 0x90, 0x19, 0x06, 0x15))

    private fun onlyByteOneChanged(out: ByteArray) {
        for (i in profile.indices) if (i != 1) assertEquals("byte $i", profile[i], out[i])
    }

    @Test
    fun rightWristIsBitOne() {
        assertFalse(ProfileCodec.parse(profile)!!.rightWrist)
        val right = ProfileCodec.withRightWrist(profile, true)!!
        assertEquals(0x02, right[1].toInt())
        onlyByteOneChanged(right)
        val p = ProfileCodec.parse(right)!!
        assertTrue(p.rightWrist)
        assertEquals(175, p.heightCm)
        assertEquals(70, p.weightKg)
        assertEquals(0x00, ProfileCodec.withRightWrist(right, false)!![1].toInt())
    }

    @Test
    fun energyInKjIsBitFour() {
        val kj = ProfileCodec.withEnergyInKj(profile, true)!!
        assertEquals(0x10, kj[1].toInt())
        onlyByteOneChanged(kj)
        assertTrue(ProfileCodec.parse(kj)!!.energyNotKcal)
        assertFalse(ProfileCodec.parse(kj)!!.rightWrist)
    }

    @Test
    fun otherFlagBitsStay() {
        val female = ProfileCodec.withFemale(profile, true)!!
        assertEquals(0x03, ProfileCodec.withRightWrist(female, true)!![1].toInt())
        assertEquals(0x11, ProfileCodec.withEnergyInKj(female, true)!![1].toInt())
    }

    @Test
    fun anUnreadableProfileIsNotChanged() {
        assertNull(ProfileCodec.withRightWrist(frame(0x45, 0x00, 0x75), true))
        assertNull(ProfileCodec.withEnergyInKj(frame(0x4F, 0x00, 0x75, 0x01, 0x70, 0x00, 0x90, 0x19, 0x06, 0x15), true))
    }
}
