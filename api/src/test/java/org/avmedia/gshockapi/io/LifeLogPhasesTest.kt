package org.avmedia.gshockapi.io

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one line that says where a LifeLog attempt's time went. */
class LifeLogPhasesTest {
    /** The read of the field log (21:55:33, 30.6 s): the times of its frames, taken from a read logged frame by frame. */
    @Test fun aWholeReadNamesEveryPhaseWithItsCounts() {
        val p = LifeLogPhases(askedMs = 0, startedMs = 0)
        p.setupDone(1_700)
        repeat(6) { p.pollSent() }
        p.ready(7_500)
        p.dataStarts(12_200)
        repeat(4) { p.packet() }
        repeat(4) { p.blockConfirmed() }
        p.ended(30_500)
        assertEquals(
            "LifeLog phases (done): setup 1.7 s, ready 5.8 s (6 polls), handshake 4.7 s, data 18.3 s (4 packets, 4 blocks), end 0.1 s; link 390 ms to 30 ms",
            p.line(30_600, "done", linkBefore = 390.0, linkAfter = 30.0, locale = Locale.US),
        )
    }

    @Test fun theWaitForTheLinkIsNamedWhenThereWasOne() {
        val p = LifeLogPhases(askedMs = 1_000, startedMs = 4_000)
        p.setupDone(4_100)
        p.pollSent()
        p.ready(6_300)
        p.dataStarts(6_600)
        p.packet()
        p.blockConfirmed()
        p.ended(8_900)
        assertEquals(
            "LifeLog phases (done): wait 3.0 s, setup 0.1 s, ready 2.2 s (1 poll), handshake 0.3 s, data 2.3 s (1 packet, 1 block), end 0.1 s",
            p.line(9_000, "done", locale = Locale.US),
        )
    }

    /** An attempt that ended early shows how far it came: the open phase runs to the attempt's end, later ones are left out. */
    @Test fun anAttemptThatEndedEarlyStopsAtItsOpenPhase() {
        val notReady = LifeLogPhases(askedMs = 0, startedMs = 0)
        notReady.setupDone(1_500)
        repeat(40) { notReady.pollSent() }
        assertEquals(
            "LifeLog phases (not ready): setup 1.5 s, ready 60.0 s (40 polls); link 390 ms to unknown",
            notReady.line(61_500, "not ready", linkBefore = 390.0, locale = Locale.US),
        )

        val stalled = LifeLogPhases(askedMs = 0, startedMs = 0)
        stalled.setupDone(1_000)
        stalled.pollSent()
        stalled.ready(3_000)
        stalled.dataStarts(4_000)
        stalled.packet()
        assertEquals(
            "LifeLog phases (stalled): setup 1.0 s, ready 2.0 s (1 poll), handshake 1.0 s, data 21.0 s (1 packet, 0 blocks)",
            stalled.line(25_000, "stalled", locale = Locale.US),
        )

        val lostInSetup = LifeLogPhases(askedMs = 0, startedMs = 0)
        assertEquals("LifeLog phases (link lost): setup 0.4 s", lostInSetup.line(400, "link lost", locale = Locale.US))
    }

    /** A mark that comes twice (a late second ready) keeps the first time. */
    @Test fun aMarkCountsOnce() {
        val p = LifeLogPhases(askedMs = 0, startedMs = 0)
        p.setupDone(1_000)
        p.setupDone(5_000)
        p.ready(2_000)
        p.ready(9_000)
        assertEquals("LifeLog phases (ended): setup 1.0 s, ready 1.0 s (0 polls), handshake 8.0 s", p.line(10_000, "ended", locale = Locale.US))
    }

    /** The read of the field log of 0.1.206 (23:01:09): what the 13.5 s wait was, and the phone's share of the data time. */
    @Test fun theWaitNamesTheJobsFirstAndTheDataThePhonesShare() {
        val p = LifeLogPhases(askedMs = 0, startedMs = 13_500, jobsFirst = 14, quietMs = 1_000)
        p.setupDone(13_900)
        repeat(5) { p.pollSent() }
        p.ready(18_200)
        p.answered(40) // before the data phase: not counted
        p.dataStarts(18_400)
        repeat(7) { p.packet(); p.blockConfirmed() }
        repeat(21) { p.answered(30) }
        p.ended(27_300)
        p.answered(60) // the END echo: not counted
        assertEquals(
            "LifeLog phases (done): wait 13.5 s (14 jobs first, 1.0 s quiet), setup 0.4 s, ready 4.3 s (5 polls), handshake 0.2 s, " +
                "data 8.9 s (7 packets, 7 blocks, phone 0.6 s), end 0.1 s; link 15 ms to 30 ms",
            p.line(27_400, "done", linkBefore = 15.0, linkAfter = 30.0, locale = Locale.US),
        )
    }

    @Test fun theLinkPartNamesTheLatencyWhenThePhoneReportedIt() {
        val p = LifeLogPhases(askedMs = 0, startedMs = 0)
        val line = p.line(1_000, "done", 390.0, 30.0, java.util.Locale.ROOT, latencyBefore = 4, latencyAfter = 0)
        assertTrue(line, line.endsWith("; link 390 ms latency 4 to 30 ms latency 0"))
    }

    /** The line is for the App log, which is English: a Dutch phone still writes "7.6 s", not "7,6 s". */
    @Test fun theLineUsesUsNumbersWhateverThePhonesLanguage() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        try {
            assertEquals("LifeLog phases (link lost): setup 7.6 s", LifeLogPhases(askedMs = 0, startedMs = 0).line(7_600, "link lost"))
        } finally {
            Locale.setDefault(before)
        }
    }
}
