package org.avmedia.gshockapi.link

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.WatchLink as SingleWatchLink
import org.avmedia.gshockapi.io.LinkIdleShape
import org.avmedia.gshockapi.io.TransferEndLink
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The connection setup's hold of the short interval lasts until the watch's own setup is done (`47 01`), its deadline or
 * the link's end. Field 0.1.487: on a relink whose `0x28` went unanswered (the setup started after its fallback, the late
 * answer came after it), nothing else held the link, so the stretch ended 2 s after the last read and the idle shape was
 * asked while the watch was still setting up. A holder left from the previous link must not end it either.
 */
class SetupHoldUntilWatchDoneTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private val bg = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val frame = "w 04 01 F0 00 F0 00 00 00 DC 05"

    @After fun back() {
        bg.cancel()
        TransferEndLink.shape = { LinkIdleShape.DEFAULT }
    }

    private fun kind(k: Int) = "0x10 17 62 07 38 85 CD 7F %02X 03 0F FF FF FF FF 24 00 00 00".format(k)

    private fun watchSends(link: WatchLink, hex: String) {
        link.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, SingleWatchLink.parseHex(hex))
        link.dispatcher.onReceived(hex.removePrefix("0x"))
    }

    private suspend fun open(key: String, gatt: FakeGatt, holdMs: Long? = null): WatchLink {
        val link = testLinks().open(key, gatt)
        holdMs?.let { link.setupHoldMs = it }
        link.connection.setup.firstConditionWaitMs = 100L
        // As the connection does: the setup starts over when the device connects, before its GATT is ready.
        link.connection.setup.reset()
        check(link.onGattReady().await().ok)
        link.watchInfo.setNameAndModel("CASIO GBX-H5600")
        return link
    }

    private fun idleFrames(gatt: FakeGatt) = gatt.ops.count { it == frame }

    @Test fun aLate0x28AnswerDoesNotEndTheHoldBefore47_01() = runBlocking {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        TestLog.clear()
        val gatt = FakeGatt()
        val link = open("AC:00:00:00:01:01", gatt)
        watchSends(link, kind(14))
        // No 0x28 answer in time: the setup starts after its fallback, then the late answer and a 0x22 come.
        waitUntil("0x28 asked") { "w 28" in gatt.writes() }
        waitUntil("the setup started after its fallback") { TestLog.recentEvents().any { it.endsWith("no 0x28 answer in 100 ms: the connection setup starts") } }
        watchSends(link, "0x28 04 1F 00 00 FA 00 00 00 00")
        waitUntil("the name asked (kind 14 setup)") { "w 23" in gatt.writes() }
        watchSends(link, "0x22 95 FF FF 0F 00 00 00 00 00 00 00")
        // Well past the grace after the last work: the watch's setup still runs, the link stays held, no idle shape.
        delay(LinkSpeedHold.GRACE_MS + 1_500L)
        assertTrue("held until 47 01", link.fast.held)
        assertEquals("no idle shape before 47 01: ${gatt.ops}", 0, idleFrames(gatt))
        assertTrue(TestLog.recentEvents().none { it.contains("idle shape asked after the connection setup") })

        watchSends(link, "0x47 01")
        waitUntil("the stretch ended after 47 01", ms = 5_000) { !link.fast.held }
        // Its frame waits behind the setup's own reads (this fake answers none of them): the ask itself is checked.
        waitUntil("the idle shape asked after 47 01") { TestLog.recentEvents().any { it.contains("idle shape asked after the connection setup") } }
        val lines = TestLog.recentEvents()
        val done = lines.indexOfFirst { it.endsWith("47 01 received: the watch's setup is done") }
        val asked = lines.indexOfFirst { it.contains("idle shape asked after the connection setup") }
        assertTrue(lines.toString(), done in 0 until asked)
    }

    /**
     * The relink ends the last link's stretch (its line is reported) and starts this link's own; work of the last link
     * that goes on is carried into it: one that ends before 47 01 does not end the setup's hold, one still running
     * at 47 01 keeps the link short until it ends.
     */
    @Test fun theRelinkStartsItsOwnStretchAndCarriesWorkStillRunning() = runBlocking {
        val key = "AC:00:00:00:01:02"
        val bursts = java.util.concurrent.CopyOnWriteArrayList<LinkSpeedHold.Burst>()
        val sink = org.avmedia.gshockapi.log.SyncReport.burstSink
        org.avmedia.gshockapi.log.SyncReport.burstSink = { if (it.watch == key) bursts += it }
        try {
            TestLog.clear()
            val link = open(key, FakeGatt())
            val first = link.fast.stretch
            // Two reads of the old link that wait across the drop.
            val readA = CompletableDeferred<Unit>()
            val readB = CompletableDeferred<Unit>()
            val a = bg.launch { link.fast.hold("settings read") { readA.await() } }
            val b = bg.launch { link.fast.hold("settings read") { readB.await() } }
            delay(50)
            link.onGattLost()
            link.connection.setup.reset()
            check(link.onGattReady().await().ok)
            assertTrue("a stretch of its own", link.fast.stretch > first)
            assertEquals(bursts.toString(), listOf(LinkSpeedHold.CONNECTION_SETUP), bursts.map { it.what })
            assertTrue(TestLog.recentEvents().any { it.endsWith("Link: the connection setup of the last link ends with it, at the new link") })
            val own = link.fast.stretch

            readA.complete(Unit)
            a.join()
            delay(LinkSpeedHold.GRACE_MS + 1_000L)
            assertTrue("the new link's setup still holds", link.fast.sameStretch(own))

            link.connection.keepAlive.onSetup("47 01")
            delay(LinkSpeedHold.GRACE_MS + 1_000L)
            assertTrue("the carried read still runs", link.fast.sameStretch(own))
            readB.complete(Unit)
            b.join()
            // The stretch's report comes just after its held flag is cleared: waited for itself, not for "not held".
            waitUntil("the stretch after the carried read reported", ms = 5_000) { bursts.size >= 2 }
            assertTrue(!link.fast.held)
            assertEquals(own, link.fast.stretch)
            assertEquals(bursts.toString(), 2, bursts.size)
        } finally { org.avmedia.gshockapi.log.SyncReport.burstSink = sink }
    }

    /** A second 47 01 lets nothing go twice: work held after the first keeps the link short. */
    @Test fun aSecond47_01EndsNothingMore() = runBlocking {
        val link = open("AC:00:00:00:01:05", FakeGatt())
        link.connection.keepAlive.onSetup("47 01")
        val read = CompletableDeferred<Unit>()
        val r = bg.launch { link.fast.hold("settings read") { read.await() } }
        delay(50)
        link.connection.keepAlive.onSetup("47 01")
        delay(LinkSpeedHold.GRACE_MS + 1_000L)
        assertTrue("the read still holds", link.fast.held)
        read.complete(Unit)
        r.join()
        waitUntil("the stretch ended", ms = 5_000) { !link.fast.held }
    }

    /** The end of an earlier link's setup (a late 47 01 handled under its link number) leaves this link's hold alone. */
    @Test fun anEarlierLinksSetupEndLeavesThisHoldAlone() = runBlocking {
        val link = open("AC:00:00:00:01:06", FakeGatt())
        val earlier = link.connection.setup.linkNumber - 1
        link.connection.setup.onSetupOver(earlier)
        delay(LinkSpeedHold.GRACE_MS + 1_000L)
        assertTrue(link.fast.held)
        link.connection.keepAlive.onSetup("47 01")
        waitUntil("the stretch ended", ms = 5_000) { !link.fast.held }
    }

    /** A link the phone made (kind 0) gets no 47 01: the hold ends when its setup is done, not at the backstop. */
    @Test fun aSetupWithout47_01EndsTheHoldWhenItIsDone() = runBlocking {
        TestLog.clear()
        val gatt = FakeGatt()
        val link = open("AC:00:00:00:01:07", gatt)
        link.connection.setup.timeAtSetup = { false }
        watchSends(link, kind(0))
        waitUntil("0x28 asked") { "w 28" in gatt.writes() }
        watchSends(link, "0x28 04 1F 00 00 FA 00 00 00 00")
        waitUntil("0x11 asked") { "w 11" in gatt.writes() }
        delay(LinkSpeedHold.GRACE_MS + 500L)
        assertTrue("held while the setup runs", link.fast.held)
        watchSends(link, "0x11 01 02 03 04 05 06 07")
        waitUntil("the name asked") { "w 23" in gatt.writes() }
        watchSends(link, "0x23 41 42 43 00")
        waitUntil("the stretch ended after the setup", ms = 5_000) { !link.fast.held }
        assertTrue(link.connection.setup.isEnded())
        assertTrue(TestLog.recentEvents().none { it.contains("connection setup's hold ends") })
    }

    @Test fun theHoldEndsAtItsDeadlineOrWithTheLink() = runBlocking {
        TestLog.clear()
        val a = open("AC:00:00:00:01:03", FakeGatt(), holdMs = 300L)
        waitUntil("ended at the deadline", ms = 5_000) { !a.fast.held }
        assertTrue(TestLog.recentEvents().toString(), TestLog.recentEvents().any { it.contains("its end did not come in 0.3 s") })

        val b = open("AC:00:00:00:01:04", FakeGatt())
        delay(LinkSpeedHold.GRACE_MS + 500L)
        assertTrue(b.fast.held)
        b.onGattLost()
        waitUntil("ended with the link", ms = 5_000) { !b.fast.held }

        val links = testLinks()
        val c = links.open("AC:00:00:00:01:08", FakeGatt())
        check(c.onGattReady().await().ok)
        delay(LinkSpeedHold.GRACE_MS + 500L)
        assertTrue(c.fast.held)
        links.close("AC:00:00:00:01:08")
        waitUntil("ended with the close", ms = 5_000) { !c.fast.held }
    }
}
