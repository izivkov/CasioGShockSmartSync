package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.WatchInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [SettingsIOFunctional.applyTo] (upstream 3e55450): only the owned bits of a read 0x13 frame change. */
class SettingsApplyToTest {
    private val info = WatchInfo.infoFor("CASIO DW-H5600")

    // Byte 12: length unit miles (0x01), step reminder (0x02), sound (0x04); bytes 13 to 16 the night window.
    private val read = intArrayOf(0x13, 0x00, 0x30, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x07, 22, 30, 6, 45)

    @Test
    fun a_field_change_keeps_the_bytes_the_model_does_not_own() {
        val out = SettingsIOFunctional.applyTo(read, mapOf("hourlyChime" to true, "buttonTone" to false), info)
        assertEquals(0x03 or 0x20, out[12])
        assertEquals(listOf(22, 30, 6, 45), out.copyOfRange(13, 17).toList())
        assertEquals(0x30, out[2])
    }

    @Test
    fun h5600_button_tone_uses_only_the_sound_and_vibration_byte() {
        val before = read.copyOf().also {
            it[1] = 0x03
            it[12] = 0x03
        }

        val on = SettingsIOFunctional.applyTo(before, mapOf("buttonTone" to true), info)
        assertEquals(0x03, on[1])
        assertEquals(0x07, on[12])

        val off = SettingsIOFunctional.applyTo(before, mapOf("buttonTone" to false), info)
        assertEquals(0x03, off[1])
        assertEquals(0x03, off[12])
    }

    @Test
    fun read_back_checks_changed_bits_not_unrelated_bits() {
        val before = byteArrayOf(0x13, 0x01, 0x04)
        val expected = byteArrayOf(0x13, 0x00, 0x04)
        assertTrue(readBackMatchesChangedBits(before, expected, byteArrayOf(0x13, 0x02, 0x05)))
        assertFalse(readBackMatchesChangedBits(before, expected, byteArrayOf(0x13, 0x03, 0x04)))
    }

    @Test
    fun the_settings_read_back_change_nothing() {
        val decoded = SettingsIOFunctional.decode(read.toHex(), info).getOrThrow()
        val fields = mapOf(
            "timeFormat" to decoded.timeFormat, "buttonTone" to decoded.buttonTone, "keyVibration" to decoded.keyVibration,
            "hourlyChime" to decoded.hourlyChime, "autoLight" to decoded.autoLight, "powerSavingMode" to decoded.powerSavingMode,
            "lightDuration" to decoded.lightDuration, "dateFormat" to decoded.dateFormat, "language" to decoded.language,
        )
        assertEquals(read.toList(), SettingsIOFunctional.applyTo(read, fields, info).toList())
    }
}
