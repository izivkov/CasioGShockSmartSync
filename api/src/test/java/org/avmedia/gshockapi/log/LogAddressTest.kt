package org.avmedia.gshockapi.log

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Library log lines name an address by its last two bytes only; the advertisement test log is off by default. */
class LogAddressTest {
    @Test fun anAddressIsItsLastTwoBytes() {
        assertEquals("..EE:FF", LogAddress.short("aa:bb:cc:dd:ee:ff"))
        assertEquals("?", LogAddress.short(null as String?))
        assertEquals("?", LogAddress.short(" "))
        assertEquals("..EE:FF, ..00:11", LogAddress.short(listOf("AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:00:11")))
    }

    @Test fun theAdvertisementTestLogIsOffByDefault() {
        assertFalse(org.avmedia.gshockapi.ble.BleTestLog.enabled)
    }

    /** The lines that named a link by its address (emu479): Connection's opened and closed, the manager's callbacks. */
    @Test fun connectionLinesMaskTheAddress() {
        val dir = File("src/main/java/org/avmedia/gshockapi")
        val connection = File(dir, "ble/Connection.kt").readText()
        assertTrue("Connection opened for \${org.avmedia.gshockapi.log.LogAddress.short(address)}" in connection)
        assertFalse("Connection opened for \$address" in connection)
        assertFalse("the other link's address too", "the connection is \$of" in connection)
        val manager = File(dir, "ble/IGShockManager.kt").readText()
        assertFalse(Regex("""Timber\.[iw]\("\${'$'}device[ :]""").containsMatchIn(manager))
        assertFalse("Connection to \${device.address}" in manager)
    }
}
