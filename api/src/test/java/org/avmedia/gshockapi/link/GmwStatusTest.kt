package org.avmedia.gshockapi.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WatchLink as SingleWatchLink
import org.avmedia.gshockapi.io.DstWatchStateIOFunctional
import org.avmedia.gshockapi.io.GmwB5000
import org.avmedia.gshockapi.io.GmwBattery
import org.avmedia.gshockapi.io.GmwFrames
import org.avmedia.gshockapi.io.TimerStatus
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The GMW-B5000 family's facts: the watch status transfer on 0023 / 0024 (battery bars, time stamp) with the 0x28
 * fallback, the DST byte's other bits kept, the timer write in the length of the watch's own answer, the timer state,
 * firmware and connection time-out bytes, and the clock edit session behind its flag. Other models keep today's frames.
 */
class GmwStatusTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val links = testLinks()
    private val watches = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() {
        watches.cancel()
        GmwB5000.clockEditSession = false
    }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    /** A 171-byte status answer: BCD 2026-12-02 07:15, then [battery] at byte 7. */
    private fun statusReply(battery: Int): ByteArray = ByteArray(GmwFrames.STATUS_LENGTH).also {
        b(0x26, 0x12, 0x02, 0x07, 0x15).copyInto(it)
        it[7] = battery.toByte()
    }

    private suspend fun gmw(key: String, gatt: FakeGatt, name: String = "CASIO GMW-B5000"): WatchLink =
        readyLink(links, key, gatt).also { it.watchInfo.setNameAndModel(name) }

    /** [gatt] plays a GMW-B5000: the status start gets [reply] on 0024 (none when null), and the reads in [reads] their answers. */
    private fun play(link: WatchLink, gatt: FakeGatt, reply: ByteArray?, reads: Map<String, String> = emptyMap()) {
        gatt.onWriteTo = { channel, frame ->
            if (channel == WatchChannel.DATA_REQUEST && frame.contentEquals(GmwFrames.STATUS_START) && reply != null) {
                watches.launch { delay(5); link.dispatcher.onReceived(hexOf(reply), source = CasioConstants.CASIO_CONVOY_CHARACTERISTIC_UUID) }
            }
            if (channel == WatchChannel.READ_REQUEST) reads[hex(frame)]?.let { answer -> watches.launch { delay(5); deliver(link, answer) } }
        }
    }

    // ---- Golden frames ----

    @Test fun theStatusTransferFramesAndItsAnswer() {
        assertEquals("00 05 AB 00 00", hex(GmwFrames.STATUS_START))
        assertEquals("04 05 AB 00 00", hex(GmwFrames.STATUS_END))
        assertEquals(listOf(1, 2, 3, 4, 5), (0x10..0x14).map { GmwFrames.batteryBars(statusReply(it)) })
        assertNull("0x0F is not a bar count", GmwFrames.batteryBars(statusReply(0x0F)))
        assertNull(GmwFrames.batteryBars(statusReply(0x15)))
        assertNull("too short", GmwFrames.batteryBars(b(0x26, 0x12)))
        assertEquals(listOf(20, 40, 60, 80, 100), (1..5).map(GmwFrames::percentOf))
        assertEquals("2026-12-02 07:15", GmwFrames.timestamp(statusReply(0x12)))
        assertNull("not BCD", GmwFrames.timestamp(b(0x2A, 0x12, 0x02, 0x07, 0x15)))
    }

    @Test fun theTimerStatusFirmwareAndConnectionTimeoutBytes() {
        assertEquals(TimerStatus.IDLE, GmwFrames.timerStatus(b(0x18, 0, 5, 0, 0, 0, 0, 0)))
        assertEquals(TimerStatus.RUNNING, GmwFrames.timerStatus(b(0x18, 0, 5, 0, 0, 0, 0, 1)))
        assertEquals(TimerStatus.PAUSED, GmwFrames.timerStatus(b(0x18, 0, 5, 0, 0, 0, 0, 2)))
        assertNull("a 7-byte answer has no state", GmwFrames.timerStatus(b(0x18, 0, 5, 0, 0, 0, 0)))
        assertNull(GmwFrames.timerStatus(b(0x18, 0, 5, 0, 0, 0, 0, 9)))
        assertEquals("3.10", GmwFrames.firmware(b(0x20, 0x00, 0x00, 3, 10, 0x00)))
        assertNull(GmwFrames.firmware(b(0x20, 0x00, 0x00, 3)))
        val ble = ByteArray(15).also { it[0] = 0x11; it[14] = 5 }
        assertEquals(5, GmwFrames.connectionTimeoutMinutes(ble))
        assertNull("too short", GmwFrames.connectionTimeoutMinutes(ble.copyOf(14)))
    }

    @Test fun theDstByteKeepsItsOtherBits() {
        val state = "1D 00 01 F4 02 34 12 00 00 FF FF FF FF FF FF"
        assertEquals("0x1D 00 01 F5 02 34 12 00 00 FF FF FF FF FF FF", GmwFrames.setDstKeepingBits(state, 0x01))
        assertEquals("0x1D 00 01 F6 02 34 12 00 00 FF FF FF FF FF FF", GmwFrames.setDstKeepingBits(state, 0x02))
        assertEquals("0x1D 00 01 F7 02 34 12 00 00 FF FF FF FF FF FF", GmwFrames.setDstKeepingBits("1D 00 01 F4 02 34 12 00 00 FF FF FF FF FF FF", 0x03))
        assertEquals("both sync bits cleared, the others stay", "0x1D 00 01 F4 02 34 12 00 00 FF FF FF FF FF FF", GmwFrames.setDstKeepingBits("1D 00 01 F7 02 34 12 00 00 FF FF FF FF FF FF", 0))
        // Today's writer, for every other model: the whole byte.
        assertEquals("0x1D 00 01 01 02 34 12 00 00 FF FF FF FF FF FF", DstWatchStateIOFunctional.setDST(state, 0x01))
    }

    @Test fun theFamilyIsTheGmwFilesModelsOnly() {
        for (n in listOf("CASIO GMW-B5000", "CASIO MRG-B5000", "CASIO GCW-B5000", "CASIO GW-B5600")) assertTrue(n, GmwB5000.matches(n))
        for (n in listOf("CASIO GMW-BZ5000", "CASIO DW-H5600", "CASIO GBX-H5600", "CASIO GW-BX5600", "")) assertFalse(n, GmwB5000.matches(n))
    }

    // ---- The status transfer on a link ----

    @Test fun theStatusTransferWritesStartAndEndAndReadsTheBarsFrom0024(): Unit = runBlocking {
        val gatt = FakeGatt()
        val a = gmw("A", gatt)
        play(a, gatt, statusReply(0x12))
        val r = withTimeout(10_000) { a.transfers.watchStatus.read() }
        assertEquals(GmwFrames.STATUS_LENGTH, r.reply!!.size)
        assertEquals(3, r.bars)
        assertEquals("2026-12-02 07:15", r.timestamp)
        assertNull(r.error)
        assertEquals(listOf("w 00 05 AB 00 00", "w 04 05 AB 00 00"), gatt.writes())
        assertTrue(r.line(), r.line().startsWith("171 bytes 26 12 02 07 15 00 00 12"))
        // The battery takes the kept answer: no second transfer, no 0x28 read.
        assertEquals(60, withTimeout(10_000) { a.api.getBatteryLevel() })
        assertEquals(GmwBattery(60, GmwBattery.Source.WATCH_STATUS, 3, ""), a.api.lastGmwBattery)
        assertEquals(2, gatt.writes().size)
    }

    @Test fun nothingOn0024EndsTheTransferAndTheBatteryFallsBackTo0x28(): Unit = runBlocking {
        val gatt = FakeGatt()
        val a = gmw("A", gatt)
        a.transfers.watchStatus.replyMs = 200
        play(a, gatt, reply = null, reads = mapOf("28" to "0x28 0F 14"))
        val level = withTimeout(10_000) { a.api.getBatteryLevel() }
        assertEquals("0x0F scaled 9..19", 60, level)
        val battery = a.api.lastGmwBattery!!
        assertEquals(GmwBattery.Source.CONDITION, battery.source)
        assertNull(battery.bars)
        assertTrue(battery.line(), battery.line().contains("0x28 fallback") && battery.line().contains("no answer on 0024"))
        assertEquals(listOf("w 00 05 AB 00 00", "w 04 05 AB 00 00", "w 28"), gatt.writes())
    }

    @Test fun anAnswerWithoutBarsFallsBackToo(): Unit = runBlocking {
        val gatt = FakeGatt()
        val a = gmw("A", gatt)
        play(a, gatt, statusReply(0x0F), reads = mapOf("28" to "0x28 13 14"))
        assertEquals(100, withTimeout(10_000) { a.api.getBatteryLevel() })
        assertEquals(GmwBattery.Source.CONDITION, a.api.lastGmwBattery!!.source)
    }

    @Test fun anotherModelReadsItsBatteryFrom0x28AsToday(): Unit = runBlocking {
        val gatt = FakeGatt()
        val a = gmw("A", gatt, name = "CASIO GMW-BZ5000")
        play(a, gatt, statusReply(0x12), reads = mapOf("28" to "0x28 17 14"))
        assertEquals("(23-12)/12", 92, withTimeout(10_000) { a.api.getBatteryLevel() })
        assertEquals(listOf("w 28"), gatt.writes())
        assertNull(a.api.lastGmwBattery)
    }

    @Test fun nothingOutsideATransferIsTakenFrom0024(): Unit = runBlocking {
        val a = gmw("A", FakeGatt())
        assertFalse(a.transfers.watchStatus.offer(hexOf(statusReply(0x12)), CasioConstants.CASIO_CONVOY_CHARACTERISTIC_UUID))
    }

    // ---- Timer ----

    @Test fun theTimerWriteHasTheLengthOfTheWatchsOwnAnswer(): Unit = runBlocking {
        val gatt = FakeGatt()
        val a = gmw("A", gatt)
        play(a, gatt, null, reads = mapOf("18" to "0x18 00 05 00 00 00 00 01"))
        // Before any answer: today's 7 bytes.
        assertEquals(7, a.io.timer.writeSize())
        assertEquals(300, withTimeout(10_000) { a.io.timer.request() })
        assertEquals(8, a.io.timer.replyLength)
        assertEquals(TimerStatus.RUNNING, a.api.timerStatus)
        a.io.timer.set(60)
        waitUntil("the timer written") { gatt.writes().any { it.startsWith("w 18 00 01") } }
        assertEquals("w 18 00 01 00 00 00 00 00", gatt.writes().last())
    }

    @Test fun anotherModelWritesTodaysSevenBytes(): Unit = runBlocking {
        val gatt = FakeGatt()
        val a = readyLink(links, "A", gatt)
        play(a, gatt, null, reads = mapOf("18" to "0x18 00 05 00 00 00 00 01"))
        withTimeout(10_000) { a.io.timer.request() }
        a.io.timer.set(60)
        waitUntil("the timer written") { gatt.writes().any { it.startsWith("w 18 00 01") } }
        assertEquals("w 18 00 01 00 00 00 00", gatt.writes().last())
    }

    // ---- Time sync: DST bits and the clock edit session ----

    private val timeReplies = mapOf(
        0x1D to "1D %02X 01 F4 02 34 12 00 00 FF FF FF FF FF FF",
        0x1E to "1E %02X 02 76 10 00 00",
        0x1F to "1F %02X 54 4F 4B 59 4F 00 00 00 00 00 00 00 00 00 00 00 00 00",
        0x24 to "24 %02X 54 4F 4B 59 4F 00 00 00 00 00 00 00 00 00 00 00 00 00",
    )

    private fun timeWatch(link: WatchLink, gatt: FakeGatt) {
        gatt.onWrite = { frame ->
            val reply = timeReplies[frame[0].toInt() and 0xFF]
            if (frame.size == 2 && reply != null) {
                val text = reply.format(frame[1].toInt() and 0xFF)
                watches.launch {
                    delay(5)
                    link.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, SingleWatchLink.parseHex(text))
                    link.time.routes[SingleWatchLink.parseHex(text)[0].toInt() and 0xFF]?.invoke(text)
                }
            }
        }
    }

    private val tokyoDst = org.avmedia.gshockapi.io.TimeIOFunctional.calculateDSTValue(org.avmedia.gshockapi.casio.CasioTimeZoneHelper.findTimeZone("Asia/Tokyo"))

    private suspend fun sync(name: String?, session: Boolean): List<String> {
        GmwB5000.clockEditSession = session
        val gatt = FakeGatt()
        val a = readyLink(links, "T$name$session", gatt)
        if (name != null) a.watchInfo.setNameAndModel(name)
        timeWatch(a, gatt)
        a.time.setTimezone("Asia/Tokyo")
        withTimeout(15_000) { a.time.set(timeMs = 0L) }
        waitUntil("the time written") { gatt.writes().any { it.startsWith("w 09 ") } }
        return gatt.writes()
    }

    @Test fun aGmwTimeSyncKeepsTheDstBytesOtherBits(): Unit = runBlocking {
        val writes = sync("CASIO GMW-B5000", session = false)
        // Bits 0 and 1 are the zone's, 0xF4's other bits stay.
        assertTrue(writes.toString(), writes.contains("w 1D 00 01 %02X 02 34 12 00 00 FF FF FF FF FF FF".format(0xF4 or tokyoDst)))
        assertFalse("no session while it is off", writes.any { it.startsWith("w 21") })
    }

    @Test fun anotherModelsTimeSyncWritesTheWholeDstByteAsToday(): Unit = runBlocking {
        val writes = sync(null, session = true)
        assertTrue(writes.toString(), writes.contains("w 1D 00 01 %02X 02 34 12 00 00 FF FF FF FF FF FF".format(tokyoDst)))
        assertFalse("the session is the GMW family's only", writes.any { it.startsWith("w 21") })
    }

    @Test fun theClockEditSessionWrapsTheDstAndCityWritesWhenSwitchedOn(): Unit = runBlocking {
        val writes = sync("CASIO GMW-B5000", session = true)
        val begin = writes.indexOf("w 21 00 01")
        val end = writes.indexOf("w 21 01 01")
        val firstEdit = writes.indexOfFirst { it.startsWith("w 1D 00 01") }
        val lastCity = writes.indexOfLast { it.startsWith("w 1F 05 ") }
        val time = writes.indexOfFirst { it.startsWith("w 09 ") }
        assertTrue(writes.toString(), begin in 0 until firstEdit)
        assertTrue(writes.toString(), end in (lastCity + 1) until time)
    }

    // ---- The probe ----

    @Test fun theProbeReadsEveryRawFrame(): Unit = runBlocking {
        val gatt = FakeGatt()
        val a = gmw("A", gatt)
        val ble = "0x11 " + (1..13).joinToString(" ") { "00" } + " 05"
        play(a, gatt, statusReply(0x13), reads = mapOf(
            "28" to "0x28 0F 14",
            "18" to "0x18 00 05 00 00 00 00 02",
            "1D 00" to "0x1D 00 01 F4 02 34 12 00 00 FF FF FF FF FF FF",
            "1D 02" to "0x1D 02 03 00 00 34 12 00 00 FF FF FF FF FF FF",
            "1D 04" to "0x1D 04 05 00 00 34 12 00 00 FF FF FF FF FF FF",
            "11" to ble,
            "20" to "0x20 00 00 03 0A 00",
        ))
        val p = async { a.api.gmwProbe() }.let { withTimeout(20_000) { it.await() } }
        assertEquals("28 0F 14", hex(p.condition.frame!!))
        assertEquals(4, p.status.bars)
        assertEquals(8, p.timerLength)
        assertEquals(TimerStatus.PAUSED, p.timerStatus)
        assertEquals(listOf("1D 00 01 F4", "1D 02 03 00", "1D 04 05 00"), p.dst.map { hex(it.frame!!).take(11) })
        assertEquals(5, p.connectionTimeoutMinutes)
        assertEquals("3.10", p.firmware)
        assertEquals("the timer's own handler heard the answer too", 8, a.io.timer.replyLength)
        val lines = p.lines()
        assertEquals(8, lines.size)
        assertTrue(lines.toString(), lines[0].startsWith("0x28 raw 28: 28 0F 14 (3 bytes)"))
        assertTrue(lines.toString(), lines[1].startsWith("watch status 171 bytes 26 12 02 07 15 00 00 13"))
        assertTrue(lines.toString(), lines[2].endsWith("length 8, byte 7 status paused"))
        assertTrue(lines.toString(), lines[7].endsWith("firmware 3.10"))
    }
}
