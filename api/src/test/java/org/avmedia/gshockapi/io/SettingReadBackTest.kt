package org.avmedia.gshockapi.io

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingReadBackTest {
    @Test
    fun vibrationMustMatchButUnrelatedBitsInItsByteMayDiffer() {
        val settings = mapOf("keyVibration" to true)
        val matching = IntArray(17).also { it[0] = 0x13; it[12] = 0x0B }
        val wrongVibration = matching.copyOf().also { it[12] = 0x03 }

        assertTrue(SettingsIOFunctional.matchesFields(matching, settings))
        assertFalse(SettingsIOFunctional.matchesFields(wrongVibration, settings))
    }
}
