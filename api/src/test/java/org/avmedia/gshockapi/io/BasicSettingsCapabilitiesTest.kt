package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.WatchInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class BasicSettingsCapabilitiesTest {
    private var originalName = ""

    @Before
    fun rememberWatch() {
        originalName = WatchInfo.name
    }

    @After
    fun restoreWatch() {
        WatchInfo.setModelForTest(originalName)
    }

    @Test
    fun h5600DoesNotWriteUnsupportedPowerSavingOrDoNotDisturbBits() {
        WatchInfo.setModelForTest("CASIO DW-H5600")
        val before = IntArray(17).also { it[0] = 0x13; it[1] = 0x01 }

        val after =
            SettingsIOFunctional.applyTo(
                before,
                mapOf("powerSavingMode" to false, "DnD" to false),
            )

        assertEquals(0x01, after[1])
    }

    @Test
    fun ecbStillWritesItsSupportedDoNotDisturbBit() {
        WatchInfo.setModelForTest("CASIO ECB-30")
        val before = IntArray(17).also { it[0] = 0x13; it[1] = 0x01 }

        val after =
            SettingsIOFunctional.applyTo(
                before,
                mapOf("powerSavingMode" to false, "DnD" to false),
            )

        assertEquals(0x41, after[1])
    }
}
