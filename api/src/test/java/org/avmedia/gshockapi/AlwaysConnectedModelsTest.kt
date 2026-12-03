package org.avmedia.gshockapi

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlwaysConnectedModelsTest {
    @Test
    fun recognizesAlwaysConnectedModelsFromTheDeviceName() {
        assertTrue(WatchInfo.isAlwaysConnected("GBX-H5600"))
        assertTrue(WatchInfo.isAlwaysConnected("CASIO GBX-H5600"))
        assertTrue(WatchInfo.isAlwaysConnected("DW-H5600"))
        assertTrue(WatchInfo.isAlwaysConnected("GM-H5600"))
        assertTrue(WatchInfo.isAlwaysConnected("ECB-30"))
        assertTrue(WatchInfo.isAlwaysConnected("ECB-30D"))
        assertTrue(WatchInfo.isAlwaysConnected("CASIO ECB-30D"))
    }

    @Test
    fun recognizesOnlyExactH5600FamilyNames() {
        assertTrue(WatchInfo.isH5600Family("DW-H5600"))
        assertTrue(WatchInfo.isH5600Family("CASIO DW-H5600"))
        assertTrue(WatchInfo.isH5600Family("DW-GH5600"))
        assertTrue(WatchInfo.isH5600Family("GM-H5600"))
        assertTrue(WatchInfo.isH5600Family("GBX-H5600"))
        assertFalse(WatchInfo.isH5600Family("GBD-H2000"))
        assertFalse(WatchInfo.isH5600Family("OTHER-GBX-H5600"))
    }

    @Test
    fun excludesButtonConnectAndGenericModels() {
        assertFalse(WatchInfo.isAlwaysConnected("GW-B5600"))
        assertFalse(WatchInfo.isAlwaysConnected("GBD-H2000"))
        assertFalse(WatchInfo.isAlwaysConnected("GA-B2100"))
        assertFalse(WatchInfo.isAlwaysConnected("ECB-2000"))
        assertFalse(WatchInfo.isAlwaysConnected("CASIO ECB-2000"))
        assertFalse(WatchInfo.isAlwaysConnected("ECB-2200"))
        assertFalse(WatchInfo.infoFor("GBD-H2000").alwaysConnected)
    }
}
