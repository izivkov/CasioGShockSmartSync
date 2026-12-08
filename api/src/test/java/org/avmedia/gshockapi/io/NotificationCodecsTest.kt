package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class NotificationCodecsTest {

    private fun soundFrame(soundMode: Int, vibrationMode: Int): ByteArray {
        val flags = (soundMode and 3) or ((vibrationMode and 3) shl 2)
        return byteArrayOf(0x42.toByte(), flags.toByte(), 0x00, 0x00, 0x00, 0x00, 0x01)
    }

    @Test
    fun testParseSoundMode() {
        val frame = soundFrame(soundMode = 1, vibrationMode = 1) // 0x05 CUSTOM
        val setting = NotificationSoundCodec.parse(frame)
        assertNotNull(setting)
        assertEquals(1, setting!!.soundMode)
        assertEquals(1, setting.vibrationMode)
    }

    @Test
    fun testTransitionFromCustomToOffOrOn() {
        val customFrame = soundFrame(soundMode = 1, vibrationMode = 1) // 0x05 CUSTOM

        // Turn Sound Off -> should transition to ALL_OFF (0x00)
        val soundOff = NotificationSoundCodec.withSoundMode(customFrame, 0)
        assertNotNull(soundOff)
        val parsedSoundOff = NotificationSoundCodec.parse(soundOff!!)
        assertEquals(0, parsedSoundOff!!.soundMode)
        assertEquals(0, parsedSoundOff.vibrationMode) // Vibration moved away from CUSTOM to Off

        // Turn Sound On -> should transition to SOUND_ONLY (0x02)
        val soundOn = NotificationSoundCodec.withSoundMode(customFrame, 2)
        assertNotNull(soundOn)
        val parsedSoundOn = NotificationSoundCodec.parse(soundOn!!)
        assertEquals(2, parsedSoundOn!!.soundMode)
        assertEquals(0, parsedSoundOn.vibrationMode) // Vibration moved away from CUSTOM to Off

        // Turn Vibration Off -> should transition to ALL_OFF (0x00)
        val vibeOff = NotificationSoundCodec.withVibrationMode(customFrame, 0)
        assertNotNull(vibeOff)
        val parsedVibeOff = NotificationSoundCodec.parse(vibeOff!!)
        assertEquals(0, parsedVibeOff!!.soundMode)
        assertEquals(0, parsedVibeOff.vibrationMode)

        // Turn Vibration On -> should transition to VIBE_ONLY (0x08)
        val vibeOn = NotificationSoundCodec.withVibrationMode(customFrame, 2)
        assertNotNull(vibeOn)
        val parsedVibeOn = NotificationSoundCodec.parse(vibeOn!!)
        assertEquals(0, parsedVibeOn!!.soundMode)
        assertEquals(2, parsedVibeOn.vibrationMode)
    }

    @Test
    fun testTransitionWhenNotCustom() {
        val soundOnly = soundFrame(soundMode = 2, vibrationMode = 0) // 0x02 SOUND_ONLY

        // Turn Vibration On -> ALL_ON (0x0A)
        val vibeOn = NotificationSoundCodec.withVibrationMode(soundOnly, 2)
        val parsedVibeOn = NotificationSoundCodec.parse(vibeOn!!)
        assertEquals(2, parsedVibeOn!!.soundMode)
        assertEquals(2, parsedVibeOn.vibrationMode)

        // Turn Sound Off -> ALL_OFF (0x00)
        val soundOff = NotificationSoundCodec.withSoundMode(soundOnly, 0)
        val parsedSoundOff = NotificationSoundCodec.parse(soundOff!!)
        assertEquals(0, parsedSoundOff!!.soundMode)
        assertEquals(0, parsedSoundOff.vibrationMode)

        // Turn Sound Custom -> CUSTOM (0x05)
        val soundCustom = NotificationSoundCodec.withSoundMode(soundOnly, 1)
        val parsedCustom = NotificationSoundCodec.parse(soundCustom!!)
        assertEquals(1, parsedCustom!!.soundMode)
        assertEquals(1, parsedCustom.vibrationMode)
    }
}
