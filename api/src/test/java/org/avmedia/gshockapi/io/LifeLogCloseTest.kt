package org.avmedia.gshockapi.io

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A watch that sends [blocks] blocks the way the GBX-H5600 does: per block `00 2E id len` (echoed), one fragment `05 ...`,
 * `07 2E id len` (echoed, then the block ack `07` + 14 zeros), then the next block or END. It answers every kind-4 write
 * with `04 00` unless [answerClose] is false after END. [ownSeven]: after the first block ack it sends its own convoy `07`
 * and waits for the ack once more. [stall]: silent after the first fragment. Every write is kept in [writes] ("D:" DRSP,
 * "C:" convoy), and "END" where the watch sent END. [preparing]: the first poll gets `00 01 07` (in preparation) and the
 * watch reports ready on its own 300 ms later, inside the reader's 2 s wait.
 */
private class ClosingWatch(
    private val blocks: Int = 2,
    private val answerClose: Boolean = true,
    private val ownSeven: Boolean = false,
    private val stall: Boolean = false,
    private val preparing: Boolean = false,
) : WatchTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val writes = CopyOnWriteArrayList<String>()
    @Volatile private var sixSeen = 0
    @Volatile private var done = 0
    @Volatile private var sevenSent = false
    @Volatile private var endSent = false
    @Volatile private var polls = 0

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

    private fun convoy(vararg b: Int) = H5600HealthIO.onConvoy(hex(b.toList()))

    private fun drsp(vararg b: Int) = H5600HealthIO.onDrsp(hex(b.toList()))

    private fun announce(n: Int) = later { drsp(0x00, 0x2E, n, 19, 0, 0) }

    override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean {
        delay(EVENT_MS)
        val f = frame.map { it.toInt() and 0xFF }
        when (channel) {
            WatchChannel.DATA_REQUEST -> writes += "D:" + hex(f)
            WatchChannel.CONVOY -> writes += "C:" + hex(f)
            else -> Unit
        }
        when (channel) {
            WatchChannel.READ_REQUEST -> later {
                status(if (f[0] == 0x28) listOf(0x28, 0x06, 0x18, 0, 0, 0xFA, 0, 0, 0, 0) else listOf(f[0], 0x40, 0x1F) + List(17) { 0 })
            }
            WatchChannel.DATA_REQUEST -> when {
                f[0] == 0x00 && f[1] == 0x2E && f[2] == 0xFF -> if (sixSeen >= 2) announce(0)
                f[0] == 0x00 && f[1] == 0x2E -> later {
                    // 19 data bytes and their CRC-16/KERMIT, low byte first.
                    val crc = WorkoutCodec.crc16Kermit(ByteArray(19) { 0xAA.toByte() })
                    convoy(0x05, *IntArray(19) { 0xAA })
                    convoy(0x05, crc and 0xFF, crc shr 8)
                    if (!stall) drsp(0x07, 0x2E, f[2], 19, 0, 0)
                }
            }
            WatchChannel.CONVOY -> when {
                f.size == 3 && f.all { it == 0 } ->
                    if (preparing && ++polls == 1) {
                        later { convoy(0x00, 0x01, 0x07) }
                        scope.launch {
                            delay(300)
                            convoy(0, 0, 0)
                        }
                    } else {
                        later { convoy(0, 0, 0) }
                    }
                f[0] == 0x04 -> if (answerClose || !endSent) later { convoy(0x04, 0x00) }
                f[0] == 0x06 -> { sixSeen++; later { convoy(0x06, 0xFA, 0, 2, 0, 0, 0, 0, 0) } }
                f[0] == 0x07 -> if (ownSeven && !sevenSent) {
                    sevenSent = true
                    later { convoy(0x07, 0x00) }
                } else {
                    val n = ++done
                    if (n < blocks) announce(n) else later {
                        endSent = true
                        writes += "END"
                        drsp(0x04, 0x2E, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF)
                    }
                }
            }
            else -> Unit
        }
        return true
    }

    companion object {
        const val EVENT_MS = 5L
    }
}

/** How a LifeLog transfer ends (close sequence, its fallback, the abort) and how its blocks are acknowledged. */
class LifeLogCloseTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private val savedQueue = WatchLink.queue
    private val reader get() = WatchLink.transfers.lifeLog
    private val saved = listOf(reader.stallMs, reader.closeReplyMs, reader.ackResendMs, reader.retryPauseMs)

    private val query = "C:04 00 00 00 00 00 00 00 00 00"
    private val longInterval = "C:04 01 30 01 40 01 04 00 DC 05"
    private val ack = "C:07" + " 00".repeat(14)
    private val endEcho = "D:04 2E FF FF FF FF FF"
    private val setFrame = "C:04 01 F0 00 F0 00 00 00 DC 05"

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        singleSetup.busy = { false }
        singleSetup.reset()
        singleSetup.onWatchSetupDone()
        reader.closeReplyMs = 500
        reader.ackResendMs = 300
        reader.retryPauseMs = 50
        // Most tests here are about the close sequence; the build's own ending (ECHO) has its own tests below.
        reader.ending = LifeLogEnding.CLOSE
        TestLog.clear()
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        reader.stallMs = saved[0]
        reader.closeReplyMs = saved[1]
        reader.ackResendMs = saved[2]
        reader.retryPauseMs = saved[3]
        reader.ending = H5600LifeLogSync.ENDING
        WatchLink.queue = savedQueue
        singleSetup.reset()
    }

    private fun read(watch: ClosingWatch) = runBlocking {
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        withTimeout(30_000) { H5600HealthIO.request(peek = true) }
    }

    private fun afterEnd(watch: ClosingWatch) = watch.writes.toList().let { it.drop(it.indexOf("END") + 1) }

    @Test fun endIsNotEchoedAndTheCloseSequenceFollowsInOrder() {
        val watch = ClosingWatch()
        read(watch)
        assertEquals(watch.writes.toString(), listOf(query, longInterval), afterEnd(watch))
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { Regex("LifeLog end: close sequence ok in \\d+ ms$").containsMatchIn(it) })
        assertTrue(lines.toString(), lines.any { it.contains("LifeLog phases (done): ") })
    }

    @Test fun eachBlockIsAcknowledgedOnceAfterTheEchoOfItsEnd() {
        val watch = ClosingWatch(blocks = 3)
        read(watch)
        val w = watch.writes.toList()
        assertEquals("one ack per block, none per fragment: $w", 3, w.count { it == ack })
        for (n in 0 until 3) {
            val echo = w.indexOf("D:07 2E %02X 13 00 00".format(n))
            assertTrue("block $n end echoed: $w", echo >= 0)
            assertEquals("the ack right after the echo of block $n: $w", ack, w[echo + 1])
        }
    }

    @Test fun theWatchsOwnSevenWithoutANextBlockGetsTheAckOnceMore() {
        val watch = ClosingWatch(blocks = 2, ownSeven = true)
        read(watch)
        val w = watch.writes.toList()
        assertEquals("block 0 acked twice, block 1 once: $w", 3, w.count { it == ack })
        assertEquals(listOf(query, longInterval), afterEnd(watch))
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog: no next block 300 ms after the watch's 07, block ack sent again") })
    }

    @Test fun aWatchThatDoesNotAnswerTheCloseSequenceGetsTheEndEcho() {
        val watch = ClosingWatch(answerClose = false)
        read(watch)
        assertEquals(listOf(query, endEcho), afterEnd(watch))
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { Regex("LifeLog end: close sequence fallback after \\d+ ms \\(no reply to the kind-4 query in 500 ms\\), END echoed instead$").containsMatchIn(it) })
    }

    @Test fun theEchoEndingEchoesEndAndRunsNoCloseSequence() {
        reader.ending = LifeLogEnding.ECHO
        val watch = ClosingWatch()
        read(watch)
        assertEquals(listOf(endEcho), afterEnd(watch))
        assertTrue(TestLog.recentEvents().any { it.endsWith("LifeLog end: END echoed (ending ECHO)") })
    }

    @Test fun withTheDefaultIdleShapeTheEchoEndingSendsNothingAfterTheEcho() {
        reader.ending = LifeLogEnding.ECHO
        TransferEndLink.shape = { LinkIdleShape.DEFAULT }
        val watch = ClosingWatch()
        read(watch)
        assertEquals(listOf(endEcho), afterEnd(watch))
        assertTrue("no idle shape frame: ${watch.writes}", watch.writes.none { it == longInterval })
        assertTrue(TestLog.recentEvents().none { it.contains("idle shape asked") })
    }

    @Test fun aSetIdleShapeIsNotSentRightAfterTheEndEcho() {
        reader.ending = LifeLogEnding.ECHO
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        try {
            for (n in 1..2) {
                val watch = ClosingWatch()
                read(watch)
                // The shape waits for the end of the read's stretch (2 s later), not the echo.
                assertEquals("read $n: ${watch.writes}", listOf(endEcho), afterEnd(watch))
                assertTrue("read $n ended with END", reader.lastReadDone)
            }
        } finally {
            TransferEndLink.shape = { LinkIdleShape.DEFAULT }
        }
    }

    @Test fun aSetIdleShapeIsNotSentAfterAFailedAttemptWithTheEchoEnding() {
        reader.ending = LifeLogEnding.ECHO
        reader.stallMs = 300
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        try {
            val watch = ClosingWatch(stall = true)
            read(watch)
            assertTrue(watch.writes.toString(), watch.writes.none { it == setFrame })
            assertTrue("a failed read is not done", !reader.lastReadDone)
        } finally {
            TransferEndLink.shape = { LinkIdleShape.DEFAULT }
        }
    }

    @Test fun onlyTheLastStalledAttemptAbortsAndClosesTheSession() {
        reader.stallMs = 300
        val watch = ClosingWatch(stall = true)
        read(watch)
        val w = watch.writes.toList()
        val start = "D:00 2E FF FF FF FF FF"
        assertEquals("one abort, after the last attempt: $w", 1, w.count { it == "C:03 01" })
        assertEquals(w.toString(), 1, w.count { it == "D:03 2E" })
        val abort = w.indexOf("C:03 01")
        assertTrue(w.toString(), abort > w.lastIndexOf(start))
        assertEquals(w.toString(), listOf("C:03 01", "D:03 2E", query, longInterval), w.subList(abort, abort + 4))
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { Regex("LifeLog end: aborted \\(stalled\\), close sequence ok in \\d+ ms$").containsMatchIn(it) })
        assertEquals(lines.toString(), 2, lines.count { it.endsWith("LifeLog end: stalled, no abort (another attempt follows)") })
        assertTrue("no END echo: $w", w.none { it.startsWith("D:04 2E") })
    }

    @Test fun theBuildsEndingEchoesEndSoTheNextReadOnTheSameLinkFindsTheWatchAsUpTo0208() {
        reader.ending = H5600LifeLogSync.ENDING
        for (n in 1..2) {
            val watch = ClosingWatch()
            read(watch)
            assertEquals("read $n: ${watch.writes}", listOf(endEcho), afterEnd(watch))
            assertTrue("read $n: no close sequence: ${watch.writes}", watch.writes.none { it == longInterval })
        }
        val lines = TestLog.recentEvents()
        assertEquals(lines.toString(), 2, lines.count { it.endsWith("LifeLog read starts (peek=true, ending ECHO)") })
        assertEquals(lines.toString(), 2, lines.count { it.endsWith("LifeLog end: END echoed (ending ECHO)") })
    }

    @Test fun withTheEchoEndingAStalledAttemptSendsNoAbortAndNoCloseSequenceEvenTheLast() {
        reader.ending = LifeLogEnding.ECHO
        reader.stallMs = 300
        val watch = ClosingWatch(stall = true)
        read(watch)
        val w = watch.writes.toList()
        val start = "D:00 2E FF FF FF FF FF"
        assertTrue("three attempts: $w", w.count { it == start } >= 3)
        assertTrue("no abort: $w", w.none { it == "C:03 01" || it == "D:03 2E" })
        assertTrue("no close sequence: $w", w.none { it == longInterval })
        val lines = TestLog.recentEvents()
        assertEquals(lines.toString(), 2, lines.count { it.endsWith("LifeLog end: stalled, no abort (another attempt follows)") })
        assertEquals(lines.toString(), 1, lines.count { it.endsWith("LifeLog end: stalled, no abort (ending ECHO)") })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog read failed after 3 tries") })
    }

    @Test fun theRetryPauseStays1500Ms() {
        assertEquals(1_500L, saved[3])
    }

    @Test fun readyDuringThePreparingWaitSendsNoFurtherPoll() {
        val watch = ClosingWatch(preparing = true)
        read(watch)
        val w = watch.writes.toList()
        assertEquals("one poll only: $w", 1, w.count { it == "C:00 00 00" })
        assertEquals(w.toString(), listOf(query, longInterval), afterEnd(watch))
    }
}
