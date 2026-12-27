package org.avmedia.gshockapi.link

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.io.LinkIdleShape
import org.avmedia.gshockapi.io.TransferEndLink
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The end of a held stretch (connection setup, settings read): the set idle shape once on convoy, nothing by default. */
class IdleShapeAfterStretchTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private val frame = "w 04 01 F0 00 F0 00 00 00 DC 05"

    @After fun back() {
        TransferEndLink.shape = { LinkIdleShape.DEFAULT }
    }

    /** A [FakeGatt] whose interval and latency the test sets (null: not reported). */
    private class IntervalGatt(val fake: FakeGatt = FakeGatt()) : LinkGatt by fake {
        @Volatile var ms: Double? = null
        @Volatile var latency: Int? = null
        override fun connectionIntervalMs(): Double? = ms
        override fun connectionLatency(): Int? = latency
    }

    private val gatts = HashMap<WatchLink, IntervalGatt>()

    private suspend fun link(name: String, key: String): Pair<WatchLink, FakeGatt> {
        val gatt = IntervalGatt()
        val link = testLinks().open(key, gatt)
        check(link.onGattReady().await().ok)
        // The watch's own setup is done: the connection setup's hold ends with it.
        link.connection.keepAlive.onSetup("47 01")
        link.watchInfo.setNameAndModel(name)
        gatts[link] = gatt
        return link to gatt.fake
    }

    private suspend fun stretchEnds(link: WatchLink) {
        waitUntil("the stretch ended", ms = 5_000) { !link.fast.held }
        delay(200)
    }

    private fun idleFrames(gatt: FakeGatt) = gatt.ops.count { it.startsWith("w 04 01") }

    /**
     * The stretch's end (its report, then its ask and the frame) comes just after its held flag is cleared: a frame
     * expected is waited for itself, then counted exactly.
     */
    private suspend fun setFrames(gatt: FakeGatt, n: Int, what: String) {
        waitUntil("$what: $n set frames", ms = 5_000) { gatt.ops.count { it == frame } >= n }
        assertEquals("$what: ${gatt.ops}", n, gatt.ops.count { it == frame })
    }

    /** A log line the stretch's end writes, waited for. */
    private suspend fun logged(line: String) = waitUntil(line, ms = 5_000) { TestLog.recentEvents().any { it.endsWith(line) } }

    @Test fun theDefaultSendsNothingAtTheEndOfAStretch() = runBlocking {
        TestLog.clear()
        val (link, gatt) = link("CASIO GBX-H5600", "AC:00:00:00:00:01")
        stretchEnds(link)
        link.fast.hold("settings read") { }
        stretchEnds(link)
        assertEquals(gatt.ops.toString(), 0, idleFrames(gatt))
        assertTrue(TestLog.recentEvents().none { it.contains("idle shape asked") })
    }

    @Test fun aSetShapeGoesOutOnceAtTheEndOfEachStretch() = runBlocking {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        TestLog.clear()
        val (link, gatt) = link("CASIO GBX-H5600", "AC:00:00:00:00:02")
        stretchEnds(link)
        setFrames(gatt, 1, "after the connection setup")
        link.fast.hold("settings read") { }
        stretchEnds(link)
        setFrames(gatt, 2, "after the settings read")
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { it.endsWith("Link: idle shape asked after the connection setup: 300 ms, latency 0, timeout 15 s (set)") })
        assertTrue(lines.toString(), lines.any { it.endsWith("Link: idle shape asked after the settings read: 300 ms, latency 0, timeout 15 s (set)") })
    }

    @Test fun aLifeLogReadStretchAsksOnlyWhenTheReadEndedWithEnd() = runBlocking {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        TestLog.clear()
        val (link, gatt) = link("CASIO GBX-H5600", "AC:00:00:00:00:03")
        stretchEnds(link)
        setFrames(gatt, 1, "after the connection setup")
        val before = idleFrames(gatt)
        link.transfers.lifeLog.lastReadDone = false
        link.fast.hold("settings read") { link.fast.hold(LinkSpeedHold.LIFELOG_READ) { } }
        stretchEnds(link)
        logged("Link: idle shape not asked after the settings read: its LifeLog read did not end with END")
        assertEquals(gatt.ops.toString(), before, idleFrames(gatt))
        link.transfers.lifeLog.lastReadDone = true
        link.fast.hold(LinkSpeedHold.LIFELOG_READ) { }
        stretchEnds(link)
        setFrames(gatt, before + 1, "after the LifeLog read")
    }

    @Test fun anAskMadeBeforeTheStretchsLastWorkDoesNotStopTheAskAtItsEnd() = runBlocking {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        val (link, gatt) = link("CASIO GBX-H5600", "AC:00:00:00:00:07")
        stretchEnds(link)
        setFrames(gatt, 1, "after the connection setup")
        val before = gatt.ops.count { it == frame }
        // A workout transfer's end asked inside the stretch, more work after it: the stretch's end asks again.
        link.fast.hold("settings read") {
            link.idle.asked("workout transfer", LinkIdleShape.DEFAULT, "set", System.currentTimeMillis())
            delay(20)
        }
        stretchEnds(link)
        setFrames(gatt, before + 1, "after the settings read")
    }

    @Test fun aWatchWithoutTheLifeLogGetsNoFrame() = runBlocking {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        val (link, gatt) = link("CASIO GW-B5600", "AC:00:00:00:00:04")
        stretchEnds(link)
        link.fast.hold("settings read") { }
        stretchEnds(link)
        assertEquals(gatt.ops.toString(), 0, idleFrames(gatt))
    }

    @Test fun theStretchEndAsksWhileTheLinkIsStillShortAndTheIdleReportOnlyOncePerLink() = runBlocking {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        TestLog.clear()
        val (link, gatt) = link("CASIO GBX-H5600", "AC:00:00:00:00:05")
        gatts[link]!!.ms = 15.0
        gatts[link]!!.latency = 1
        stretchEnds(link)
        link.fast.hold("settings read") { }
        stretchEnds(link)
        setFrames(gatt, 2, "asked while short")
        assertTrue(TestLog.recentEvents().toString(), TestLog.recentEvents().any { it.endsWith("Link: idle shape asked after the settings read (link 15 ms, latency 1): 300 ms, latency 0, timeout 15 s (set)") })

        // The fallback: the watch's own idle interval asks once on this link.
        link.idleReaskMs = 0
        gatts[link]!!.ms = 390.0
        link.onIntervalReport(390.0, 4)
        waitUntil("the fallback went out") { gatt.ops.count { it == frame } == 3 }
        assertTrue(TestLog.recentEvents().any { it.endsWith("Link: idle shape asked after the watch's idle report (390 ms, latency 4): 300 ms, latency 0, timeout 15 s (set)") })
        link.onIntervalReport(300.0, 0)
        link.onIntervalReport(390.0, 4)
        delay(200)
        assertEquals("once per link: ${gatt.ops}", 3, gatt.ops.count { it == frame })
        // A new link: once again.
        link.idle.ended()
        link.onIntervalReport(390.0, 4)
        waitUntil("asked on the next link") { gatt.ops.count { it == frame } == 4 }
    }

    @Test fun anIdleReportAsksNothingWithTheDefaultWhileShortOrDuringWork() = runBlocking {
        val (link, gatt) = link("CASIO GBX-H5600", "AC:00:00:00:00:06")
        stretchEnds(link)
        link.idleReaskMs = 0
        link.onIntervalReport(390.0, 4)
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        link.onIntervalReport(15.0, 1)
        link.onIntervalReport(30.0, 0)
        link.fast.hold("settings read") { link.onIntervalReport(390.0, 4) }
        delay(200)
        assertEquals(gatt.ops.toString(), 0, idleFrames(gatt))
    }

    @Test fun aStretchWhoseLinkEndedInItsGraceAsksNothingAndTheNextLinksReportAnswersNothing() = runBlocking {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        val (link, gatt) = link("CASIO GBX-H5600", "AC:00:00:00:00:08")
        stretchEnds(link)
        setFrames(gatt, 1, "after the connection setup")
        val before = gatt.ops.count { it == frame }
        TestLog.clear()
        // The link drops right after the read, inside the stretch's grace.
        link.fast.hold("settings read") { }
        link.onGattLost()
        link.idle.ended()
        stretchEnds(link)
        logged("Link: idle shape not asked after the settings read: the link ended")
        assertEquals(gatt.ops.toString(), before, gatt.ops.count { it == frame })
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.none { it.contains("idle shape asked") })
        // The next link's first report is no answer to an ask of the last link.
        assertEquals(null, link.idle.reported(System.currentTimeMillis(), 390.0, 4, 500))
    }
}
