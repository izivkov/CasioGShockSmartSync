package org.avmedia.gshockapi.io

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class SettingsIOHourlyChimeTest {
    @Test
    fun updatingOnlyHourlyChimePreservesOtherBasicSettings() {
        val original = IntArray(17) { it }.also { it[12] = 0x0F }

        val updated = SettingsIOFunctional.applyTo(original, mapOf("hourlyChime" to true))

        val expected = original.copyOf().also { it[12] = 0x2F }
        assertArrayEquals(expected, updated)
    }
}
