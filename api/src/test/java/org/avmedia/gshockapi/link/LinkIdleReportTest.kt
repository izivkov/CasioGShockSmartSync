package org.avmedia.gshockapi.link

import org.avmedia.gshockapi.io.LinkIdleShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The idle shape experiment of one link: the report after an ask, and the summary when the link ends. */
class LinkIdleReportTest {
    private val set = LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0)

    @Test fun theFirstReportAfterAnAskIsTold() {
        val r = LinkIdleReport()
        assertNull(r.reported(1_000, 15.0, 0, 500))
        r.asked("LifeLog read", set, "set", 10_000)
        assertEquals(
            "Link: the watch's next report after the idle shape ask (LifeLog read, 2.5 s later): 300 ms, latency 0, timeout 15 s",
            r.reported(12_500, 300.0, 0, 1500),
        )
        assertNull("only the first report", r.reported(13_000, 15.0, 0, 500))
    }

    @Test fun aReportLongAfterTheAskIsNotTiedToIt() {
        val r = LinkIdleReport(giveUpMs = 60_000)
        r.asked("settings read", set, "set", 0)
        assertNull(r.reported(61_000, 300.0, 0, 1500))
    }

    @Test fun askedSince() {
        val r = LinkIdleReport()
        r.asked("workout transfer", LinkIdleShape.DEFAULT, "default", 5_000)
        assertTrue(r.askedSince(5_000))
        assertFalse(r.askedSince(5_001))
    }

    @Test fun theSummaryHasTheSwitchesAndTheAsksThenStartsAgain() {
        val r = LinkIdleReport()
        assertNull("nothing happened", r.ended())
        r.switched(LinkSwitchTimer.Switch(12_900, 390.0, 4))
        r.asked("LifeLog read", set, "set", 20_000)
        r.reported(21_000, 300.0, 0, 1500)
        r.switched(LinkSwitchTimer.Switch(5_200, 300.0, 0))
        r.asked("settings read", set, "set", 40_000)
        assertEquals(
            "Link summary: 2 switches to the short interval (12.9 s from 390 ms latency 4, 5.2 s from 300 ms latency 0); " +
                "idle shape asked 2 times: after the LifeLog read 300 ms, latency 0, timeout 15 s (set), reported 300 ms, latency 0, timeout 15 s; " +
                "after the settings read 300 ms, latency 0, timeout 15 s (set), reported nothing",
            r.ended(),
        )
        assertNull(r.ended())
    }

    @Test fun theSwitchTimerKeepsItsLastSwitch() {
        val t = LinkSwitchTimer()
        t.asked(1_000, 390.0, 4)
        t.reported(13_900, 15.0)
        assertEquals(LinkSwitchTimer.Switch(12_900, 390.0, 4), t.last)
    }
}
