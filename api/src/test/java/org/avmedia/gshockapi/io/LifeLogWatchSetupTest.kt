package org.avmedia.gshockapi.io

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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

/** A LifeLog read waits for the watch's `47 01`; without it the read is left for the next link, and says why. */
class LifeLogWatchSetupTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private val savedQueue = WatchLink.queue
    private val savedSink = LibraryLog.sink
    private val savedWait = ConnectionSetup.watchSetupWaitMs
    private val log = CapturedLog()

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        ConnectionSetup.busy = { false }
        ConnectionSetup.reset()
        LibraryLog.sink = log
        WatchLink.queue = WatchQueue(transport = FakeLifeLogWatch(), readTimeoutMs = 2_000)
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        ConnectionSetup.watchSetupWaitMs = savedWait
        ConnectionSetup.busy = { H5600HealthIO.isActive || H5600WorkoutIO.isActive }
        LibraryLog.sink = savedSink
        WatchLink.queue = savedQueue
        ConnectionSetup.reset()
    }

    @Test fun noFortySevenOneLeavesTheReadForTheNextLink() =
        runBlocking {
            ConnectionSetup.watchSetupWaitMs = 300
            val data = withTimeout(10_000) { H5600HealthIO.request(peek = true) }
            assertNull(data.h5600)
            assertEquals(StepCounterData.NEXT_LINK_NO_SETUP, data.atNextLink)
            assertTrue(log.snapshot().toString(), log.snapshot().contains("LifeLog read left out: no 47 01 in 0 s on this link"))
        }

    @Test fun aLinkThatDropsDuringTheWaitEndsItAtOnce() =
        runBlocking {
            ConnectionSetup.watchSetupWaitMs = 20_000
            val started = System.currentTimeMillis()
            val read = async { H5600HealthIO.request(peek = true) }
            delay(300)
            ConnectionSetup.onLinkLost()
            val data = withTimeout(10_000) { read.await() }
            val ms = System.currentTimeMillis() - started
            assertEquals(StepCounterData.NEXT_LINK_DROPPED, data.atNextLink)
            assertTrue("the wait ended $ms ms after the read started, not after its 20 s", ms < 5_000)
            assertTrue(log.snapshot().toString(), log.snapshot().contains("LifeLog read left out: the link dropped while it waited for 47 01"))
        }

    @Test fun withFortySevenOneTheReadRuns() =
        runBlocking {
            ConnectionSetup.onWatchSetupDone()
            assertEquals(ConnectionSetup.SetupWait.DONE, ConnectionSetup.awaitWatchSetupResult(100))
            ConnectionSetup.reset()
            assertEquals(ConnectionSetup.SetupWait.TIMED_OUT, ConnectionSetup.awaitWatchSetupResult(100))
        }
}
