package org.avmedia.gshockapi

import org.junit.Assert.assertTrue
import org.junit.Test

class WatchInfoModelResolutionTest {
    @Test
    fun abl100BluetoothNamesEnableStepCounter() {
        listOf("CASIO ABL-100", "CASIO ABL-100WE").forEach { name ->
            assertTrue(name, WatchInfo.infoFor(name).hasStepCounter)
        }
    }
}
