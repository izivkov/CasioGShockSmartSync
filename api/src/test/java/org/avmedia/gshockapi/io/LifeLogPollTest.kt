package org.avmedia.gshockapi.io

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.casio.ConnectionSetup
import org.avmedia.gshockapi.casio.WatchLink
import org.avmedia.gshockapi.casio.WatchQueue
import org.avmedia.gshockapi.log.LibraryLog
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The poll answers before ready: a refusal, a watch busy until its link ends, a watch that is never ready. */
class LifeLogPollTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private val savedQueue = WatchLink.queue
    private val savedSink = LibraryLog.sink
    private val savedBusy = H5600HealthIO.busyGiveUpMs
    private val savedReady = H5600HealthIO.readyWaitMs
    private val log = CapturedLog()

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        ConnectionSetup.busy = { false }
        ConnectionSetup.reset()
        ConnectionSetup.onWatchSetupDone()
        LibraryLog.sink = log
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        H5600HealthIO.busyGiveUpMs = savedBusy
        H5600HealthIO.readyWaitMs = savedReady
        ConnectionSetup.busy = { H5600HealthIO.isActive || H5600WorkoutIO.isActive }
        LibraryLog.sink = savedSink
        WatchLink.queue = savedQueue
        ConnectionSetup.reset()
    }

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test fun theSyncStopsOnBatteryLowOrTooCold() {
        for (reason in listOf(1, 2)) {
            val sync = H5600LifeLogSync()
            sync.start()
            assertEquals(emptyList<H5600Write>(), sync.onMessage(H5600Channel.CONVOY, bytes(0, 1, reason)))
            assertEquals(reason, sync.refusedReason)
            assertTrue(!sync.isPolling)
        }
        val busy = H5600LifeLogSync()
        busy.start()
        assertEquals("a busy watch is polled again", 1, busy.onMessage(H5600Channel.CONVOY, bytes(0, 1, 4)).size)
        assertNull(busy.refusedReason)
    }

    @Test fun theReasonOfAPollAnswer() {
        assertEquals(4, H5600LifeLogSync.notReadyReason(bytes(0, 1, 4)))
        assertNull("ready is no reason", H5600LifeLogSync.notReadyReason(bytes(0, 0, 0)))
        assertNull(H5600LifeLogSync.notReadyReason(bytes(5, 1, 4)))
        val answers = NotReadyAnswers()
        assertEquals("LifeLog poll: not ready, answer 00 01 07 (reason 7: in preparation)", answers.line(bytes(0, 1, 7)))
        assertNull("each reason once per read", answers.line(bytes(0, 1, 7)))
    }

    @Test fun batteryLowOrTooColdEndsTheReadAtOnce() =
        runBlocking {
            for ((reason, why) in listOf(1 to "the watch battery is too low", 2 to "the watch is too cold")) {
                log.lines.clear()
                val watch = FakeLifeLogWatch(notReady = listOf(listOf(0, 1, reason)))
                WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
                val started = System.currentTimeMillis()
                val data = withTimeout(30_000) { H5600HealthIO.request(peek = true) }
                val seconds = (System.currentTimeMillis() - started) / 1000.0
                val lines = log.snapshot()
                assertNull(data.h5600)
                assertTrue(lines.toString(), lines.any { it.startsWith("LifeLog read ended: $why") && it.endsWith("(reason $reason)") })
                assertTrue(lines.toString(), lines.any { it.startsWith("LifeLog poll: not ready, answer 00 01 0$reason") })
                assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains(why))
                assertEquals("no further poll", 1, watch.polls.get())
                assertEquals("no data asked", 0, watch.starts.get())
                assertTrue("the refused read took $seconds s", seconds < 5.0)
            }
        }

    @Test fun aWatchBusyWithReasonFourFromTheFirstPollLeavesTheReadForTheNextLink() =
        runBlocking {
            H5600HealthIO.busyGiveUpMs = 300
            val watch = FakeLifeLogWatch(notReady = List(1_000) { listOf(0, 1, 4) })
            WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
            val started = System.currentTimeMillis()
            val data = withTimeout(30_000) { H5600HealthIO.request(peek = true) }
            val seconds = (System.currentTimeMillis() - started) / 1000.0
            assertNull(data.h5600)
            assertEquals(StepCounterData.NEXT_LINK_BUSY, data.atNextLink)
            assertTrue(log.snapshot().toString(), log.snapshot().contains("LifeLog read: the watch is busy (reason 4); read at the next link"))
            assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("next connection"))
            assertTrue("the busy read took $seconds s", seconds < 10.0)
        }

    @Test fun aWatchNeverReadyEndsTheReadWithoutAnotherAttempt() =
        runBlocking {
            H5600HealthIO.readyWaitMs = 1_500
            val watch = FakeLifeLogWatch(silentPolls = true)
            WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
            val data = withTimeout(30_000) { H5600HealthIO.request(peek = true) }
            val lines = log.snapshot()
            assertNull(data.h5600)
            assertEquals(lines.toString(), 1, lines.count { it == "LifeLog read ended: the watch was not ready in 1 s, no further attempt in this read" })
            assertEquals("one attempt: $lines", 1, lines.count { it.startsWith("LifeLog read starts") })
            assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("not ready"))
        }
}
