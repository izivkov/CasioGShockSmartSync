package org.avmedia.gshockapi.io

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.GlobalScope
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WatchLink
import org.avmedia.gshockapi.casio.WatchQueue
import org.avmedia.gshockapi.casio.WatchTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A fake wire. [onRequest] plays the watch: it calls [RawSettingIO.offer] the way MessageDispatcher does for every notification. */
class FakeSettingLink : SettingLink {
    val requests = ArrayList<List<Int>>()
    val packets = ArrayList<List<Int>>()
    val checked = ArrayList<List<Int>>()
    var onRequest: (ByteArray) -> Unit = {}
    var onChecked: (ByteArray) -> Unit = {}
    var confirm = true

    override fun sendRequest(bytes: ByteArray) {
        requests += bytes.map { it.toInt() and 0xFF }
        onRequest(bytes)
    }

    override fun sendPacket(packet: IntArray) {
        packets += packet.toList()
    }

    /** The GATT status of a write this fake refuses (with [confirm] false); null: no write result came. */
    var status: Int? = null

    override suspend fun sendChecked(bytes: ByteArray): Boolean {
        checked += bytes.map { it.toInt() and 0xFF }
        onChecked(bytes)
        return confirm
    }

    override suspend fun sendWrite(bytes: ByteArray): org.avmedia.gshockapi.casio.WriteResult =
        org.avmedia.gshockapi.casio.WriteResult(sendChecked(bytes), status)
}

/** The one settings reader: moved from the app's RawWatchRequestTest (same bytes, same outcomes), plus the single write path. */
class RawSettingIOTest {
    private val link = FakeSettingLink()

    @Before fun install() {
        RawSettingIO.link = link
        RawSettingIO.settleMs = 0
    }

    @After fun release() {
        RawSettingIO.link = RawSettingIO.linkWire
        RawSettingIO.settleMs = 1_000L
    }

    /** The notifications that [offer] did not take: what MessageDispatcher hands to the library. */
    private val passedOn = ArrayList<String>()

    private fun notify(data: String): Boolean = RawSettingIO.offer(data).also { if (!it) passedOn += data }

    @Test fun aFreshReadNeverJoinsARequestAlreadyAskedFor() = runBlocking {
        val first = async { RawSettingIO.read(byteArrayOf(0x50), 2_000) }
        while (link.requests.isEmpty()) delay(5)
        val joined = async { RawSettingIO.read(byteArrayOf(0x50), 2_000) }
        val fresh = async { RawSettingIO.read(byteArrayOf(0x50), 2_000, fresh = true) }
        delay(100)
        assertEquals("the fresh read waits for its own request", 1, link.requests.size)
        // The answer to the first request (as it was before a write): the joined read takes it, the fresh one does not.
        notify("0x50 01 02")
        assertArrayEquals(byteArrayOf(0x50, 1, 2), first.await().frame)
        assertArrayEquals(byteArrayOf(0x50, 1, 2), joined.await().frame)
        while (link.requests.size < 2) delay(5)
        notify("0x50 03 04")
        assertArrayEquals(byteArrayOf(0x50, 3, 4), fresh.await().frame)
    }

    @Test fun theCheckedWriterReadsFresh() = runBlocking {
        val first = async { RawSettingIO.read(byteArrayOf(0x50), 2_000) }
        while (link.requests.isEmpty()) delay(5)
        val write = async { RawSettingIO.modifySafe(0x50, setOf(2)) { f -> f.also { it[2] = 9 } } }
        delay(100)
        assertEquals(1, link.requests.size)
        notify("0x50 01 02")
        first.await()
        while (link.requests.size < 2) delay(5)
        link.onRequest = { notify("0x50 03 09") }
        notify("0x50 03 04")
        write.await()
        assertEquals("written from the fresh frame, not the earlier answer", listOf(0x50, 3, 9), link.checked.single())
    }

    @Test fun aTransferInTheMiddleOfAReadStillGetsItsNotifications() = runBlocking {
        link.onRequest = {
            // The transfer's DRSP and CONVOY notifications arrive while the read waits; the answer comes between them.
            notify("0x00 2E 01 10 00 00")
            notify("0x05 AA BB")
            notify("0x41 01 02 03")
            notify("0x05 CC DD")
        }
        val reply = RawSettingIO.read(byteArrayOf(0x41), 2_000)
        assertArrayEquals(byteArrayOf(0x41, 1, 2, 3), reply.frame)
        assertEquals(listOf("0x00 2E 01 10 00 00", "0x05 AA BB", "0x05 CC DD"), passedOn)
    }

    @Test fun aRequestOfSeveralBytesIsSentWhole() = runBlocking {
        link.onRequest = { notify("0x54 01 40 0A E8 03"); notify("0x05 AA") }
        val reply = RawSettingIO.read(byteArrayOf(0x54, 0, 1, 0x40, 0), 2_000)
        assertEquals(listOf(listOf(0x54, 0, 1, 0x40, 0)), link.requests)
        assertArrayEquals(byteArrayOf(0x54, 1, 0x40, 0x0A, 0xE8.toByte(), 3), reply.frame)
        assertEquals(listOf("0x05 AA"), passedOn)
    }

    @Test fun theNotificationManagerIsAskedAs3D30() = runBlocking {
        link.onRequest = { notify("0x3D 30 00 02") }
        RawSettingIO.read(RawSettingIO.requestFor(0x3D), 2_000)
        assertEquals(listOf(listOf(0x3D, 0x30)), link.requests)
    }

    @Test fun theErrorAnswerForTheCodeIsAFailureAndNothingIsPassedOn() = runBlocking {
        link.onRequest = { assertTrue(notify("0xFF 41")); assertTrue(notify("0xFF 99")) }
        val reply = RawSettingIO.read(byteArrayOf(0x41), 2_000)
        assertNull(reply.frame)
        assertTrue(reply.failure!!, reply.failure!!.contains("refused"))
        assertEquals(emptyList<String>(), passedOn)
    }

    @Test fun aNotificationWhenNoReadWaitsGoesToTheLibrary() = runBlocking {
        RawSettingIO.read(byteArrayOf(0x41), 300)
        assertFalse(RawSettingIO.offer("0x05 11"))
        assertFalse(RawSettingIO.offer("0x41 01 02"))
        assertFalse(RawSettingIO.offer("0xFF 41"))
    }

    /** The real wire: the single link's queue with a fake watch that answers `0x11` once [answer] completed. */
    private fun realWire(sent: MutableList<String>, answer: CompletableDeferred<Unit>) {
        RawSettingIO.link = RawSettingIO.linkWire
        WatchLink.queue = WatchQueue(
            transport = WatchTransport { _: WatchChannel, f: ByteArray ->
                sent += "%02X".format(f[0])
                if (f[0] == 0x11.toByte()) GlobalScope.launch {
                    answer.await()
                    val hex = "0x11 00 00 00 06 00 00 00 00 00"
                    WatchLink.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, hex)
                    RawSettingIO.offer(hex)
                }
                true
            },
            readTimeoutMs = 3_000,
        )
    }

    /** Before the job queue a read during a transfer failed at once ("busy"); now it goes at the transfer's next boundary. */
    @Test fun aReadDuringATransferGoesAtItsNextBoundary() = runBlocking {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val savedQueue = WatchLink.queue
        realWire(sent, CompletableDeferred(Unit))
        try {
            val boundary = CompletableDeferred<Unit>()
            val transfer = WatchLink.transfer("test transfer", 10_000) {
                exchange(GetSetMode.CONVOY, byteArrayOf(0x05, 0x01))
                boundary.await()
                yieldPoint()
                exchange(GetSetMode.CONVOY, byteArrayOf(0x05, 0x02))
            }
            while (sent.isEmpty()) delay(10)
            val read = async { RawSettingIO.read(byteArrayOf(0x11), 3_000) }
            delay(300)
            assertEquals("nothing of the read while the transfer holds the link", listOf("05"), sent.toList())
            boundary.complete(Unit)
            val reply = read.await()
            assertTrue(reply.failure.orEmpty(), reply.frame != null)
            assertTrue(transfer.await().ok)
            assertEquals(listOf("05", "11", "05"), sent.toList())
        } finally {
            WatchLink.queue = savedQueue
        }
    }

    @Test fun aTransferWaitsForARunningRead() = runBlocking {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val savedQueue = WatchLink.queue
        val answer = CompletableDeferred<Unit>()
        realWire(sent, answer)
        try {
            val read = async { RawSettingIO.read(byteArrayOf(0x11), 3_000) }
            while (sent.isEmpty()) delay(10)
            val transfer = WatchLink.transfer("test transfer", 10_000) { exchange(GetSetMode.CONVOY, byteArrayOf(0x05, 0x01)) }
            delay(300)
            assertEquals("the transfer waits for the answer", listOf("11"), sent.toList())
            answer.complete(Unit)
            assertTrue(read.await().frame != null)
            assertTrue(transfer.await().ok)
            assertEquals(listOf("11", "05"), sent.toList())
        } finally {
            WatchLink.queue = savedQueue
        }
    }

    @Test fun anAnswerIsMatchedByTheCodeOnly() = runBlocking {
        fun offered(data: String): Boolean {
            var taken = false
            link.onRequest = { taken = RawSettingIO.offer(data) }
            // Fresh: each its own request (a read just after another of the same code takes its answer).
            runBlocking { RawSettingIO.read(byteArrayOf(0x41), 100, fresh = true) }
            return taken
        }
        assertTrue(offered("0x41 01"))
        assertTrue(offered("41 01"))
        assertFalse(offered("0x05 41"))
        assertFalse(offered("junk"))
    }

    @Test fun aReplyAfterFiveSecondsIsStillAccepted() = runBlocking {
        link.onRequest = { GlobalScope.launch { delay(5_000); notify("0x45 01 02 03 04 05 06 07 08 09") } }
        val reply = RawSettingIO.read(byteArrayOf(0x45))
        assertTrue(reply.failure, reply.frame != null)
        assertEquals(10, reply.frame!!.size)
    }

    @Test fun theReadWaitsTenSeconds() {
        assertEquals(10_000L, RawSettingIO.READ_TIMEOUT_MS)
    }

    @Test fun anFFAnswerIsAFailureCarryingItsStatus() = runBlocking {
        link.onRequest = { notify("0xFF 0A") }
        val reply = RawSettingIO.read(byteArrayOf(0x42), 2_000)
        assertNull(reply.frame)
        assertTrue(reply.failure!!, reply.failure!!.contains("status 0A"))
        assertEquals(0x0A, RawSettingIO.failureStatus(intArrayOf(0xFF, 0x42, 0x0A), 0x42))
        assertEquals(0x0A, RawSettingIO.failureStatus(intArrayOf(0xFF, 0x0A), 0x42))
    }

    @Test fun noAnswerAtAllIsReportedWithTheWaitingTime() = runBlocking {
        val reply = RawSettingIO.read(byteArrayOf(0x42), 300)
        assertNull(reply.frame)
        assertTrue(reply.failure!!.contains("did not answer"))
    }

    @Test fun anAnswerForAnotherItemOfTheSameCodeIsNotTaken() = runBlocking {
        link.onRequest = { notify("0x4E 02 AA"); notify("0x4E 01 BB") }
        val reply = RawSettingIO.read(byteArrayOf(0x4E, 1), 2_000) { it[1].toInt() == 1 }
        assertArrayEquals(byteArrayOf(0x4E, 1, 0xBB.toByte()), reply.frame)
    }

    @Test fun twoReadersOfTheSameRequestShareOneRequest() = runBlocking {
        val a = async { RawSettingIO.read(byteArrayOf(0x41), 1_500) }
        val b = async { RawSettingIO.read(byteArrayOf(0x41), 1_500) }
        while (link.requests.isEmpty()) delay(10)
        delay(50)
        assertTrue(RawSettingIO.offer("0x41 07 08"))
        assertArrayEquals(byteArrayOf(0x41, 7, 8), a.await().frame)
        assertArrayEquals(byteArrayOf(0x41, 7, 8), b.await().frame)
        assertEquals(1, link.requests.size)
    }

    // ---- the one write path ----

    /** A watch that keeps [value] and answers a read of its code with it; [keeps] false drops every write. */
    private fun watch(initial: ByteArray, keeps: Boolean = true): () -> ByteArray {
        var value = initial.copyOf()
        link.onRequest = { req -> if (req[0] == value[0]) notify(value.joinToString(" ", "0x") { "%02X".format(it) }) }
        link.onChecked = { frame -> if (keeps) value = frame.copyOf() }
        return { value }
    }

    private val face51 = byteArrayOf(0x51, 1, 2, 2, 2, 2)

    @Test fun aFaceWriteIsByteExactAndReadBack() = runBlocking {
        val value = watch(face51)
        val result = RawSettingIO.modifySafe(0x51, setOf(1)) { it.also { f -> f[1] = 2 } }
        assertEquals(SettingWriteResult.Done, result)
        assertEquals(listOf(listOf(0x51, 2, 2, 2, 2, 2)), link.checked)
        assertEquals("one read before, one read back", 2, link.requests.size)
        assertArrayEquals(byteArrayOf(0x51, 2, 2, 2, 2, 2), value())
    }

    @Test fun aFaceWriteTheWatchDoesNotKeepIsRefusedOnceWithoutARetry() = runBlocking {
        watch(face51, keeps = false)
        val result = RawSettingIO.modifySafe(0x51, setOf(1)) { it.also { f -> f[1] = 2 } }
        assertTrue(result is SettingWriteResult.Failed)
        assertEquals(1, link.checked.size)
    }

    @Test fun aChangeOutsideTheTouchedBytesIsRefusedBeforeTheWrite() = runBlocking {
        watch(face51)
        val result = RawSettingIO.modifySafe(0x51, setOf(1)) { it.also { f -> f[1] = 2; f[5] = 9 } }
        assertTrue(result is SettingWriteResult.Failed)
        assertTrue(link.checked.isEmpty())
    }

    /** No write result is no refusal: the read after it finds the value on the watch. */
    @Test fun aWriteWithoutWriteResultIsDecidedByTheReadBack() = runBlocking {
        watch(face51)
        link.confirm = false
        val result = RawSettingIO.modifySafe(0x51, setOf(1)) { it.also { f -> f[1] = 2 } }
        assertEquals(SettingWriteResult.Done, result)
    }

    @Test fun theSameCodeIsNeverChangedByTwoWritersAtOnce() = runBlocking {
        val value = watch(face51)
        val a = async { RawSettingIO.modifySafe(0x51, setOf(1)) { it.also { f -> f[1] = 2 } } }
        val b = async { RawSettingIO.modifySafe(0x51, setOf(2)) { it.also { f -> f[2] = 5 } } }
        a.await(); b.await()
        // the second change read what the first had written: both are in the watch
        assertArrayEquals(byteArrayOf(0x51, 2, 5, 2, 2, 2), value())
    }

    /** A wire whose requests the command table refuses ([refusal]), or that waits [queuedMs] in line before it sends. */
    private class CheckedLink(val refusal: String? = null, val queuedMs: Long = 0) : SettingLink by FakeSettingLink() {
        var onSentAnswer: () -> Unit = {}

        override suspend fun sendRequestChecked(bytes: ByteArray, onSent: () -> Boolean): String? {
            if (refusal != null) return refusal
            delay(queuedMs)
            if (onSent()) onSentAnswer()
            return null
        }
    }

    @Test fun aRequestTheTableRefusesEndsTheReadAtOnce() = runBlocking {
        RawSettingIO.link = CheckedLink(refusal = "code 0x4E needs 1..1 option bytes, got 0")
        val start = System.currentTimeMillis()
        val reply = RawSettingIO.read(byteArrayOf(0x4E), 2_000)
        assertNull(reply.frame)
        assertTrue(reply.failure!!, reply.failure!!.contains("option bytes"))
        assertTrue("ended before its timeout", System.currentTimeMillis() - start < 1_000)
    }

    @Test fun theWaitForTheAnswerStartsWhenTheRequestGoesOut() = runBlocking {
        // Queued 600 ms behind other jobs with a 400 ms wait: the answer right after the send is still this read's.
        val queued = CheckedLink(queuedMs = 600).apply { onSentAnswer = { launch { delay(100); notify("0x50 01 02") } } }
        RawSettingIO.link = queued
        val reply = RawSettingIO.read(byteArrayOf(0x50), 400)
        assertArrayEquals(byteArrayOf(0x50, 1, 2), reply.frame)
    }

    @Test fun aWriteTheWatchRefusesIsLoggedWithItsStatusAndReportedAsRefused() = runBlocking {
        org.avmedia.gshockapi.log.TestLog.install()
        org.avmedia.gshockapi.log.TestLog.clear()
        link.confirm = false
        link.status = 3
        link.onRequest = { notify("0x50 01 02") }
        val result = RawSettingIO.modifySafe(0x50, setOf(2)) { f -> f.also { it[2] = 9 } }
        assertEquals(SettingWriteResult.Failed(SafeSettingWrite.REFUSED), result)
        val events = org.avmedia.gshockapi.log.TestLog.recentEvents()
        assertTrue(events.toString(), events.any { it.endsWith("write 0x50 tx 50 01 09: write refused (status 3)") })
    }

    @Test fun theAlmanacPlaceIsAWriteWithItsResult() = runBlocking {
        org.avmedia.gshockapi.log.TestLog.install()
        org.avmedia.gshockapi.log.TestLog.clear()
        val frame = LinkH5600Settings.homeLocationFrame(52.0, 4.5)
        assertTrue(WatchLink.rawSettings.writeChecked(frame).ok)
        assertEquals(frame.map { it.toInt() and 0xFF }, link.checked.single())
        assertTrue(link.packets.isEmpty())
        link.confirm = false
        assertEquals("no write result", LinkRawSettings.writeWords(WatchLink.rawSettings.writeChecked(frame)))
        assertTrue(org.avmedia.gshockapi.log.TestLog.recentEvents().any { it.contains("write 0x24 tx 24 00 01") && it.endsWith(": no write result") })
    }

    @Test fun anFFForAnotherCodeIsNotTheRefusalOfTheWaitingRead() = runBlocking {
        link.onRequest = { assertFalse(notify("0xFF 81 55")); notify("0x41 01 02") }
        val reply = RawSettingIO.read(byteArrayOf(0x41), 2_000)
        assertArrayEquals(byteArrayOf(0x41, 1, 2), reply.frame)
        assertTrue(RawSettingIO.refuses(intArrayOf(0xFF, 0x81, 0x41), 0x41))
        assertTrue(RawSettingIO.refuses(intArrayOf(0xFF, 0x41, 0x06), 0x41))
        assertTrue(RawSettingIO.refuses(intArrayOf(0xFF, 0x81), 0x41))
        assertFalse(RawSettingIO.refuses(intArrayOf(0xFF, 0x81, 0x55), 0x41))
    }
}
