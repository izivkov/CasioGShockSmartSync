package org.avmedia.gshockapi.io

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A watch in a measurement or exercise screen (0x28 b8 bit 04): no settings read but 0x28, and a LifeLog read ends
 * before START; work the person asked for goes through.
 */
class WatchQuietTest {
    private fun frame(b8: Int) = byteArrayOf(0x28, 0x05, 0x20, 0, 0, 0xFA.toByte(), 0, 0, b8.toByte(), 0)

    @After fun tearDown() {
        WatchQuiet.busy = { false }
        WatchQuiet.verdict = { _, f, _ -> WatchCondition.noChange(f) == true }
    }

    @Test fun onlyTheConditionIsReadWhileBusy() {
        WatchQuiet.busy = { it == "AA:01" }
        assertTrue(WatchQuiet.holds("AA:01", 0x51, null))
        assertFalse("its 0x28 says when it ends", WatchQuiet.holds("AA:01", 0x28, null))
        assertFalse("another watch", WatchQuiet.holds("BB:02", 0x51, null))
        assertFalse("the person's tap", WatchQuiet.holds("AA:01", 0x51, WatchQuiet.Through("the person's tap")))
    }

    @Test fun aLifeLogReadEndsBeforeStartWhileTheBitIsSet() {
        assertTrue(H5600LifeLogReader.measuring("AA:01", frame(0x04), through = false))
        assertTrue(H5600LifeLogReader.measuring("AA:01", frame(0x05), through = false))
        assertFalse(H5600LifeLogReader.measuring("AA:01", frame(0x00), through = false))
        assertFalse("no 0x28 read: the read goes on", H5600LifeLogReader.measuring("AA:01", null, through = false))
        assertFalse(H5600LifeLogReader.measuring("AA:01", frame(0x04), through = true))
    }

    /** The app's verdict decides, its safety net included: a bit it let go does not end the read. */
    @Test fun theAppsVerdictDecidesNotTheRawBit() {
        val asked = mutableListOf<String>()
        WatchQuiet.verdict = { address, _, _ -> asked += address; false }
        assertFalse(H5600LifeLogReader.measuring("AA:01", frame(0x04), through = false))
        assertTrue(asked == listOf("AA:01"))
        val times = mutableListOf<Long>()
        WatchQuiet.verdict = { _, _, at -> times += at; false }
        H5600LifeLogReader.measuring("AA:01", frame(0x00), through = false, at = 12_345L)
        assertTrue("the time the 0x28 came goes with it", times == listOf(12_345L))
        WatchQuiet.verdict = { _, _, _ -> error("broken hook") }
        assertFalse("a failing hook is not busy", H5600LifeLogReader.measuring("AA:01", frame(0x04), through = false))
    }
}
