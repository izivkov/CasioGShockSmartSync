package org.avmedia.gshockapi.io

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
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
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Made-up LifeLog blocks. */
private object Blocks {
    fun header(steps: Int, minute: Int = 0, day: Int = 27): ByteArray {
        val h = ByteArray(20)
        h[1] = 0x0F
        h[5] = 26; h[6] = 11; h[7] = day.toByte(); h[8] = 12; h[9] = minute.toByte()
        h[14] = (steps and 0xFF).toByte(); h[15] = (steps shr 8).toByte()
        return h
    }

    fun frame(tag: Int, body: ByteArray): ByteArray =
        ByteBuffer.allocate(5 + body.size).order(ByteOrder.LITTLE_ENDIAN).put(tag.toByte()).putInt(5 + body.size).put(body).array()

    /** 5-minute slots, newest first (0x50 steps, 0x51 kcal x 128). */
    fun slots(tag: Int, vararg values: Int): ByteArray =
        frame(tag, ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { b -> values.forEach { b.putShort(it.toShort()).putShort(0x08F0) } }.array())

    /** A night of 22:30 to 05:30 UTC and its stages: light, deep after an hour. */
    fun night(): ByteArray = frame(0x5A, ByteArray(55) { 0xFE.toByte() }.also {
        it[0] = 0x26; it[1] = 0x11; it[2] = 0x26; it[3] = 0; it[30] = 80; it[48] = 22; it[49] = 30; it[50] = 5; it[51] = 30
    })

    fun stages(deepAfterHours: Int = 1): ByteArray = frame(0x53, ByteBuffer.allocate(2016).order(ByteOrder.LITTLE_ENDIAN).also { b ->
        byteArrayOf(0x26, 0x11, 0x26, 0x22, 0x30, 0).forEach { b.put(it) }
        for (i in 0 until 250) {
            b.putInt(8 + i * 8, if (i < 2) i * 3600 * deepAfterHours else -2)
            b.putInt(12 + i * 8, if (i == 0) -5 else -6)
        }
    }.array())
}

/**
 * A watch that sends [blocks] in order and never again once the phone confirmed one, but for the header. [after] runs when
 * it got a confirm; false: it sends nothing more. [half]: of this block only the first fragment goes out, then [after] runs.
 */
private class ForgettingWatch(var blocks: Map<Int, ByteArray>, val confirmed: MutableSet<Int>, val half: Int? = null, val after: (Int) -> Boolean = { true }) : WatchTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val log = CopyOnWriteArrayList<String>()
    private var queue = listOf<Int>()
    @Volatile private var sixSeen = 0

    private fun later(block: () -> Unit) { scope.launch { delay(5); block() } }
    private fun hex(b: List<Int>) = b.joinToString(" ") { "%02X".format(it) }
    private fun convoy(b: List<Int>) = H5600HealthIO.onConvoy(hex(b))
    private fun drsp(vararg b: Int) = H5600HealthIO.onDrsp(hex(b.toList()))
    private fun frame(kind: Int, index: Int) = blocks.getValue(index).size.let { n -> drsp(kind, 0x2E, index, n and 0xFF, (n shr 8) and 0xFF, 0) }

    private fun send(index: Int) {
        val wire = blocks.getValue(index).toList().chunked(512).flatMap { chunk ->
            val air = ByteArray(chunk.size) { (chunk[it].toInt() xor 0xFF).toByte() }
            val crc = WorkoutCodec.crc16Kermit(air)
            air.map { it.toInt() and 0xFF } + listOf(crc and 0xFF, crc shr 8)
        }
        val parts = wire.chunked(19)
        if (index == half) { convoy(listOf(0x05) + parts.first()); after(index); return }
        parts.forEach { convoy(listOf(0x05) + it) }
        frame(0x07, index)
    }

    override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean {
        delay(5)
        val f = frame.map { it.toInt() and 0xFF }
        when (channel) {
            WatchChannel.READ_REQUEST -> later {
                val a = hex(if (f[0] == 0x28) listOf(0x28, 0x06, 0x18, 0, 0, 0xFA, 0, 0, 0, 0) else listOf(f[0], 0x40, 0x1F) + List(17) { 0 })
                WatchLink.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, a)
                if (H5600HealthIO.isAwaitingSetupReply()) H5600HealthIO.onStatus(a)
            }
            WatchChannel.DATA_REQUEST -> when {
                f[0] == 0x00 && f[1] == 0x2E && f[2] == 0xFF -> if (sixSeen >= 2) {
                    sixSeen = 0
                    queue = blocks.keys.filter { it == 0 || it !in confirmed }
                    later { frame(0x00, queue.first()) }
                }
                f[0] == 0x00 && f[1] == 0x2E -> later { send(f[2]) }
                f[0] == 0x07 && f[1] == 0x2E -> {
                    log += "confirm %02X".format(f[2])
                    later {
                        confirmed += f[2]
                        if (!after(f[2])) return@later
                        val next = queue.dropWhile { it != f[2] }.drop(1).firstOrNull()
                        if (next != null) frame(0x00, next) else drsp(0x04, 0x2E, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF)
                    }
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
}

/** The watch does not send a confirmed block again: whatever ends the read, it reaches the caller or the app's keeper, once. */
class LifeLogKeptTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(90)

    private class Keeper : LifeLogKeeper {
        val records = LinkedHashMap<String, ByteArray>()
        val left = CopyOnWriteArrayList<StepCounterData>()
        var onBlock: () -> Unit = {}
        override fun confirmed(watch: String, read: String, record: ByteArray) {
            records[read] = (records[read] ?: ByteArray(0)) + record
            onBlock()
        }
        override fun notGiven(watch: String, read: String, data: StepCounterData) { left += data }
    }

    private val keeper = Keeper()
    private val savedQueue = WatchLink.queue
    private val confirmed: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val blocks = linkedMapOf(
        0x00 to Blocks.header(1234), 0x50 to Blocks.slots(0x50, 30, 20, 10), 0x51 to Blocks.slots(0x51, 256, 128, 128),
        0x52 to Blocks.slots(0x52, 61, 62),
    )

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        singleSetup.busy = { false }
        singleSetup.reset()
        singleSetup.onWatchSetupDone()
        LifeLogKept.keeper = keeper
        TestLog.clear()
    }

    @After fun restore() {
        LifeLogKept.keeper = null
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        WatchLink.queue = savedQueue
        WatchLink.link.jobs.detach("test")
        singleSetup.reset()
    }

    /** The link drops as Android reports it; then a new one is up. */
    private fun drop(): Boolean {
        WatchLink.link.onGattLost()
        WatchLink.link.jobs.detach("test")
        singleSetup.onWatchSetupDone()
        return false
    }

    private fun on(watch: ForgettingWatch) = watch.also { WatchLink.queue = WatchQueue(transport = it, readTimeoutMs = 2_000) }

    private fun steps(d: StepCounterData) = d.hourlyByHour.sumOf { it ?: 0 }
    private fun kcal(d: StepCounterData) = d.h5600!!.hourlyKcal.sumOf { it ?: 0 }

    private suspend fun left(): StepCounterData {
        withTimeout(20_000) { while (keeper.left.isEmpty()) delay(10) }
        delay(100)
        return keeper.left.single()
    }

    @Test fun aDropBetweenTwoBlocksKeepsTheConfirmedOnesAndTheNextReadBringsTheRestOnce() = runBlocking {
        on(ForgettingWatch(blocks, confirmed) { if (it == 0x50) drop() else true })
        assertNull("the caller hears of the drop", withTimeout(30_000) { H5600HealthIO.request() }.h5600)
        val first = left()
        assertEquals(1234, first.currentDaySteps)
        assertEquals(60, steps(first))
        assertEquals(0, kcal(first))
        assertTrue(first.stoppedEarly)
        assertEquals("the same from the records", 60, steps(LifeLogKept.decode(keeper.records.getValue(first.keptAs!!))!!))

        on(ForgettingWatch(blocks, confirmed))
        val second = withTimeout(30_000) { H5600HealthIO.request() }
        assertFalse(second.stoppedEarly)
        val joined = H5600HealthDecoder.joined(second, listOf(first.raw!!))
        assertEquals("the watch does not send the steps again", 0, steps(joined))
        assertEquals(4, kcal(joined))
        assertEquals(2, joined.h5600!!.heartRateSlots.size)
        assertEquals("a read its caller got is not kept twice", 1, keeper.left.size)
    }

    @Test fun aDropInTheMiddleOfABlockKeepsNothingOfThatBlock() = runBlocking {
        on(ForgettingWatch(blocks, confirmed, half = 0x51) { if (it == 0x51) drop() else true })
        assertNull(withTimeout(30_000) { H5600HealthIO.request() }.h5600)
        val first = left()
        assertEquals(60, steps(first))
        assertTrue(first.h5600!!.hourlyKcal.all { it == null })

        on(ForgettingWatch(blocks, confirmed))
        assertEquals("whole at the next read", 4, kcal(withTimeout(30_000) { H5600HealthIO.request() }))
    }

    /** The caller stops waiting (its page closed): the read goes on, and what it brings is not dropped. */
    @Test fun aCallerThatStopsWaitingLosesNothing() = runBlocking {
        lateinit var read: kotlinx.coroutines.Deferred<StepCounterData>
        on(ForgettingWatch(blocks, confirmed) { if (it == 0x50) read.cancel(); true })
        read = async(Dispatchers.Default) { H5600HealthIO.request() }
        read.join()
        val all = left()
        assertEquals(60, steps(all))
        assertEquals(4, kcal(all))
        assertFalse("it came to its end", all.stoppedEarly)
    }

    /** The read's job itself is cancelled (the link is closed). */
    @Test fun aCancelledJobKeepsItsConfirmedBlocks() = runBlocking {
        on(ForgettingWatch(blocks, confirmed) { if (it == 0x51) { WatchLink.link.jobs.endAll("test"); false } else true })
        assertNull(withTimeout(30_000) { H5600HealthIO.request() }.h5600)
        val kept = left()
        assertEquals(60, steps(kept))
        assertEquals(4, kcal(kept))
        assertTrue(kept.h5600!!.heartRateSlots.isEmpty())
    }

    @Test fun aBlockIsKeptBeforeItIsConfirmedToTheWatch() = runBlocking {
        val watch = on(ForgettingWatch(blocks, confirmed))
        keeper.onBlock = { watch.log += "kept" }
        val data = withTimeout(30_000) { H5600HealthIO.request() }
        assertEquals("the last one: its END", listOf("kept", "confirm 00", "kept", "confirm 50", "kept", "confirm 51", "kept", "confirm 52", "kept"), watch.log)
        val records = keeper.records.getValue(data.keptAs!!)
        val again = LifeLogKept.decode(records)!!
        assertEquals(data.h5600, again.h5600)
        assertEquals(data.hourlyByHour, again.hourlyByHour)
        assertFalse("it came to its end", again.stoppedEarly)
        val open = records.copyOf(records.size - LifeLogKept.end().size)
        assertTrue(LifeLogKept.decode(open)!!.stoppedEarly)
        assertNull("records of another form", LifeLogKept.decode(records.copyOf().also { it[5]++ }))
        // A process that ended while it wrote the last block: the blocks before it.
        val torn = LifeLogKept.decode(open.copyOf(open.size - 3))!!
        assertEquals(60, steps(torn))
        assertTrue(torn.h5600!!.heartRateSlots.isEmpty())
        assertNull("no header, no read", LifeLogKept.decode(records.copyOf(20)))
        assertTrue(keeper.left.isEmpty())
    }

    /** A keeper that fails (a full disk) does not stop the read. */
    @Test fun aKeeperThatFailsDoesNotStopTheRead() = runBlocking {
        keeper.onBlock = { error("disk full") }
        on(ForgettingWatch(blocks, confirmed))
        assertEquals(60, steps(withTimeout(30_000) { H5600HealthIO.request() }))
    }

    private fun decode(vararg b: ByteArray, tags: List<Int>): StepCounterData {
        val air = b.map { x ->
            val inv = ByteArray(x.size) { (x[it].toInt() xor 0xFF).toByte() }
            inv.toList().chunked(512).map { c ->
                val crc = WorkoutCodec.crc16Kermit(c.toByteArray())
                c.toByteArray() + byteArrayOf(crc.toByte(), (crc shr 8).toByte())
            }.fold(byteArrayOf(5)) { x1, y -> x1 + y }
        }
        val announced = linkedMapOf(0 to 20).also { m -> tags.forEachIndexed { i, t -> m[t] = b[i + 1].size } }
        assertNull(H5600HealthDecoder.checksumFailure(air, announced))
        return H5600HealthDecoder.decodeEach(air, announced, ZoneOffset.UTC)!!
    }

    /** The confirm did not reach the watch: it sends the block again, now with the slot after it. */
    @Test fun slotsSentAgainCountOnce() {
        val first = decode(Blocks.header(1234), Blocks.slots(0x50, 30, 20, 10), Blocks.slots(0x51, 256, 128, 128), tags = listOf(0x50, 0x51))
        val second = decode(Blocks.header(1239, minute = 6), Blocks.slots(0x50, 5, 30, 20, 10), Blocks.slots(0x51, 384, 256, 128, 128), tags = listOf(0x50, 0x51))
        assertEquals(65, steps(second))
        val joined = H5600HealthDecoder.joined(second, listOf(first.raw!!), ZoneOffset.UTC)
        assertEquals(5, steps(joined))
        assertEquals(3, kcal(joined))
        assertEquals(1239, joined.currentDaySteps)
        assertEquals("nothing earlier, nothing changed", second, H5600HealthDecoder.joined(second, emptyList(), ZoneOffset.UTC))
    }

    /** The stages came before the drop, the night's times after it. */
    @Test fun aNightWhoseSectionsCameInTwoReadsIsWhole() {
        val first = decode(Blocks.header(10), Blocks.stages(), tags = listOf(0x53))
        assertTrue("stages without their night have no time", first.h5600!!.sleep!!.stagesByNight.isEmpty())
        val second = decode(Blocks.header(20, minute = 5), Blocks.night(), tags = listOf(0x5A))
        val sleep = H5600HealthDecoder.joined(second, listOf(first.raw!!), ZoneOffset.UTC).h5600!!.sleep!!
        val whole = decode(Blocks.header(20, minute = 5), Blocks.stages(), Blocks.night(), tags = listOf(0x53, 0x5A)).h5600!!.sleep!!
        assertEquals(whole, sleep)
        assertEquals(listOf("light", "deep"), sleep.stagesByNight.getValue(LocalDate.of(2026, 11, 27)).map { it.stage })
        assertEquals(LocalDateTime.of(2026, 11, 26, 22, 30), sleep.stagesStart)
    }

    /** Stages of another night, or that may be: the night stays without. */
    @Test fun aNightNeverGetsTheStagesOfAnother() {
        val night = decode(Blocks.header(20), Blocks.night(), tags = listOf(0x5A))
        fun stagesFrom(vararg earlier: StepCounterData) =
            H5600HealthDecoder.joined(night, earlier.map { it.raw!! }, ZoneOffset.UTC).h5600!!.sleep!!.stagesByNight
        val stages = decode(Blocks.header(10), Blocks.stages(), tags = listOf(0x53))
        val steps = decode(Blocks.header(15), Blocks.slots(0x50, 5), tags = listOf(0x50))
        assertEquals("a read without sleep between them", 1, stagesFrom(stages, steps).size)
        assertTrue("longer than the night", stagesFrom(decode(Blocks.header(10), Blocks.stages(8), tags = listOf(0x53))).isEmpty())
        assertTrue("two days old", stagesFrom(decode(Blocks.header(10, day = 25), Blocks.stages(), tags = listOf(0x53))).isEmpty())
        assertTrue("they had their night", stagesFrom(decode(Blocks.header(10), Blocks.stages(), Blocks.night(), tags = listOf(0x53, 0x5A))).isEmpty())
        val other = decode(Blocks.header(15), Blocks.stages(8), tags = listOf(0x53))
        assertTrue("only the newest", stagesFrom(stages, other).isEmpty())
    }

    /** One section that cannot be decoded costs that section only. */
    @Test fun aSectionThatThrowsIsLeftOutAlone() {
        val got = H5600HealthDecoder.eachSection(linkedSetOf(0x50, 0x53, 0x5A)) { without -> if (0x53 !in without) error("bad") else setOf(0x50, 0x53, 0x5A) - without }
        assertEquals(setOf(0x50, 0x5A), got)
        assertNotNull(TestLog.recentEvents().firstOrNull { it.endsWith("LifeLog: sections left out, they cannot be decoded: 53") })
    }
}
