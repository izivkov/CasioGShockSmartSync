package org.avmedia.gshockapi.io

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.casio.ConnectionSetup
import org.avmedia.gshockapi.casio.WatchLink
import org.avmedia.gshockapi.casio.WatchQueue
import org.avmedia.gshockapi.log.LibraryLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** A LifeLog stream that stops: the attempt ends after the stall limit, not after the attempt's 180 s. */
class LifeLogStallTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private val savedQueue = WatchLink.queue
    private val savedSink = LibraryLog.sink
    private val savedStall = H5600HealthIO.stallMs
    private val savedAfterBlock = H5600HealthIO.stallAfterBlockMs
    private val log = CapturedLog()

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        ConnectionSetup.busy = { false }
        ConnectionSetup.reset()
        ConnectionSetup.onWatchSetupDone()
        H5600HealthIO.stallMs = 500
        H5600HealthIO.stallAfterBlockMs = 500
        LibraryLog.sink = log
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        H5600HealthIO.stallMs = savedStall
        H5600HealthIO.stallAfterBlockMs = savedAfterBlock
        ConnectionSetup.busy = { H5600HealthIO.isActive || H5600WorkoutIO.isActive }
        LibraryLog.sink = savedSink
        WatchLink.queue = savedQueue
        ConnectionSetup.reset()
    }

    @Test fun theDefaultLimitsAreWellAboveTheWatchsOwnPauses() {
        assertEquals(20_000L, savedStall)
        assertEquals("shorter once a block was confirmed", 10_000L, savedAfterBlock)
    }

    @Test fun theStallLine() {
        assertEquals(
            "LifeLog stall: no frame from the watch for 10.2 s (limit 10 s); 3 blocks confirmed, 1 announced not confirmed",
            H5600HealthIO.stallLine(10_200, 10_000, 3, 1),
        )
    }

    @Test fun aStreamThatStopsAfterAConfirmedBlockKeepsThatBlockAndEndsTheRead() =
        runBlocking {
            val watch = FakeLifeLogWatch(confirmHeader = true)
            WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
            val started = System.currentTimeMillis()
            val data = withTimeout(30_000) { H5600HealthIO.request(peek = true) }
            val seconds = (System.currentTimeMillis() - started) / 1000.0
            val lines = log.snapshot()
            assertNotNull("the confirmed header is decoded: $lines", data.h5600)
            assertEquals(1234, data.currentDaySteps)
            assertTrue("the read says it stopped early", data.stoppedEarly)
            assertTrue(lines.toString(), lines.any { it.startsWith("LifeLog stall: ") && it.endsWith("1 blocks confirmed, 1 announced not confirmed") })
            assertTrue(lines.toString(), lines.contains("LifeLog read stopped early: steps 1234 from 1 confirmed blocks, the rest stays on the watch"))
            // The sections the watch announced before it stopped: the open one is named.
            assertTrue(lines.toString(), lines.contains("LifeLog announced: 00/20 50/64; not confirmed: 50; stalled"))
            assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("stopped answering"))
            assertEquals("what was confirmed is not asked for again", 1, watch.starts.get())
            assertTrue("the read took $seconds s", seconds < 10.0)
        }

    @Test fun aStreamThatStopsBeforeAnyConfirmIsTriedAgainAndEndsWithoutData() =
        runBlocking {
            val watch = FakeLifeLogWatch(confirmHeader = false)
            WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
            val started = System.currentTimeMillis()
            val data = withTimeout(40_000) { H5600HealthIO.request(peek = true) }
            val seconds = (System.currentTimeMillis() - started) / 1000.0
            val lines = log.snapshot()
            assertNull(data.h5600)
            assertEquals("three attempts: $lines", 3, lines.count { it == "LifeLog attempt ended: no frame from the watch for 0 s (0 blocks confirmed before)" })
            assertEquals("each attempt names what was announced: $lines", 3, lines.count { it == "LifeLog announced: 00/20; not confirmed: 00; stalled" })
            assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("could not be read"))
            assertTrue("three stalled attempts took $seconds s", seconds < 30.0)
        }

    @Test fun aStreamThatEndsIsReadWhole() =
        runBlocking {
            val watch = FakeLifeLogWatch(confirmHeader = true, stopAfterHeader = false)
            WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
            val data = withTimeout(30_000) { H5600HealthIO.request(peek = true) }
            assertEquals(log.snapshot().toString(), 1234, data.currentDaySteps)
            assertTrue("a read that reached END did not stop early", !data.stoppedEarly)
            assertNull(H5600HealthIO.lastError)
        }
}
