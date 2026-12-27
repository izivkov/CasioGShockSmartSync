package org.avmedia.gshockapi.link

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * emu477: page reads that came in the grace after the connection setup's own hold joined its stretch, so the setup's
 * line counted them ("connection setup: 4 reads ... in 22.9 s"). The setup's line counts only its own part now.
 */
class SetupStretchTest {
    init { TestLog.install() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() = scope.cancel()

    private class Gatt : LinkGatt {
        val asks = CopyOnWriteArrayList<Boolean>()
        override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean = true
        override fun requestConnectionSpeed(fast: Boolean): Boolean { asks += fast; return true }
        override fun connectionIntervalMs(): Double = 15.0
    }

    @Test fun pageReadsAfterTheSetupHaveTheirOwnLine() = runBlocking {
        val gatt = Gatt()
        val bursts = CopyOnWriteArrayList<LinkSpeedHold.Burst>()
        val sink = org.avmedia.gshockapi.log.SyncReport.burstSink
        // Only this test's own hold (no watch name): a link of another test may end its stretch meanwhile.
        org.avmedia.gshockapi.log.SyncReport.burstSink = { if (it.watch.isEmpty()) bursts += it }
        try {
            val hold = LinkSpeedHold({ gatt }, scope, graceMs = 200, log = {})
            hold.acquire(LinkSpeedHold.CONNECTION_SETUP)
            hold.onWrite(); hold.onWrite()
            hold.release()
            delay(50)
            // A page read in the setup's grace: a stretch of its own, the link still short (nothing asked again).
            val n = hold.stretch
            hold.acquire("settings read")
            assertTrue("the same stretch", hold.sameStretch(n))
            hold.onRead(); hold.onRead(); hold.onRead()
            hold.release()
            delay(500)
            assertEquals(bursts.toString(), listOf(LinkSpeedHold.CONNECTION_SETUP, "settings read"), bursts.map { it.what })
            val setup = bursts[0]
            assertEquals(0, setup.reads)
            assertEquals(2, setup.writes)
            assertTrue("only the setup's own time: ${setup.durationMs}", setup.durationMs < 50)
            assertEquals(3, bursts[1].reads)
            assertEquals(listOf(true), gatt.asks.toList())
            // Logging only: the stretch stayed one (a setup-time answer is still good for the page read), its end the whole.
            assertEquals(1L, hold.stretch)
            assertEquals(5, hold.last!!.reads + hold.last!!.writes)
            assertEquals(LinkSpeedHold.CONNECTION_SETUP, hold.last!!.what)
        } finally { org.avmedia.gshockapi.log.SyncReport.burstSink = sink }
    }

    @Test fun aReadDuringTheSetupStillCountsInIt() = runBlocking {
        val bursts = CopyOnWriteArrayList<LinkSpeedHold.Burst>()
        val sink = org.avmedia.gshockapi.log.SyncReport.burstSink
        // Only this test's own hold (no watch name): a link of another test may end its stretch meanwhile.
        org.avmedia.gshockapi.log.SyncReport.burstSink = { if (it.watch.isEmpty()) bursts += it }
        try {
            val hold = LinkSpeedHold({ Gatt() }, scope, graceMs = 100, log = {})
            hold.acquire(LinkSpeedHold.CONNECTION_SETUP)
            hold.acquire("settings read")
            hold.onRead()
            hold.release()
            hold.release()
            delay(400)
            assertEquals(1, bursts.size)
            assertEquals(1, bursts[0].reads)
        } finally { org.avmedia.gshockapi.log.SyncReport.burstSink = sink }
    }
}
