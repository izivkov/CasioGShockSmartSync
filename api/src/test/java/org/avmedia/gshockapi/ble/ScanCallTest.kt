package org.avmedia.gshockapi.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pairing scan's start and stop ([scanCall]): Bluetooth switched off meanwhile no longer crashes the app. */
class ScanCallTest {
    @Test fun bluetoothSwitchedOffIsCaught() {
        assertFalse(scanCall("stop") { throw IllegalStateException("BT Adapter is not turned ON") })
    }

    @Test fun aMissingPermissionIsCaught() {
        assertFalse(scanCall("start") { throw SecurityException("no BLUETOOTH_SCAN") })
    }

    @Test fun aCallThatWorksSaysSo() {
        var ran = false
        assertTrue(scanCall("start") { ran = true })
        assertTrue(ran)
    }
}
