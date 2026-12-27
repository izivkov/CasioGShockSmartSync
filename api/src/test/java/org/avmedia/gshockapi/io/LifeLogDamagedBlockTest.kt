package org.avmedia.gshockapi.io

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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A watch with two blocks: the header (1234 steps) and a step block 0x50 of three slots. A block whose end the phone
 * confirmed (echo of `07 2E`) is not sent again; the header and every unconfirmed block come again in the next session.
 * [damaged] says which sends of a block (block index, its nth send from 1) have one byte changed on the way.
 */
private class ResendingWatch(private val damaged: (index: Int, send: Int) -> Boolean) : WatchTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sends = mutableMapOf<Int, Int>()
    private val confirmed = mutableSetOf<Int>()
    private var queue = listOf<Int>()
    @Volatile private var sixSeen = 0

    private val blocks: Map<Int, ByteArray> = mapOf(0x00 to header(), 0x50 to stepBlock())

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

    private fun announce(index: Int) {
        val n = blocks.getValue(index).size
        drsp(0x00, 0x2E, index, n and 0xFF, (n shr 8) and 0xFF, 0)
    }

    /** The block on the air: inverted, its CRC-16/KERMIT behind it, then maybe one byte changed, in 19-byte fragments. */
    private fun send(index: Int) {
        val send = (sends[index] ?: 0) + 1
        sends[index] = send
        val data = blocks.getValue(index)
        val air = ByteArray(data.size) { (data[it].toInt() xor 0xFF).toByte() }
        val crc = WorkoutCodec.crc16Kermit(air)
        if (damaged(index, send)) air[air.size / 2] = (air[air.size / 2].toInt() xor 0x01).toByte()
        val wire = (air.map { it.toInt() and 0xFF } + listOf(crc and 0xFF, crc shr 8))
        for (part in wire.chunked(19)) convoy(listOf(0x05) + part)
        drsp(0x07, 0x2E, index, data.size and 0xFF, (data.size shr 8) and 0xFF, 0)
    }

    override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean {
        delay(EVENT_MS)
        val f = frame.map { it.toInt() and 0xFF }
        when (channel) {
            WatchChannel.READ_REQUEST -> later {
                status(if (f[0] == 0x28) listOf(0x28, 0x06, 0x18, 0, 0, 0xFA, 0, 0, 0, 0) else listOf(f[0], 0x40, 0x1F) + List(17) { 0 })
            }
            WatchChannel.DATA_REQUEST -> when {
                // START after the setup of this session: the header and the blocks not confirmed yet.
                f[0] == 0x00 && f[1] == 0x2E && f[2] == 0xFF -> if (sixSeen >= 2) {
                    sixSeen = 0
                    queue = listOf(0x00) + blocks.keys.filter { it != 0x00 && it !in confirmed }
                    later { announce(queue.first()) }
                }
                f[0] == 0x00 && f[1] == 0x2E -> later { send(f[2]) }
                f[0] == 0x07 && f[1] == 0x2E -> later {
                    confirmed += f[2]
                    val next = queue.dropWhile { it != f[2] }.drop(1).firstOrNull()
                    if (next != null) announce(next) else drsp(0x04, 0x2E, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF)
                }
            }
            WatchChannel.CONVOY -> when {
                f.size == 3 && f.all { it == 0 } -> later { convoy(listOf(0, 0, 0)) }
                f[0] == 0x04 -> later { convoy(listOf(0x04, 0x00)) }
                f[0] == 0x06 -> { sixSeen++; later { convoy(listOf(0x06, 0xFA, 0, 2, 0, 0, 0, 0, 0)) } }
            }
            else -> Unit
        }
        return true
    }

    companion object {
        const val EVENT_MS = 5L

        fun header(): ByteArray {
            val h = ByteArray(20)
            h[1] = 0x0F
            h[5] = 26; h[6] = 11; h[7] = 27; h[8] = 1
            h[14] = 0xD2.toByte(); h[15] = 0x04 // 1234 steps
            return h
        }

        /** Frame 0x50: three slots of 10, 20 and 30 steps (u16 value, u16 flag 0x08F0). */
        fun stepBlock(): ByteArray {
            val body = listOf(10, 20, 30).flatMap { listOf(it, 0, 0xF0, 0x08) }
            val length = body.size + 5
            return (listOf(0x50, length, 0, 0, 0) + body).map { it.toByte() }.toByteArray()
        }
    }
}

/** A block whose checksum does not match is not confirmed to the watch, so the watch sends it again: nothing is lost. */
class LifeLogDamagedBlockTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(90)

    private val savedQueue = WatchLink.queue
    private val reader get() = WatchLink.transfers.lifeLog
    private val savedStall = reader.stallMs

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        singleSetup.busy = { false }
        singleSetup.reset()
        singleSetup.onWatchSetupDone()
        reader.stallMs = 500
        TestLog.clear()
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        reader.stallMs = savedStall
        WatchLink.queue = savedQueue
        singleSetup.reset()
    }

    private fun assertFull(data: org.avmedia.gshockapi.model.StepCounterData, lines: List<String>) {
        assertNotNull("decoded: $lines", data.h5600)
        assertEquals(1234, data.currentDaySteps)
        assertEquals("the three slots of block 0x50", listOf(10, 20, 30), data.hourlyIntervals.map { it.steps })
    }

    /** A damaged header ends the read (its next attempt in the same read did not work on the watch); the next read gets it whole. */
    @Test fun aDamagedHeaderIsNotConfirmedAndTheNextReadGetsItWhole() = runBlocking {
        val watch = ResendingWatch { index, send -> index == 0x00 && send == 1 }
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        val first = withTimeout(60_000) { H5600HealthIO.request(peek = true) }
        val lines = TestLog.recentEvents()
        assertNull(first.h5600)
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog block 0x00 not confirmed: LifeLog chunk 1 checksum mismatch") })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog attempt 1 of 3 failed: LifeLog chunk 1 checksum mismatch") })
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog read ended: a damaged block before any was confirmed, no further attempt in this read") })
        assertEquals(lines.toString(), 1, lines.count { it.contains("LifeLog read starts") })
        assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("LifeLog chunk 1 checksum mismatch"))

        val second = withTimeout(60_000) { H5600HealthIO.request(peek = true) }
        assertFull(second, TestLog.recentEvents())
        assertNull(H5600HealthIO.lastError)
    }

    /** A later block: the read keeps what came before it, the block stays on the watch and comes whole at the next read. */
    @Test fun aDamagedLaterBlockStaysOnTheWatchAndComesWholeAtTheNextRead() = runBlocking {
        val watch = ResendingWatch { index, send -> index == 0x50 && send == 1 }
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        val first = withTimeout(60_000) { H5600HealthIO.request(peek = true) }
        val lines = TestLog.recentEvents()
        assertEquals("the confirmed header is kept: $lines", 1234, first.currentDaySteps)
        assertTrue("block 0x50 is not in the first read", first.hourlyIntervals.isEmpty())
        assertTrue(lines.toString(), lines.any { it.endsWith("LifeLog block 0x50 not confirmed: LifeLog chunk 2 checksum mismatch") })
        assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("arrived damaged"))

        val second = withTimeout(60_000) { H5600HealthIO.request(peek = true) }
        assertFull(second, TestLog.recentEvents())
    }

    @Test fun aDamagedBlockFailsTheReadWithTheReasonAfterOneTry() = runBlocking {
        val watch = ResendingWatch { index, _ -> index == 0x00 }
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        val data = withTimeout(60_000) { H5600HealthIO.request(peek = true) }
        val lines = TestLog.recentEvents()
        assertNull(data.h5600)
        assertEquals(lines.toString(), 1, lines.count { it.endsWith("LifeLog block 0x00 not confirmed: LifeLog chunk 1 checksum mismatch") })
        assertTrue(H5600HealthIO.lastError.orEmpty(), H5600HealthIO.lastError.orEmpty().contains("LifeLog chunk 1 checksum mismatch. Nothing of it was kept"))
    }
}
