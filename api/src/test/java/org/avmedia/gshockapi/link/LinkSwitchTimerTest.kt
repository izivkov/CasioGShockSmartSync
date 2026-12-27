package org.avmedia.gshockapi.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The switch time: from the first short ask on the long link to the first short report. */
class LinkSwitchTimerTest {
    @Test fun fromTheFirstAskToTheShortReport() {
        val t = LinkSwitchTimer()
        t.asked(1_000, 390.0, 4)
        t.asked(1_004, 390.0, 4) // the transfer's own ask: the wait runs on from the first
        assertNull(t.reported(5_000, 390.0))
        assertEquals("Link: switch to the short interval took 11.7 s (idle was 390 ms, latency 4)", t.reported(12_700, 15.0))
        assertNull("one line per switch", t.reported(12_920, 30.0))
    }

    @Test fun anAskOnAShortLinkOrBeforeAReportStartsNothing() {
        val t = LinkSwitchTimer()
        t.asked(0, 30.0, 0)
        assertNull(t.reported(200, 15.0))
        t.asked(0, null, null)
        assertNull(t.reported(200, 15.0))
    }

    @Test fun aWaitPastTheLimitOrADropEndsWithoutALine() {
        val t = LinkSwitchTimer(giveUpMs = 60_000)
        t.asked(0, 390.0, 4)
        assertNull(t.reported(61_000, 15.0))
        t.asked(100_000, 390.0, 4)
        t.reset()
        assertNull(t.reported(101_000, 15.0))
        t.asked(200_000, 120.0, 7)
        assertEquals("Link: switch to the short interval took 6.1 s (idle was 120 ms, latency 7)", t.reported(206_080, 15.0))
    }
}
