package org.avmedia.gshockapi.ble

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceNameTest {
    @Test
    fun missingOrBlankBluetoothNameUsesFallbackWithoutBlockingConnection() {
        assertEquals("CASIO", resolveDeviceName(null))
        assertEquals("CASIO", resolveDeviceName(""))
        assertEquals("CASIO", resolveDeviceName("  "))
    }

    @Test
    fun availableBluetoothNameIsPreserved() {
        assertEquals("GBX-100", resolveDeviceName("GBX-100"))
    }
}
