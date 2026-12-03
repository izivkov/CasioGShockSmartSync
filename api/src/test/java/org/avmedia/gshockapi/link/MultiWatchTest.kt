package org.avmedia.gshockapi.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import CachedIO
import org.avmedia.gshockapi.AppNotification
import org.avmedia.gshockapi.MockWatches
import org.avmedia.gshockapi.NotificationType
import org.avmedia.gshockapi.casio.NotificationSender
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WatchLink as SingleWatchLink
import org.avmedia.gshockapi.driver.WatchEvent
import org.avmedia.gshockapi.io.WatchDataTap
import org.avmedia.gshockapi.log.TestLog
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.protocols.MipProtocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Several watches with no focus anywhere: each one is reached by its address only, its driver, events, time sync and
 * model code run on its own link, and nothing of one watch reaches another or the single-watch link.
 */
class MultiWatchTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val links = testLinks()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() = scope.cancel()

    private val A = "AA:00:00:00:00:01"
    private val B = "AA:00:00:00:00:02"

    /** The time registers a standard watch answers (as in LinkTimeTest). */
    private fun timeReply(frame: ByteArray): String? {
        if (frame.size != 2) return null
        val i = frame[1].toInt() and 0xFF
        return when (frame[0].toInt() and 0xFF) {
            0x1D -> "0x1D %02X %02X 00 02 34 12 00 00 FF FF FF FF FF FF".format(i, i + 1)
            0x1E -> "0x1E %02X 02 76 10 00 00".format(i)
            0x1F -> "0x1F %02X 54 4F 4B 59 4F 00 00 00 00 00 00 00 00 00 00 00 00 00".format(i)
            0x24 -> "0x24 %02X 54 4F 4B 59 4F 00 00 00 00 00 00 00 00 00 00 00 00 00".format(i)
            else -> null
        }
    }

    /** A standard watch: its time registers, alarms, settings and time adjustment. [hour]: its first alarm's hour. */
    private fun standardWatch(hour: Int): (WatchChannel, ByteArray) -> String? = { _, frame ->
        timeReply(frame) ?: if (frame.size != 1) null else when (frame[0].toInt() and 0xFF) {
            0x15 -> "0x15 40 40 %02X 1E".format(hour)
            0x16 -> "0x16 00 40 08 00 00 40 09 00 00 40 0A 00 00 40 0B 00"
            0x13 -> "0x13 04 00 00 00 00 00 00 00 00 00 00"
            0x11 -> "0x11 0F 0F 0F 06 00 50 00 04 00 01 00 80 37 D2"
            else -> null
        }
    }

    private suspend fun watch(key: String, name: String, gatt: FakeGatt, reply: ((WatchChannel, ByteArray) -> String?)? = null): WatchLink {
        val l = readyLink(links, key, gatt)
        l.watchInfo.setNameAndModel(name)
        l.watchInfo.setAddress(key)
        reply?.let { answering(l, gatt, it) }
        return l
    }

    /** Two watches, no focus set: settings, time, alarms, notifications and events of each through its address only. */
    @Test fun twoWatchesWithNoFocusAreFullyOperableByAddress(): Unit = runBlocking {
        val gattA = FakeGatt()
        val gattB = FakeGatt()
        val a = watch(A, "CASIO GW-B5600", gattA, standardWatch(7))
        val b = watch(B, "CASIO GW-B5600", gattB, standardWatch(9))
        val apiA = links.api(A)!!
        val apiB = links.api(B)!!
        assertNotSame(apiA, apiB)
        assertSame(SingleWatchLink.single, SingleWatchLink.link)

        // Alarms: each its own answer.
        val alarmsA = async { apiA.getAlarms() }
        val alarmsB = async { apiB.getAlarms() }
        assertEquals(7, withTimeout(5_000) { alarmsA.await() }.first().hour)
        assertEquals(9, withTimeout(5_000) { alarmsB.await() }.first().hour)

        // Settings: the read and the write of each on its own link.
        withTimeout(5_000) { apiA.getSettings() }
        val writesOfB = gattB.writes().size
        apiA.setSettings(Settings())
        waitUntil("A's settings written") { gattA.writes().any { it.startsWith("w 13 ") } }
        delay(100)
        assertEquals("A's settings write reached B", writesOfB, gattB.writes().size)

        // Time: both at once, each in its own zone, each time write on its own watch.
        val syncA = async { apiA.setTime("Asia/Tokyo", timeMs = 0L) }
        val syncB = async { apiB.setTime("America/New_York", timeMs = 0L) }
        withTimeout(10_000) { syncA.await(); syncB.await() }
        waitUntil("both times written") { gattA.writes().any { it.startsWith("w 09 ") } && gattB.writes().any { it.startsWith("w 09 ") } }
        assertEquals("Asia/Tokyo", a.time.timeZone)
        assertEquals("America/New_York", b.time.timeZone)

        // Notifications: each text on its own watch.
        listOf(a, b).forEach { it.notifications.gate.onCondition("0x28 00 00 00 00 FF 00 00 00 00") }
        val text = AppNotification(NotificationType.MESSAGE, "20261201T100000", "app", "title", "text")
        val beforeB = gattB.writes().size
        assertEquals(NotificationSender.Outcome.SENT, withTimeout(10_000) { apiA.sendAppNotificationAndWait(text) })
        assertEquals("A's text reached B", beforeB, gattB.writes().size)
        assertEquals(NotificationSender.Outcome.SENT, withTimeout(10_000) { apiB.sendAppNotificationAndWait(text) })

        // Events: each watch's own driver's stream.
        assertEquals(WatchEvent.Connected, withTimeout(5_000) { apiA.events.first() })
        assertEquals(WatchEvent.Connected, withTimeout(5_000) { apiB.events.first() })
        assertNotSame(apiA.driver, apiB.driver)
        assertSame("one binding per watch while its model stays", apiA.driver, apiA.driver)
    }

    /** Two models: each link is bound to its own model's driver, and a read of one watch is an event of that watch only. */
    @Test fun eachWatchGetsItsOwnDriversEvents(): Unit = runBlocking {
        val a = watch(A, "CASIO DW-H5600", FakeGatt())
        val b = watch(B, "CASIO GMW-B5000", FakeGatt())
        assertEquals("h5600", a.driver.driver?.id)
        assertEquals("gmw", b.driver.driver?.id)
        // A second H5600 to show two watches of one model apart.
        val c = watch("AA:00:00:00:00:03", "CASIO DW-H5600", FakeGatt())
        val ofA = async(Dispatchers.Default) { a.events.filterIsInstance<WatchEvent.Data>().first() }
        val ofC = async(Dispatchers.Default) { withTimeout(1_000) { c.events.filterIsInstance<WatchEvent.Data>().first() } }
        delay(200)
        WatchDataTap.setting(a.watchInfo.name, intArrayOf(0x42, 0x01), a.key)
        val got = withTimeout(3_000) { ofA.await() }
        assertEquals(a.key, (got.value as WatchDataTap.Read).watch)
        try {
            ofC.await()
            fail("A's read reached C's events")
        } catch (expected: kotlinx.coroutines.TimeoutCancellationException) {
        }
        // The model changes: the link binds again.
        b.watchInfo.setNameAndModel("CASIO DW-H5600")
        assertEquals("h5600", b.driver.driver?.id)
    }

    /** A driver works only on a tracked link: a link that left its registry, or the single-watch link, fails at once. */
    @Test fun noDriverWithoutATrackedLink(): Unit = runBlocking {
        val a = watch(A, "CASIO GMW-B5000", FakeGatt())
        val bound = a.driver
        links.close(A)
        assertNull(links.api(A))
        for (call in listOf<suspend () -> Unit>({ a.driver }, { bound.get(org.avmedia.gshockapi.driver.Keys.AUTO_LIGHT) }, { SingleWatchLink.single.driver })) {
            try {
                call()
                fail("a driver ran without a tracked link")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message.orEmpty().contains("No tracked connection"))
            }
        }
    }

    /** A MIP (GW-BX5600) time sync on B runs on B's link with B's own step state; A's sync at the same time stays A's. */
    @Test fun aMipTimeSyncOnASecondLinkLeavesTheFirstAlone(): Unit = runBlocking {
        val gattA = FakeGatt()
        val gattB = FakeGatt()
        val a = watch(A, "CASIO GW-BX5600", gattA)
        val b = watch(B, "CASIO GW-BX5600", gattB)
        val cities = b.watchInfo.info.worldCitiesCount
        fun mip(tag: Int): (WatchChannel, ByteArray) -> String? = { channel, frame ->
            if (channel != WatchChannel.SP_REQUEST) null else when (frame[0].toInt() and 0xFF) {
                0x05 -> hexOf(ByteArray(101) { if (it == 0) 0x05 else tag.toByte() })
                0x03 -> hexOf(ByteArray(28) { if (it == 0) 0x03 else tag.toByte() })
                0x06 -> hexOf(ByteArray(1 + cities * 22) { if (it == 0) 0x06 else tag.toByte() })
                else -> null
            }
        }
        // B first, alone: A's watch is not asked anything.
        answering(b, gattB, mip(0xBB))
        withTimeout(10_000) { MipProtocol.setTime(b, 0L, null) }
        // The last two writes are commands that go out after the sync's last answer.
        waitUntil("B's time written") { gattB.writes().any { it.startsWith("w 09 ") } }
        assertTrue("B's step 1 write-back carries B's data", gattB.writes().any { it.startsWith("w 02 BB") })
        assertEquals("B's sync wrote on A", emptyList<String>(), gattA.writes())
        // Both at once: each takes its own watch's answers.
        answering(a, gattA, mip(0xAA))
        val syncA = async { MipProtocol.setTime(a, 0L, null) }
        val syncB = async { MipProtocol.setTime(b, 0L, null) }
        withTimeout(10_000) { syncA.await(); syncB.await() }
        waitUntil("A's time written") { gattA.writes().any { it.startsWith("w 09 ") } }
        assertTrue(gattA.writes().any { it.startsWith("w 02 AA") })
        assertFalse("B's data reached A", gattA.writes().any { it.contains("BB") })
        assertFalse("A's data reached B", gattB.writes().any { it.contains("AA") })
    }

    /** The MTG-B1000 second dial on B reads and writes on B only. */
    @Test fun anMtgSecondDialOnBRunsOnBOnly(): Unit = runBlocking {
        val gattA = FakeGatt()
        val gattB = FakeGatt()
        watch(A, "CASIO MTG-B1000", gattA)
        val b = watch(B, "CASIO MTG-B1000", gattB) { _, frame -> timeReply(frame) }
        withTimeout(10_000) { b.io.setSecondDial() }
        waitUntil("the dial sequence ended on B") { gattB.writes().contains("w 21 01 01") }
        assertEquals("w 21 00 01", gattB.writes().first { it.startsWith("w 21") })
        assertTrue(gattB.writes().containsAll(listOf("w 1D 00", "w 1E 00", "w 1E 01", "w 1F 00", "w 1F 01")))
        assertEquals("B's second dial wrote on A", emptyList<String>(), gattA.writes())
    }

    /** Each watch's disconnect record and heart rate stay on its link (more in DisconnectReasonTest, StandardHeartRateTest). */
    @Test fun perWatchStateIsOnTheLink(): Unit = runBlocking {
        val a = watch(A, "CASIO GW-B5600", FakeGatt())
        val b = watch(B, "CASIO GW-B5600", FakeGatt())
        assertNotSame(a.disconnects, b.disconnects)
        assertNotSame(a.heartRate, b.heartRate)
        assertNotSame(a.io.mipTime, b.io.mipTime)
        assertNotSame(a.io.oceanus, b.io.oceanus)
        assertNotSame(a.io.exercise, b.io.exercise)
        assertSame(a.heartRate, a.api.heartRate)
        assertSame(b.disconnects, b.api.disconnects)
    }

    /** The mock's keyed access: two fake watches, each with its own answers and writes. */
    @Test fun theMockReachesEachFakeWatchByAddress(): Unit = runBlocking {
        val mock = MockWatches(scope)
        val apiA = mock.add(A, "CASIO GW-B5600", MockWatches.DEFAULT_ANSWERS + ("23" to "0x23 41"))
        val apiB = mock.add(B, "CASIO GW-B5600", MockWatches.DEFAULT_ANSWERS + ("23" to "0x23 42"))
        assertSame(apiA, mock.api(A))
        assertSame(apiB, mock.api(B.lowercase()))
        assertNull(mock.api("AA:00:00:00:00:09"))
        assertEquals("A", withTimeout(5_000) { apiA.getWatchName() })
        assertEquals("B", withTimeout(5_000) { apiB.getWatchName() })
        assertEquals(listOf("w 23"), mock.writes(A))
        assertEquals(listOf("w 23"), mock.writes(B))
        mock.remove(A)
        assertNull(mock.api(A))
    }

    /** The single-watch API as a single-watch app uses it: its own link and its own manager path, as before. */
    @Suppress("DEPRECATION")
    @Test fun theSingleWatchFacadeWorksOnItsOwnLinkAsBefore(): Unit = runBlocking {
        val gatt = FakeGatt()
        val saved = SingleWatchLink.queue
        SingleWatchLink.queue = org.avmedia.gshockapi.casio.WatchQueue(transport = gatt)
        try {
            CachedIO.clearCache()
            val a = watch(A, "CASIO GW-B5600", FakeGatt())
            // What GShockAPI's address-less calls run on.
            val one = SingleWatchLink.api
            val name = async { one.getWatchName() }
            waitUntil("23 asked on the single-watch link") { gatt.writes().contains("w 23") }
            // The single-watch manager's path: its data callback hands the frame to the single-watch dispatcher.
            SingleWatchLink.onNotification(org.avmedia.gshockapi.casio.CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, "0x23 53")
            org.avmedia.gshockapi.casio.MessageDispatcher.onReceived("0x23 53")
            assertEquals("S", withTimeout(5_000) { name.await() })
            assertEquals("the registry watch was not reached", emptyList<String>(), (a.gatt as FakeGatt).writes())
            assertFalse("no driver on the single-watch link", SingleWatchLink.single.tracked)
        } finally {
            SingleWatchLink.queue = saved
        }
    }
}
