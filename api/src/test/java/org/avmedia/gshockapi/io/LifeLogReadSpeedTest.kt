package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.casio.singleSetup
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.ConnectionSetup
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WatchLink
import org.avmedia.gshockapi.casio.WatchQueue
import org.avmedia.gshockapi.casio.WatchTransport
import org.avmedia.gshockapi.link.LinkGatt
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A watch on the slow always-connected link, with the timings of a real watch: every write takes one connection event
 * (0.39 s, two with response), every answer comes one event later (a read costs 0.78 s, a read plus echo 1.56 s). After START
 * it answers three polls busy (`00 01`), is silent while it prepares and answers ready 10 s after the first START (log e
 * 14:38:59 to 14:39:10). No new data: the transfer is the parameter exchange and END.
 */
private class SlowLinkWatch(private val prepMs: Long = 10_000L, private val busyReason4: Boolean = false) : WatchTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val reads = CopyOnWriteArrayList<Int>()
    @Volatile private var firstStart = 0L
    @Volatile private var busyAnswers = 0
    @Volatile private var sixSeen = 0

    /** One connection event now; a test shortens it when the phone asked for the short interval. */
    @Volatile var eventMs = EVENT_MS

    private fun later(block: () -> Unit) {
        scope.launch {
            delay(eventMs)
            block()
        }
    }

    /** The link changes to [ms] per event after [afterMs] (a connection update takes a few events of the old interval). */
    fun changeEvent(ms: Long, afterMs: Long) {
        scope.launch {
            delay(afterMs)
            eventMs = ms
        }
    }

    private fun status(bytes: ByteArray) {
        val hex = bytes.joinToString(" ") { "%02X".format(it) }
        WatchLink.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, hex)
        // H5600Protocol hands STATUS to the read only while a setup reply is awaited.
        if (H5600HealthIO.isAwaitingSetupReply()) H5600HealthIO.onStatus(hex)
    }

    private fun convoy(vararg b: Int) = H5600HealthIO.onConvoy(b.joinToString(" ") { "%02X".format(it) })

    private fun drsp(vararg b: Int) = H5600HealthIO.onDrsp(b.joinToString(" ") { "%02X".format(it) })

    override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean {
        delay(if (channel.withResponse) 2 * eventMs else eventMs)
        val f = frame.map { it.toInt() and 0xFF }
        when (channel) {
            WatchChannel.READ_REQUEST -> {
                reads += f[0]
                later { status(ByteArray(20).also { it[0] = f[0].toByte(); it[1] = 0x40; it[2] = 0x1F }) }
            }
            WatchChannel.DATA_REQUEST ->
                if (f[0] == 0x00 && f[1] == 0x2E && f[2] == 0xFF) {
                    if (sixSeen >= 2) later { drsp(0x04, 0x2E, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF) }
                    else if (firstStart == 0L) firstStart = System.currentTimeMillis()
                }
            WatchChannel.CONVOY -> when {
                f.size == 3 && f.all { it == 0 } -> {
                    val ready = firstStart != 0L && System.currentTimeMillis() - firstStart >= prepMs
                    when {
                        busyReason4 -> later { convoy(0, 1, 4) }
                        ready -> later { convoy(0, 0, 0) }
                        busyAnswers < 3 -> { busyAnswers++; later { convoy(0, 1, 0) } }
                        else -> Unit // preparing: silent
                    }
                }
                f[0] == 0x04 -> later { convoy(0x04, 0x00) }
                f[0] == 0x06 -> { sixSeen++; later { convoy(0x06, 0xFA, 0, 2, 0, 0, 0, 0, 0) } }
            }
            else -> Unit
        }
        return true
    }

    companion object {
        const val EVENT_MS = 390L
    }
}

/** LifeLog read speed (56 and 61 s for a read with no new data before). */
class LifeLogReadSpeedTest {
    init { TestLog.install() }

    private val savedQueue = WatchLink.queue
    private val savedGatt = WatchLink.link.gatt

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        singleSetup.busy = { false }
        singleSetup.reset()
        TestLog.clear()
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        H5600HealthIO.readyWaitMs = 35_000L
        H5600HealthIO.busyGiveUpMs = 8_000L
        WatchLink.queue = savedQueue
        WatchLink.link.gatt = savedGatt
        singleSetup.reset()
    }

    private fun install(watch: SlowLinkWatch) {
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
    }

    @Test fun aReadWithNoNewDataOnASetUpLinkTakesOneAttemptAndNoSetupReplay() = runBlocking {
        val watch = SlowLinkWatch()
        install(watch)
        singleSetup.onWatchSetupDone()
        val started = System.currentTimeMillis()
        H5600HealthIO.request(peek = true)
        val seconds = (System.currentTimeMillis() - started) / 1000.0
        val lines = TestLog.recentEvents()
        println("LifeLog read on the slow link: $seconds s, reads ${watch.reads.map { "%02X".format(it) }}")
        assertTrue(lines.toString(), lines.none { it.contains("LifeLog attempt 1 of") })
        assertEquals("only the step goal and the watch condition are read", listOf(0x43, 0x28), watch.reads.toList())
        // Old code: 12 reads and 6 echoes per attempt (about 14 s), the first attempt given up before the watch was ready.
        assertTrue("read took $seconds s", seconds < 22.0)
    }

    /**
     * 0.1.210 asked for no interval and its reads took 31 to 34 s instead of 24 s: the phone asks for its high priority
     * when the read starts and again when the transfer starts, never for the power-saving one (the watch's close sequence
     * takes the link back to its long interval by itself; with the END echo the watch does so on its own).
     */
    @Test fun theReadAsksForTheHighPriorityTwiceAndNeverForPowerSaving() = runBlocking {
        val watch = SlowLinkWatch(prepMs = 2_000L)
        install(watch)
        val asked = CopyOnWriteArrayList<String>()
        WatchLink.link.gatt = object : LinkGatt {
            override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean = watch.write(channel, frame)

            override fun requestConnectionSpeed(fast: Boolean): Boolean {
                asked += "fast=$fast after ${watch.reads.size} reads"
                return true
            }

            override fun connectionIntervalMs(): Double = watch.eventMs.toDouble()

            override fun connectionLatency(): Int = 4
        }
        singleSetup.onWatchSetupDone()
        H5600HealthIO.request(peek = true)
        delay(500)
        val lines = TestLog.recentEvents()
        assertEquals("asked at the start and when the transfer starts, before the first read", listOf("fast=true after 0 reads", "fast=true after 0 reads"), asked.toList())
        assertTrue(lines.toString(), lines.any { it.contains("Link: short interval asked for the LifeLog read (now 390 ms, latency 4)") })
        assertTrue(lines.toString(), lines.any { it.contains("Link: short interval asked for the LifeLog transfer (now 390 ms, latency 4)") })
        assertTrue(lines.toString(), lines.any { it.contains("LifeLog phases (done): ") })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog end: END echoed (ending ECHO)") })
    }

    /** A phone that reports no interval: the read runs as before. */
    @Test fun aLinkWithoutAnIntervalReportChangesNothing() = runBlocking {
        val watch = SlowLinkWatch(prepMs = 1_000L)
        install(watch)
        singleSetup.onWatchSetupDone()
        assertNotNull(H5600HealthIO.request(peek = true))
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { it.contains("Link: the short interval could not be asked for the LifeLog transfer (now interval unknown)") })
        assertTrue(lines.toString(), lines.any { it.contains("LifeLog phases (done): ") })
        assertEquals(listOf(0x43, 0x28), watch.reads.toList())
    }

    /** Without `47 01` the read is left out on this link: no setup replay (it took the connection setup's answers). */
    @Test fun withoutTheWatchsSetupDoneNothingIsReadOrReplayed() = runBlocking {
        val watch = SlowLinkWatch(prepMs = 0)
        install(watch)
        singleSetup.watchSetupWaitMs = 500
        try {
            assertEquals(null, H5600HealthIO.request(peek = true).h5600)
        } finally {
            singleSetup.watchSetupWaitMs = ConnectionSetup.SETUP_WAIT_MS
        }
        assertEquals(emptyList<Int>(), watch.reads.toList())
    }

    @Test fun aWatchThatNeverGetsReadyStillEndsTheRead() = runBlocking {
        H5600HealthIO.readyWaitMs = 1_500L
        val watch = SlowLinkWatch(prepMs = Long.MAX_VALUE)
        install(watch)
        singleSetup.onWatchSetupDone()
        val started = System.currentTimeMillis()
        val data = H5600HealthIO.request(peek = true)
        assertEquals(null, data.h5600)
        assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("not ready"))
        assertTrue(System.currentTimeMillis() - started < 30_000)
        // After a watch that was not ready the next attempt of the same read was not ready either: one attempt, one end line.
        val lines = TestLog.recentEvents()
        assertEquals(lines.toString(), 1, lines.count { it.contains("LifeLog read starts") })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog attempt 1 of 3 failed: the watch did not answer") })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog read ended: the watch was not ready in 1 s, no further attempt in this read") })
        assertTrue(lines.toString(), lines.none { it.contains("LifeLog read failed after") })
    }

    /** A watch that answers busy with reason 4 from the first poll stays so until its link ends: the read stops early. */
    @Test fun aWatchBusyWithReason4FromTheFirstPollLeavesTheReadForTheNextLink() = runBlocking {
        H5600HealthIO.busyGiveUpMs = 1_500L
        val watch = SlowLinkWatch(prepMs = 0, busyReason4 = true)
        install(watch)
        singleSetup.onWatchSetupDone()
        val started = System.currentTimeMillis()
        val data = H5600HealthIO.request(peek = true)
        assertEquals(null, data.h5600)
        assertEquals(org.avmedia.gshockapi.model.StepCounterData.NEXT_LINK_BUSY, data.atNextLink)
        // Not the 35 s of a watch that is preparing.
        assertTrue(System.currentTimeMillis() - started < 20_000)
        val lines = TestLog.recentEvents()
        assertEquals(lines.toString(), 1, lines.count { it.contains("LifeLog read starts") })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog read: the watch is busy (reason 4); read at the next link") })
    }

    /** The link ends while the read waits for `47 01`: the wait ends at once, the read is for the next link. */
    @Test fun aLinkThatEndsDuringTheWaitForTheWatchsSetupEndsTheWaitAtOnce() = runBlocking {
        val watch = SlowLinkWatch(prepMs = 0)
        install(watch)
        val drop = CoroutineScope(Dispatchers.IO).launch { delay(500); singleSetup.onLinkLost() }
        val started = System.currentTimeMillis()
        val data = H5600HealthIO.request(peek = true)
        drop.join()
        assertEquals(org.avmedia.gshockapi.model.StepCounterData.NEXT_LINK_DROPPED, data.atNextLink)
        assertTrue(System.currentTimeMillis() - started < 10_000)
        assertEquals(emptyList<Int>(), watch.reads.toList())
        assertTrue(TestLog.recentEvents().toString(), TestLog.recentEvents().any { it.endsWith("LifeLog read left out: the link dropped while it waited for 47 01; read at the next link") })
    }

    @Test fun theReadyWaitIs35Seconds() {
        H5600HealthIO.readyWaitMs = 35_000L
        assertEquals(35_000L, org.avmedia.gshockapi.casio.WatchLink.transfers.lifeLog.readyWaitMs)
    }
}
