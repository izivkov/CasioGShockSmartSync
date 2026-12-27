package org.avmedia.gshockapi

import org.avmedia.gshockapi.protocols.H5600Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The model table itself maps the H5600 platform; the app no longer re-resolves names. */
class WatchInfoModelTableTest {
    @Test fun gbxH5600ResolvesToTheH5600ModelAndProtocol() {
        val (model, protocol) = WatchInfo.resolvedFor("CASIO GBX-H5600")
        assertEquals(WatchInfo.WatchModel.DW_H5600, model)
        assertTrue(protocol is H5600Protocol)
    }

    @Test fun gbxH5600IsAlwaysConnected() {
        assertTrue(WatchInfo.isAlwaysConnected("GBX-H5600"))
    }

    @Test fun gbdH2000SharesTheH5600TableButIsNotAlwaysConnected() {
        assertEquals(WatchInfo.WatchModel.DW_H5600, WatchInfo.resolvedFor("CASIO GBD-H2000").first)
        assertFalse(WatchInfo.isAlwaysConnected("CASIO GBD-H2000"))
        assertFalse(WatchInfo.infoFor("CASIO GBD-H2000").alwaysConnected)
        assertFalse(WatchInfo.buildState("CASIO GBD-H2000").info.alwaysConnected)
        assertTrue(WatchInfo.buildState("CASIO DW-H5600").info.alwaysConnected)
    }

    @Test fun ecb30dIsAnEcb() {
        assertEquals(WatchInfo.WatchModel.ECB, WatchInfo.resolvedFor("CASIO ECB-30D").first)
    }
}
