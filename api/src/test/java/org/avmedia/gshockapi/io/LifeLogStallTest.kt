package org.avmedia.gshockapi.io

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WatchLink
import org.avmedia.gshockapi.casio.WatchQueue
import org.avmedia.gshockapi.casio.WatchTransport
import org.avmedia.gshockapi.casio.singleSetup
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A watch that is ready at once and then stops in the middle of the stream. [confirmHeader]: it sends the header block
 * (1234 steps), confirms it (`07 2E 00`), announces the next block, sends one fragment of it and goes silent. Otherwise
 * it goes silent after the first fragment of the header, before any confirm. [notReady]: the answers to the first polls, before `00 00 00` (ready).
 */
private class StallingWatch(
    private val confirmHeader: Boolean,
    private val notReady: List<List<Int>> = emptyList(),
    /** Set to the time each `0x28` comes at while it is handed on, and to [LATER] after it ([WatchQuiet.clock] in a test). */
    private val conditionClock: java.util.concurrent.atomic.AtomicLong? = null,
) : WatchTransport {
    /** The times the `0x28` answers came at ([conditionClock]). */
    val conditionTimes = java.util.concurrent.CopyOnWriteArrayList<Long>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val starts = AtomicInteger()
    val polls = AtomicInteger()
    @Volatile private var sixSeen = 0

    private fun later(block: () -> Unit) {
        scope.launch {
            delay(EVENT_MS)
            block()
        }
    }

    private fun hex(b: List<Int>) = b.joinToString(" ") { "%02X".format(it) }

    private fun status(bytes: List<Int>) {
        WatchLink.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, hex(bytes))
        if (H5600HealthIO.isAwaitingSetupReply()) H5600HealthIO.onStatus(hex(bytes))
    }

    private fun convoy(b: List<Int>) = H5600HealthIO.onConvoy(hex(b))

    private fun drsp(vararg b: Int) = H5600HealthIO.onDrsp(hex(b.toList()))

    /** The header as it goes over the air: every byte inverted, its CRC-16/KERMIT behind it (low byte first). */
    private fun headerOnAir(): List<Int> {
        val header = IntArray(HEADER) { 0 }
        header[1] = 0x0F
        header[5] = 26; header[6] = 11; header[7] = 27; header[8] = 1
        header[14] = 0xD2; header[15] = 0x04 // 1234 steps
        val air = header.map { it xor 0xFF }
        val crc = WorkoutCodec.crc16Kermit(ByteArray(air.size) { air[it].toByte() })
        return air + listOf(crc and 0xFF, crc shr 8)
    }

    override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean {
        delay(EVENT_MS)
        val f = frame.map { it.toInt() and 0xFF }
        when (channel) {
            WatchChannel.READ_REQUEST -> later {
                if (f[0] == 0x28 && conditionClock != null) {
                    val at = 100L + conditionTimes.size
                    conditionTimes += at
                    conditionClock.set(at)
                    status(listOf(0x28, 0x06, 0x18, 0, 0, 0xFA, 0, 0, 0, 0))
                    conditionClock.set(LATER)
                } else {
                    status(if (f[0] == 0x28) listOf(0x28, 0x06, 0x18, 0, 0, 0xFA, 0, 0, 0, 0) else listOf(f[0], 0x40, 0x1F) + List(17) { 0 })
                }
            }
            WatchChannel.DATA_REQUEST -> when {
                f[0] == 0x00 && f[1] == 0x2E && f[2] == 0xFF -> if (sixSeen >= 2) {
                    starts.incrementAndGet()
                    later { drsp(0x00, 0x2E, 0x00, HEADER, 0, 0) }
                }
                f[0] == 0x00 && f[1] == 0x2E && f[2] == 0x00 -> later {
                    val air = headerOnAir()
                    convoy(listOf(0x05) + air.take(19))
                    if (confirmHeader) {
                        convoy(listOf(0x05) + air.drop(19))
                        drsp(0x07, 0x2E, 0x00, HEADER, 0, 0)
                    }
                }
                f[0] == 0x07 && f[1] == 0x2E -> later { drsp(0x00, 0x2E, 0x50, 0x40, 0, 0) }
                // The open block: one fragment, then nothing more.
                f[0] == 0x00 && f[1] == 0x2E && f[2] == 0x50 -> later { convoy(listOf(0x05) + List(19) { 0xAA }) }
            }
            WatchChannel.CONVOY -> when {
                f.size == 3 && f.all { it == 0 } -> {
                    val n = polls.getAndIncrement()
                    later { convoy(notReady.getOrNull(n) ?: listOf(0, 0, 0)) }
                }
                f[0] == 0x04 -> later { convoy(listOf(0x04, 0x00)) }
                f[0] == 0x06 -> { sixSeen++; later { convoy(listOf(0x06, 0xFA, 0, 2, 0, 0, 0, 0, 0)) } }
            }
            else -> Unit
        }
        return true
    }

    companion object {
        const val EVENT_MS = 5L
        const val HEADER = 20
        const val LATER = 9_999L
    }
}

/** A LifeLog stream that stops: the attempt ends after the stall limit, not after the attempt's 180 s. */
class LifeLogStallTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private val savedQueue = WatchLink.queue
    private val reader get() = WatchLink.transfers.lifeLog
    private val savedStall = reader.stallMs
    private val savedAfterBlock = reader.stallAfterBlockMs
    private val savedReadyWait = reader.readyWaitMs
    private val savedPreparing = Triple(reader.preparingRetryMs, reader.preparingBackOffAfterMs, reader.preparingBackOffMaxMs)
    private val savedHold = ReadAwake.hold

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        singleSetup.busy = { false }
        singleSetup.reset()
        singleSetup.onWatchSetupDone()
        reader.stallMs = 500
        reader.stallAfterBlockMs = 500
        TestLog.clear()
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        reader.stallMs = savedStall
        reader.stallAfterBlockMs = savedAfterBlock
        reader.readyWaitMs = savedReadyWait
        reader.preparingRetryMs = savedPreparing.first
        reader.preparingBackOffAfterMs = savedPreparing.second
        reader.preparingBackOffMaxMs = savedPreparing.third
        ReadAwake.hold = savedHold
        WatchLink.queue = savedQueue
        singleSetup.reset()
    }

    @Test fun theDefaultLimitIsWellAboveTheWatchsOwnPauses() {
        assertEquals(20_000L, savedStall)
        assertEquals("shorter once a block was confirmed", 10_000L, savedAfterBlock)
    }

    /** Once a block was confirmed the shorter limit ends the attempt; before it, the longer one holds. */
    @Test fun theShorterLimitHoldsOnlyAfterAConfirmedBlock() = runBlocking {
        reader.stallMs = 8_000
        reader.stallAfterBlockMs = 300
        val after = StallingWatch(confirmHeader = true)
        WatchLink.queue = WatchQueue(transport = after, readTimeoutMs = 2_000)
        var started = System.currentTimeMillis()
        val data = withTimeout(20_000) { H5600HealthIO.request(peek = true) }
        assertNotNull(data.h5600)
        val afterBlock = System.currentTimeMillis() - started
        assertTrue("after a confirmed block the attempt ended in $afterBlock ms, the limit there is 300 ms", afterBlock < 6_000)

        reader.stallMs = 300
        reader.stallAfterBlockMs = 8_000
        TestLog.clear()
        WatchLink.queue = WatchQueue(transport = StallingWatch(confirmHeader = false), readTimeoutMs = 2_000)
        started = System.currentTimeMillis()
        assertNull(withTimeout(20_000) { H5600HealthIO.request(peek = true) }.h5600)
        val before = System.currentTimeMillis() - started
        // With the 8 s limit three attempts would take over 24 s.
        assertTrue("three attempts without a confirmed block took $before ms with a 300 ms limit", before < 15_000)
        assertEquals(3, TestLog.recentEvents().count { it.contains("LifeLog stall: ") && it.contains("(limit 0 s)") && it.contains("0 blocks confirmed") })
    }

    @Test fun theStallLineNamesTheLastFrameTheLinkAndTheOpenBlock() {
        assertEquals(
            "LifeLog stall: no frame from the watch for 10.2 s (limit 10 s); last frame convoy 07 2e (3 B) 4.5 s ago; " +
                "the watch's 07: 2, block ack sent again: 1; link 30 ms latency 0; 3 blocks confirmed, 1 announced not confirmed, open block 51 (12 frames)",
            H5600LifeLogReader.stallLine(10_200, 10_000, "convoy 07 2e (3 B)", 4_500, 2, 1, 30.0, 0, 3, 0x51, 12, 1),
        )
        assertEquals(
            "LifeLog stall: no frame from the watch for 20.0 s (limit 20 s); no frame since ready; " +
                "the watch's 07: 0, block ack sent again: 0; link unknown; 0 blocks confirmed, 0 announced not confirmed, between blocks (none open)",
            H5600LifeLogReader.stallLine(20_000, 20_000, null, null, 0, 0, null, null, 0, null, 0, 0),
        )
        assertEquals("convoy 05 aa (20 B)", H5600LifeLogReader.frameKind(H5600Channel.CONVOY, ByteArray(20) { if (it == 0) 5 else 0xAA.toByte() }))
    }

    @Test fun aStreamThatStopsAfterAConfirmedBlockKeepsThatBlockAndEndsTheRead() = runBlocking {
        val watch = StallingWatch(confirmHeader = true)
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        val started = System.currentTimeMillis()
        val data = withTimeout(30_000) { H5600HealthIO.request(peek = true) }
        val seconds = (System.currentTimeMillis() - started) / 1000.0
        val lines = TestLog.recentEvents()
        assertNotNull("the confirmed header is decoded: $lines", data.h5600)
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog attempt ended: no frame from the watch for 0 s (1 blocks confirmed before)") })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog read stopped early: steps 1234 from 1 confirmed blocks, the rest stays on the watch") })
        // The stall line: the open block 50 and its one fragment, the last frame that fragment.
        assertTrue(lines.toString(), lines.any { it.contains("LifeLog stall: no frame from the watch for ") && it.contains("; last frame convoy 05 aa (20 B) ") && it.endsWith("1 blocks confirmed, 1 announced not confirmed, open block 50 (1 frames)") })
        // The sections the watch announced before it stopped: the open one is named.
        assertTrue(lines.toString(), lines.any { it.endsWith("[Health] LifeLog announced: 00/20 50/64; not confirmed: 50; stalled") })
        assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("stopped answering"))
        assertTrue("the read says it stopped early", data.stoppedEarly)
        assertEquals("what was confirmed is not asked for again", 1, watch.starts.get())
        assertTrue("the read took $seconds s", seconds < 10.0)
    }

    /** The LifeLog read's `0x28` keeps the time it came ([WatchQuiet.clock]) in the copy passed on at the read's end. */
    @Test fun theConditionPassedOnKeepsTheTimeItCame() = runBlocking {
        val clock = java.util.concurrent.atomic.AtomicLong(1L)
        val savedClock = WatchQuiet.clock
        val got = java.util.concurrent.CopyOnWriteArrayList<WatchDataTap.Read>()
        WatchQuiet.clock = { clock.get() }
        WatchDataTap.sink = { got += it }
        try {
            val watch = StallingWatch(confirmHeader = true, conditionClock = clock)
            WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
            assertNotNull(withTimeout(30_000) { H5600HealthIO.request(peek = true) }.h5600)
            val condition = got.single { it.kind == "condition" }
            assertTrue("a 0x28 came: ${watch.conditionTimes}", watch.conditionTimes.isNotEmpty())
            assertEquals("the time of the last 0x28 the read took, not of the copy", watch.conditionTimes.last(), condition.at)
            assertEquals("the other parts are copied later", StallingWatch.LATER, got.first { it.kind == "lifelog" }.at)
        } finally {
            WatchQuiet.clock = savedClock
            WatchDataTap.sink = null
        }
    }

    @Test fun aStreamThatStopsBeforeAnyConfirmIsTriedAgainAndEndsWithoutData() = runBlocking {
        val watch = StallingWatch(confirmHeader = false)
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        val started = System.currentTimeMillis()
        val data = withTimeout(40_000) { H5600HealthIO.request(peek = true) }
        val seconds = (System.currentTimeMillis() - started) / 1000.0
        val lines = TestLog.recentEvents()
        assertNull(data.h5600)
        assertEquals("our three attempts stay: $lines", 3, lines.count { it.endsWith("LifeLog attempt ended: no frame from the watch for 0 s (0 blocks confirmed before)") })
        assertEquals("each attempt names what was announced: $lines", 3, lines.count { it.endsWith("[Health] LifeLog announced: 00/20; not confirmed: 00; stalled") })
        assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("could not be read"))
        assertTrue("three stalled attempts took $seconds s", seconds < 30.0)
    }

    /** Another job that took the link for longer than the stall limit: the watch's quiet during it ended the attempt. */
    @Test fun aJobThatHoldsTheLinkLongerThanTheLimitIsNotAStall() = runBlocking {
        val watch = StallingWatch(confirmHeader = true)
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        reader.stallMs = 800
        reader.stallAfterBlockMs = 800
        val read = async(Dispatchers.Default) { H5600HealthIO.request(peek = true) }
        withTimeout(10_000) { while (watch.starts.get() == 0) delay(10) }
        val jobEnd = java.util.concurrent.atomic.AtomicLong()
        val urgent = WatchLink.link.submit(
            org.avmedia.gshockapi.link.JobSpec("long job", org.avmedia.gshockapi.link.JobSource.System("test"), org.avmedia.gshockapi.link.JobPriority.USER),
        ) {
            delay(2_500)
            jobEnd.set(System.currentTimeMillis())
        }
        urgent.await()
        assertTrue("the long job ran", jobEnd.get() > 0)
        withTimeout(30_000) { read.await() }
        val after = System.currentTimeMillis() - jobEnd.get()
        assertTrue("the attempt ended $after ms after the other job gave the link back, the limit is 800 ms", after >= 600)
    }

    /** Reason 1 (battery low) and 2 (too cold) in a poll answer end the read at once, without a further poll or attempt. */
    @Test fun batteryLowOrTooColdEndsTheReadAtOnce() = runBlocking {
        for ((reason, why) in listOf(1 to "the watch battery is too low", 2 to "the watch is too cold")) {
            TestLog.clear()
            val watch = StallingWatch(confirmHeader = true, notReady = listOf(listOf(0, 1, reason)))
            WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
            val started = System.currentTimeMillis()
            val data = withTimeout(30_000) { H5600HealthIO.request(peek = true) }
            val seconds = (System.currentTimeMillis() - started) / 1000.0
            val lines = TestLog.recentEvents()
            assertNull(data.h5600)
            assertEquals("one poll: $lines", 1, watch.polls.get())
            assertEquals("one attempt: $lines", 1, lines.count { it.contains("LifeLog read starts") })
            assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog read ended: $why for the LifeLog read (reason $reason)") })
            assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains(why))
            assertTrue("the refusal took $seconds s", seconds < 8.0)
        }
    }

    /** Reason 4 (a time exchange) and 7 (in preparation) are busy: polled again; each reason is logged once per read. */
    @Test fun busyReasonsArePolledAgainAndEachIsLoggedOnce() = runBlocking {
        val busy = listOf(listOf(0, 1, 4), listOf(0, 1, 4), listOf(0, 1, 7), listOf(0, 1, 4))
        val watch = StallingWatch(confirmHeader = true, notReady = busy)
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        val data = withTimeout(30_000) { H5600HealthIO.request(peek = true) }
        val lines = TestLog.recentEvents()
        assertNotNull("ready after the busy answers: $lines", data.h5600)
        assertEquals(1234, data.currentDaySteps)
        assertTrue("polled until ready", watch.polls.get() >= busy.size + 1)
        assertEquals(lines.toString(), 1, lines.count { it.endsWith("LifeLog poll: not ready, answer 00 01 04 (reason 4: busy)") })
        assertEquals(lines.toString(), 1, lines.count { it.endsWith("LifeLog poll: not ready, answer 00 01 07 (reason 7: in preparation)") })
        assertEquals(lines.toString(), 2, lines.count { it.contains("LifeLog poll: not ready") })
    }

    /** The stall ends the attempt just past its limit (a check lands at the limit), with the phone kept awake meanwhile. */
    @Test fun theStallFiresCloseToItsLimitWhileTheCpuIsHeldAwake() = runBlocking {
        reader.stallMs = 8_000
        reader.stallAfterBlockMs = 1_500
        val held = AtomicInteger()
        val released = AtomicInteger()
        var maxMs = 0L
        ReadAwake.hold = { max -> held.incrementAndGet(); maxMs = max; { released.incrementAndGet() } }
        WatchLink.queue = WatchQueue(transport = StallingWatch(confirmHeader = true), readTimeoutMs = 2_000)
        val data = withTimeout(20_000) { H5600HealthIO.request(peek = true) }
        assertNotNull(data.h5600)
        val line = TestLog.recentEvents().first { it.contains("LifeLog stall: no frame from the watch for ") }
        val quiet = Regex("for ([0-9.]+) s \\(limit 1 s\\)").find(line)!!.groupValues[1].toDouble()
        assertTrue("noticed after $quiet s with a 1.5 s limit: $line", quiet >= 1.5 && quiet < 1.8)
        assertEquals("one wake lock for the one attempt", 1, held.get())
        assertEquals("released when the attempt ended", 1, released.get())
        assertTrue("held for at least the attempt's time limit: $maxMs", maxMs >= 180_000L)
    }

    /** A watch that stays in preparation (reason 7) is polled less and less often, not every 2 s for the whole wait. */
    @Test fun aWatchStillInPreparationIsPolledLessOften() = runBlocking {
        reader.readyWaitMs = 4_000
        reader.preparingRetryMs = 100
        reader.preparingBackOffAfterMs = 500
        reader.preparingBackOffMaxMs = 800
        val watch = StallingWatch(confirmHeader = true, notReady = List(500) { listOf(0, 1, 7) })
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        val started = System.currentTimeMillis()
        val data = withTimeout(30_000) { H5600HealthIO.request(peek = true) }
        val seconds = (System.currentTimeMillis() - started) / 1000.0
        val lines = TestLog.recentEvents()
        assertNull(data.h5600)
        // Without the back-off: one poll about every 100 ms for 4 s (over 30).
        assertTrue("polled ${watch.polls.get()} times: $lines", watch.polls.get() in 5..14)
        assertEquals(lines.toString(), 1, lines.count { it.contains("LifeLog poll: the watch is still in preparation (reason 7) after 0 s; polls back off up to 0 s apart") })
        assertEquals("one attempt: $lines", 1, lines.count { it.contains("LifeLog read starts") })
        assertTrue("the ready wait still ends the attempt: $seconds s", seconds < 8.0)
    }
}
