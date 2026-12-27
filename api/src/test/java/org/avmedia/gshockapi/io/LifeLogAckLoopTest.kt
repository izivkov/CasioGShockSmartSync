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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A watch that keeps its blocks until they are confirmed (the echo of `07 2E id` and the block ack), as the GBX-H5600
 * does. Each read sends the header (1234 steps), then the blocks still held. While [stuck], after the header's block ack
 * it announces no next block and answers every block ack with two convoy `07` of its own (the morning of 2026-12-02 on
 * 0.1.263: the next block never came, and the phone's ack sent again got a `07` back, every 3 s for 3 minutes). Every
 * write is kept in [writes] ("D:" DRSP, "C:" convoy).
 */
private class AckLoopWatch(@Volatile var stuck: Boolean) : WatchTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val writes = CopyOnWriteArrayList<String>()

    /** The blocks still on the watch, by id; a block leaves only when it is confirmed. */
    val held = java.util.concurrent.ConcurrentHashMap(mapOf(STEPS to stepsBlock()))
    val confirmed = CopyOnWriteArrayList<Int>()
    @Volatile private var sixSeen = 0
    @Volatile private var echoedEnd: Int? = null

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

    /** A block as it goes over the air: every byte inverted, its CRC-16/KERMIT behind it (low byte first). */
    private fun onAir(block: List<Int>): List<Int> {
        val air = block.map { it xor 0xFF }
        val crc = WorkoutCodec.crc16Kermit(ByteArray(air.size) { air[it].toByte() })
        return air + listOf(crc and 0xFF, crc shr 8)
    }

    private fun block(id: Int): List<Int> = if (id == 0) header() else held.getValue(id)

    private fun announce(id: Int) = later { drsp(0x00, 0x2E, id, block(id).size, 0, 0) }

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
                    val id = f[2]
                    val data = block(id)
                    onAir(data).chunked(19).forEach { convoy(listOf(0x05) + it) }
                    drsp(0x07, 0x2E, id, data.size, 0, 0)
                }
                f[0] == 0x07 && f[1] == 0x2E -> echoedEnd = f[2]
            }
            WatchChannel.CONVOY -> when {
                f.size == 3 && f.all { it == 0 } -> later { convoy(listOf(0, 0, 0)) }
                f[0] == 0x04 -> later { convoy(listOf(0x04, 0x00)) }
                f[0] == 0x06 -> { sixSeen++; later { convoy(listOf(0x06, 0xFA, 0, 2, 0, 0, 0, 0, 0)) } }
                f[0] == 0x07 && f.size == 15 -> {
                    // The block ack: the block whose end was echoed is confirmed and leaves the watch.
                    echoedEnd?.let { id ->
                        confirmed += id
                        if (id != 0) held.remove(id)
                    }
                    echoedEnd = null
                    when {
                        stuck -> later {
                            convoy(listOf(0x07, 0x00))
                            convoy(listOf(0x07, 0x00))
                        }
                        held.isNotEmpty() -> announce(held.keys.min())
                        else -> later { drsp(0x04, 0x2E, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF) }
                    }
                }
            }
            else -> Unit
        }
        return true
    }

    companion object {
        const val EVENT_MS = 5L
        const val STEPS = 0x50

        fun header(): List<Int> {
            val header = IntArray(20) { 0 }
            header[1] = 0x0F
            header[5] = 26; header[6] = 12; header[7] = 2; header[8] = 7
            header[14] = 0xD2; header[15] = 0x04 // 1234 steps
            return header.toList()
        }

        /** Section 0x50: its type, its length (u32 LE, the whole block) and two 5-minute step slots. */
        fun stepsBlock(): List<Int> = listOf(STEPS, 13, 0, 0, 0, 7, 0, 4, 9, 0, 0, 4, 9)
    }
}

/**
 * The watch's own convoy `07` after a block ack, with no next block: the ack goes once more, once per block. Before, every
 * `07` armed another resend and counted as activity, so the stuck read ran to its 180 s limit (re-acked every 3 s, two
 * loops) and the resends ran on after the read had ended.
 */
class LifeLogAckLoopTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private val savedQueue = WatchLink.queue
    private val reader get() = WatchLink.transfers.lifeLog
    private val saved = listOf(reader.stallMs, reader.ackResendMs)
    private val ack = "C:07" + " 00".repeat(14)
    private val resent = "LifeLog: no next block 100 ms after the watch's 07, block ack sent again"

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        singleSetup.busy = { false }
        singleSetup.reset()
        singleSetup.onWatchSetupDone()
        reader.stallMs = 800
        reader.ackResendMs = 100
        TestLog.clear()
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        reader.stallMs = saved[0]
        reader.ackResendMs = saved[1]
        WatchLink.queue = savedQueue
        singleSetup.reset()
    }

    private fun read(watch: AckLoopWatch) = runBlocking {
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        withTimeout(30_000) { H5600HealthIO.request(peek = true) }
    }

    @Test fun aStuckWatchGetsTheAckOnceMoreAndTheAttemptEndsAtTheStallLimit() {
        val watch = AckLoopWatch(stuck = true)
        val started = System.currentTimeMillis()
        val data = read(watch)
        val seconds = (System.currentTimeMillis() - started) / 1000.0
        val lines = TestLog.recentEvents()
        assertEquals("the header's ack and one ack sent again: ${watch.writes}", 2, watch.writes.count { it == ack })
        assertEquals(lines.toString(), 1, lines.count { it.endsWith(resent) })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog attempt ended: no frame from the watch for 0 s (1 blocks confirmed before)") })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog read stopped early: steps 1234 from 1 confirmed blocks, the rest stays on the watch") })
        assertEquals(1234, data.currentDaySteps)
        assertTrue("the read took $seconds s", seconds < 10.0)
    }

    @Test fun nothingOfAReadRunsOnAfterItEnded() {
        val watch = AckLoopWatch(stuck = true)
        read(watch)
        val writes = watch.writes.size
        val resends = TestLog.recentEvents().count { it.endsWith(resent) }
        runBlocking { delay(1_000) }
        assertEquals("no write after the read: ${watch.writes}", writes, watch.writes.size)
        assertEquals(resends, TestLog.recentEvents().count { it.endsWith(resent) })
    }

    @Test fun theBlocksNotConfirmedComeAtTheNextRead() {
        val watch = AckLoopWatch(stuck = true)
        read(watch)
        assertEquals("only the header confirmed", listOf(0), watch.confirmed.toList())
        assertFalse("the steps block was never confirmed: ${watch.writes}", watch.writes.any { it.startsWith("D:07 2E 50") })
        assertTrue(watch.held.containsKey(AckLoopWatch.STEPS))
        watch.stuck = false
        TestLog.clear()
        read(watch)
        val lines = TestLog.recentEvents()
        assertEquals(listOf(0, 0, AckLoopWatch.STEPS), watch.confirmed.toList())
        assertTrue(watch.held.isEmpty())
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog end: END echoed (ending ECHO)") })
        assertTrue(lines.toString(), lines.any { it.contains("LifeLog phases (done)") })
    }
}
