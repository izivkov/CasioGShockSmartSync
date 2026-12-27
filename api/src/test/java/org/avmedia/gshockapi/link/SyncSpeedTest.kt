package org.avmedia.gshockapi.link

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A sync on a link that costs what the watch's connection interval costs: each request waits for the next connection event
 * and its answer for one more. The fake reports the interval in real ms (390 ms long, 15 ms short, 100 ms power saving)
 * and runs ten times faster. The sync is the burst a phone logged at a connection: four readers at once, with
 * 0x13, 0x50, 0x15, 0x16, 0x41, 0x4F and 0x51 asked for more than once.
 */
class SyncSpeedTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() = scope.cancel()

    /** The radio of one watch: the interval it runs at, what the phone asked, how many requests went out per frame. */
    private class IntervalGatt(private val scope: CoroutineScope, private val followsAsks: Boolean) : LinkGatt {
        @Volatile var intervalMs = LONG_MS
        lateinit var link: WatchLink
        val asks = CopyOnWriteArrayList<Boolean>()
        val requests = ConcurrentHashMap<String, AtomicInteger>()
        val writes = CopyOnWriteArrayList<String>()
        val values = ConcurrentHashMap<Int, String>()

        private suspend fun event() = delay((intervalMs / SCALE).toLong().coerceAtLeast(1L))

        override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean {
            event()
            val code = frame[0].toInt() and 0xFF
            val hex = frame.joinToString(" ") { "%02X".format(it) }
            if (channel == WatchChannel.READ_REQUEST) {
                requests.getOrPut(hex) { AtomicInteger() }.incrementAndGet()
                scope.launch {
                    event()
                    // The request's bytes, then the value, as long as a real answer: a short or other one would keep the frame sequencer waiting for the rest.
                    val payload = (values[code] ?: "01 02 03").split(" ")
                    deliver(link, "0x$hex " + (payload + List((16 - payload.size).coerceAtLeast(0)) { "00" }).joinToString(" "))
                }
            } else {
                writes += hex
                if (frame.size > 1) values[code] = frame.drop(1).joinToString(" ") { "%02X".format(it) }
            }
            return true
        }

        override fun requestConnectionSpeed(fast: Boolean): Boolean {
            asks += fast
            if (followsAsks) scope.launch {
                // The new parameters apply some connection events later.
                repeat(6) { event() }
                intervalMs = if (fast) SHORT_MS else POWER_SAVING_MS
            }
            return true
        }

        override fun connectionIntervalMs(): Double = intervalMs

        fun duplicates(): Map<String, Int> = requests.filterValues { it.get() > 1 }.mapValues { it.value.get() }

        fun total(): Int = requests.values.sumOf { it.get() }
    }

    private suspend fun link(followsAsks: Boolean): Pair<WatchLink, IntervalGatt> {
        val gatt = IntervalGatt(scope, followsAsks)
        val link = testLinks().open("AB:00:00:00:00:0" + (if (followsAsks) 1 else 2), gatt)
        gatt.link = link
        check(link.onGattReady().await().ok)
        // The watch's own setup is done: the connection setup's hold ends with it.
        link.connection.keepAlive.onSetup("47 01")
        // The setup's own stretch ends first: the sync starts on the watch's long interval, as from idle.
        waitUntil("the setup's stretch ended", ms = 5_000) { !link.fast.held }
        gatt.asks.clear()
        gatt.intervalMs = LONG_MS
        return link to gatt
    }

    /** The readers of one sync, as logged: the connection's reads, the alarms, the decoded features and the raw table. */
    private val readers = listOf(
        listOf(0x45, 0x13, 0x51, 0x41, 0x4F, 0x13, 0x50, 0x43),
        listOf(0x50, 0x15, 0x16, 0x13),
        listOf(0x51, 0x41, 0x4F, 0x13, 0x43, 0x45, 0x50, 0x42, 0x3D, 0x53),
        listOf(0x50, 0x15, 0x16, 0x50, 0x15, 0x16),
    )

    private suspend fun sync(link: WatchLink, fresh: Boolean): Long {
        val start = System.nanoTime()
        coroutinesOf(link, fresh).awaitAll()
        return (System.nanoTime() - start) / 1_000_000L
    }

    private fun coroutinesOf(link: WatchLink, fresh: Boolean) = readers.mapIndexed { i, codes ->
        scope.async {
            delay(i * 5L)
            for (code in codes) {
                val frame = link.rawSettings.read(org.avmedia.gshockapi.io.LinkRawSettings.requestFor(code), 5_000, fresh = fresh).frame
                check(frame != null && (frame[0].toInt() and 0xFF) == code) { "no answer to 0x%02X".format(code) }
            }
        }
    }

    @Test fun aSyncAsksEachFrameOnceOnTheShortInterval() = runBlocking {
        // Before: every reader its own request, on the watch's long interval.
        val (slowLink, slow) = link(followsAsks = false)
        val beforeMs = sync(slowLink, fresh = true)
        val before = slow.total()

        // After: the short interval held for the sync, and each frame asked once.
        val (fastLink, fast) = link(followsAsks = true)
        val afterMs = sync(fastLink, fresh = false)
        val after = fast.total()
        val unique = readers.flatten().toSet().size

        println("Sync before: $before reads in ${beforeMs * SCALE.toLong()} ms (real time); after: $after reads in ${afterMs * SCALE.toLong()} ms")
        assertEquals("no frame asked twice: ${fast.duplicates()}", emptyMap<String, Int>(), fast.duplicates())
        assertEquals(unique, after)
        assertTrue("several frames asked more than once before", before > after)
        assertTrue("the sync is at least 3 times faster ($beforeMs ms before, $afterMs ms after)", afterMs * 3 < beforeMs)
        assertEquals("the short interval asked once", listOf(true), fast.asks.toList())

        // The link is let back after the grace with nothing asked: the watch goes back to its own interval itself.
        waitUntil("the link let back", ms = 5_000) { !fastLink.fast.held }
        assertEquals(listOf(true), fast.asks.toList())
        val burst = fastLink.fast.last!!
        assertEquals(unique, burst.reads)
        assertEquals(readers.flatten().size - unique, burst.saved)
    }

    @Test fun aWriteMakesTheKeptAnswerOld() = runBlocking {
        val (link, gatt) = link(followsAsks = true)
        val raw = link.rawSettings
        gatt.values[0x13] = "05 00 00"
        assertEquals("13 05 00 00", hex(raw.readFrame(0x13)).take(11))
        assertEquals("13 05 00 00", hex(raw.readFrame(0x13)).take(11))
        assertEquals("the second read took the first answer", 1, gatt.requests["13"]!!.get())

        // A checked write: its own fresh read, the write, the fresh read-back.
        val result = raw.modifySafe(0x13, setOf(1)) { it.also { f -> f[1] = 0x07 } }
        assertTrue(result.toString(), result is org.avmedia.gshockapi.io.SettingWriteResult.Done)
        assertEquals(3, gatt.requests["13"]!!.get())
        // After the write: the read-back's answer (newer than the write), never the one before it.
        assertEquals("13 07 00 00", hex(raw.readFrame(0x13)).take(11))

        // A write of the same code by another path: its kept answer is old.
        link.command(org.avmedia.gshockapi.ble.GetSetMode.SET, byteArrayOf(0x13, 0x09, 0x00, 0x00)).await()
        assertEquals("13 09 00 00", hex(raw.readFrame(0x13)).take(11))
        assertEquals(4, gatt.requests["13"]!!.get())
    }

    /** The connection setup writes the time and its own frames (39, 3A) between reads: they leave other codes' answers good. */
    @Test fun aCommandWriteMakesOnlyItsOwnCodeOld() = runBlocking {
        val (link, gatt) = link(followsAsks = true)
        val raw = link.rawSettings
        gatt.values[0x13] = "05 00 00"
        gatt.values[0x1E] = "00 01 00"
        raw.readFrame(0x13)
        raw.readFrame(0x1E)
        link.command(org.avmedia.gshockapi.ble.GetSetMode.SET, byteArrayOf(0x39, 0x01)).await()
        link.command(org.avmedia.gshockapi.ble.GetSetMode.SET, byteArrayOf(0x09, 0xEA.toByte(), 0x07, 12, 3)).await()
        raw.readFrame(0x13)
        assertEquals("the setup's writes leave 0x13 as read", 1, gatt.requests["13"]!!.get())
        // Home city, DST and world time are tied: a write of 1F makes 1E old too.
        link.command(org.avmedia.gshockapi.ble.GetSetMode.SET, byteArrayOf(0x1F, 0x00)).await()
        raw.readFrame(0x1E)
        assertEquals(2, gatt.requests["1E"]!!.get())
        raw.readFrame(0x13)
        assertEquals(1, gatt.requests["13"]!!.get())
    }

    @Test fun aFrameTheWatchSentByItselfMakesTheKeptAnswerOld() = runBlocking {
        val (link, gatt) = link(followsAsks = true)
        val raw = link.rawSettings
        raw.readFrame(0x51)
        deliver(link, "0x51 09 09")
        raw.readFrame(0x51)
        assertEquals(2, gatt.requests["51"]!!.get())
    }

    @Test fun answersAreKeptOnlyForAShortTimeOutsideASync() = runBlocking {
        val (link, gatt) = link(followsAsks = true)
        val raw = link.rawSettings
        var now = 1_000_000L
        raw.clock = { now }
        raw.readFrame(0x41)
        waitUntil("the stretch ended", ms = 5_000) { !link.fast.held }
        now += org.avmedia.gshockapi.io.LinkRawSettings.RECENT_MS + 1
        raw.readFrame(0x41)
        assertEquals(2, gatt.requests["41"]!!.get())
    }

    @Test fun theHoldIsCountedAndLetBackOnce() = runBlocking {
        val gatt = IntervalGatt(scope, followsAsks = false)
        gatt.intervalMs = 15.0
        val lines = CopyOnWriteArrayList<String>()
        val hold = LinkSpeedHold({ gatt }, scope, graceMs = 100, log = { lines += it })
        hold.acquire("time sync")
        hold.acquire("settings read")
        hold.release()
        delay(200)
        assertEquals("one holder left: still high", listOf(true), gatt.asks.toList())
        hold.release()
        delay(50)
        // Back within the grace: the same stretch, nothing asked.
        hold.acquire("settings read")
        hold.release()
        delay(300)
        // Let back with nothing asked: a power-saving ask would make the next short ask wait.
        assertEquals(listOf(true), gatt.asks.toList())
        assertTrue(lines.toString(), lines.any { it.startsWith("Link sync (time sync)") })

        // The next stretch asks again; let back, still nothing asked.
        hold.acquire("settings read")
        gatt.intervalMs = 390.0
        hold.release()
        delay(300)
        assertEquals(listOf(true, true), gatt.asks.toList())
        assertTrue(lines.last { it.startsWith("Link:") }.contains("nothing asked"))
    }

    private fun hex(b: ByteArray?): String = b?.joinToString(" ") { "%02X".format(it) } ?: "null"

    private companion object {
        const val LONG_MS = 390.0
        const val SHORT_MS = 15.0
        const val POWER_SAVING_MS = 100.0
        const val SCALE = 10.0
    }
}
