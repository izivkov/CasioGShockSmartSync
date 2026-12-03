package org.avmedia.gshockapi.link

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.EventAction
import org.avmedia.gshockapi.ProgressEvents
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WatchLink as SingleWatchLink
import org.avmedia.gshockapi.driver.WatchEvent
import org.avmedia.gshockapi.io.WatchDataTap
import org.avmedia.gshockapi.log.TestLog
import org.avmedia.gshockapi.model.WorkoutSession
import org.avmedia.gshockapi.model.WorkoutSummary
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The per-link forms of what the app read through the single-watch path: model info, connection setup, driver events
 * from the moment a link opens, workout and notification sinks that name their watch, the RunActions event's watch and
 * raw settings reads by request. Two fake watches each, nothing of one reaching the other.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LinkApisTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val links = testLinks()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() = scope.cancel()

    private val A = "AB:00:00:00:00:01"
    private val B = "AB:00:00:00:00:02"

    private suspend fun watch(key: String, name: String, gatt: FakeGatt = FakeGatt()): WatchLink {
        val l = readyLink(links, key, gatt)
        l.watchInfo.setNameAndModel(name)
        l.watchInfo.setAddress(key)
        return l
    }

    // 1. Model info

    /** Every value the single-watch WatchInfo reads, each watch's own on its link: same name, same values. */
    @Test fun eachLinkHasEveryModelValueOfItsOwnWatch(): Unit = runBlocking {
        val a = watch(A, "CASIO DW-H5600")
        val b = watch(B, "CASIO GW-B5600")
        val getters = WatchInfo::class.java.methods.filter {
            it.parameterCount == 0 && it.name.startsWith("get") && it.name != "getClass" && it.declaringClass == WatchInfo::class.java
        }
        assertTrue("WatchInfo has its getters: ${getters.map { it.name }}", getters.size > 40)
        val one = SingleWatchLink.watchInfo
        try {
            for (link in listOf(a, b)) {
                // The single-watch WatchInfo reads the single link: give it the same watch to compare.
                one.setNameAndModel(link.watchInfo.name)
                one.setAddress(link.watchInfo.address)
                for (g in getters) {
                    val own = runCatching { link.api.info.javaClass.getMethod(g.name) }.getOrNull()
                    requireNotNull(own) { "LinkWatchInfo has no ${g.name}" }
                    assertEquals("${g.name} of ${link.watchInfo.name}", g.invoke(WatchInfo), own.invoke(link.api.info))
                }
                assertEquals(WatchInfo.keepsConnection(link.watchInfo.name), link.api.info.keepsConnection)
                assertEquals(WatchInfo.faceCountFor(link.watchInfo.name), link.api.info.faceCount)
                assertEquals(WatchInfo.showsAppNotificationsNow(null), link.api.info.showsAppNotifications(null))
                assertEquals(WatchInfo.showsAppNotificationsNow(false), link.api.info.showsAppNotifications(false))
            }
        } finally {
            one.reset()
        }
        // Two models side by side: neither reads the other's.
        assertEquals(WatchInfo.WatchModel.DW_H5600, a.api.info.model)
        assertEquals(WatchInfo.WatchModel.GW, b.api.info.model)
        assertTrue(a.api.info.keepsConnection)
        assertFalse(b.api.info.keepsConnection)
        assertNotEquals(a.api.info.alarmCount, b.api.info.alarmCount)
        assertEquals("", one.name)
    }

    // 2. Connection setup

    /** A's watch connects by itself and finishes its setup; B's was a button press and is not done. */
    @Test fun eachLinkHasItsOwnConnectionSetup(): Unit = runBlocking {
        val a = watch(A, "CASIO DW-H5600")
        val b = watch(B, "CASIO DW-H5600")
        listOf(a, b).forEach { it.connection.setup.reset() }
        assertNull(a.api.connectionSetup.kind)
        // 0x10 answers: kind at index 8, 14 (after a link loss) on A, 1 on B.
        deliver(a, "0x10 00 00 00 00 00 00 00 0E 00")
        deliver(b, "0x10 00 00 00 00 00 00 00 01 00")
        assertTrue(a.api.automaticConnect)
        assertFalse(b.api.automaticConnect)
        assertEquals(14, a.api.connectionSetup.kind)
        assertEquals(1, b.api.connectionSetup.kind)
        assertTrue("B's setup runs its steps", b.api.connectionSetup.running)
        assertFalse(a.api.setupDone)
        // The wait is bounded by its own time, also while the setup's steps wait for the watch.
        assertFalse(withTimeout(2_000) { b.api.awaitSetup(200) })
        // The watch's setup done (`47 01`) on A only.
        listOf(a, b).forEach { it.connection.setup.reset() }
        val waitsA = async { a.api.awaitSetup(3_000) }
        delay(50)
        deliver(a, "0x47 01")
        assertTrue(withTimeout(5_000) { waitsA.await() })
        assertTrue(a.api.setupDone)
        assertTrue(a.api.connectionSetup.done)
        assertFalse("A's setup end reached B", b.api.setupDone)
        assertFalse(b.api.connectionSetup.done)
        assertFalse(b.api.awaitSetup(200))
    }

    // 3. Driver events from the moment a link opens

    /** A listener hears of every link (open now and later) once, collects each one's events, which end with its link. */
    @Test fun eachLinkListenerCollectsEachWatchsOwnEventsUntilItCloses(): Unit = runBlocking {
        val a = watch(A, "CASIO DW-H5600")
        val told = CopyOnWriteArrayList<String>()
        val events = java.util.concurrent.ConcurrentHashMap<String, CopyOnWriteArrayList<WatchEvent>>()
        val ended = CopyOnWriteArrayList<String>()
        val sub = links.eachLink { link ->
            told += link.key
            val got = events.getOrPut(link.key) { CopyOnWriteArrayList() }
            scope.launch {
                link.events.collect { got += it }
                ended += link.key
            }
        }
        val b = watch(B, "CASIO DW-H5600")
        assertEquals(listOf(A, B), told.toList())
        waitUntil("both connected events") { events[A]?.contains(WatchEvent.Connected) == true && events[B]?.contains(WatchEvent.Connected) == true }
        // A read of A's watch: an event of A only.
        WatchDataTap.setting(a.watchInfo.name, intArrayOf(0x42, 0x01), a.key)
        waitUntil("A's read event") { events[A].orEmpty().any { it is WatchEvent.Data } }
        delay(100)
        assertFalse("A's read reached B", events[B].orEmpty().any { it is WatchEvent.Data })
        // A leaves its registry: its collector ends, B's runs on.
        links.close(A)
        waitUntil("A's events ended") { A in ended }
        delay(100)
        assertFalse(B in ended)
        // Closed: no more new links; reopened keys are new links.
        sub.close()
        watch("AB:00:00:00:00:03", "CASIO DW-H5600")
        assertEquals(listOf(A, B), told.toList())
        assertEquals("B is told once", 1, told.count { it == B })
        links.close(B)
        waitUntil("B's events ended") { B in ended }
    }

    /** The single-watch link has no driver: its events end at once, nothing throws. */
    @Test fun theSingleWatchLinksEventsEndAtOnce(): Unit = runBlocking {
        assertEquals(emptyList<WatchEvent>(), withTimeout(2_000) { SingleWatchLink.single.events.toList() })
    }

    // 4. Sinks that name their watch

    @Test fun eachLinksWorkoutsAndNotificationSignalsNameTheirWatch(): Unit = runBlocking {
        val a = watch(A, "CASIO DW-H5600")
        val b = watch(B, "CASIO DW-H5600")
        val stored = CopyOnWriteArrayList<Pair<String, Int>>()
        val signals = CopyOnWriteArrayList<String>()
        for (l in listOf(a, b)) {
            l.api.keepWorkouts { watch, s -> stored += watch to s.slot; true }
            l.api.onWatchNotificationSignals({ signals += "start $it" }, { signals += "ended $it" })
        }
        fun session(slot: Int) = WorkoutSession(slot, 1, "run", null, null, 0, false, 1, WorkoutSummary(), emptyList(), emptyList())
        assertTrue(a.transfers.workouts.sink!!(session(1)))
        assertTrue(b.transfers.workouts.sink!!(session(2)))
        assertEquals(listOf(A to 1, B to 2), stored.toList())
        // A's watch starts its notification list (`3D 00`); B's link ends.
        deliver(a, "0x3D 00")
        b.onGattLost()
        waitUntil("both signals") { signals.size >= 2 }
        assertEquals(listOf("start $A", "ended $B"), signals.toList())
        // A link whose address is not set yet: its key.
        val c = readyLink(links, "AB:00:00:00:00:03", FakeGatt())
        c.api.keepWorkouts { watch, _ -> stored += watch to 3; true }
        c.transfers.workouts.sink!!(session(3))
        assertEquals("AB:00:00:00:00:03" to 3, stored.last())
    }

    // 5. RunActions names its watch

    @Test fun runActionsCarriesTheAddressOfTheWatchThatAsked(): Unit = runBlocking {
        val a = watch(A, "CASIO DW-H5600")
        val b = watch(B, "CASIO DW-H5600")
        assertTrue("an always-connected model", a.watchInfo.alwaysConnected)
        val seen = CopyOnWriteArrayList<String?>()
        // The subscription's actions run on the main dispatcher.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sub = ProgressEvents.subscribe(arrayOf(EventAction("RunActions") { seen += ProgressEvents.getAddress("RunActions") }))
        try {
            deliver(b, "0x0A 02")
            deliver(a, "0x0A 02")
            waitUntil("both RunActions") { seen.contains(A) && seen.contains(B) }
            assertEquals(listOf(B, A), seen.filter { it == A || it == B })
        } finally {
            sub.close()
            Dispatchers.resetMain()
        }
    }

    // 6. Raw settings reads by request

    /** An activity's item (`54 …`) and a tide unit (`2E …`) read on each link: each takes only its own watch's answer. */
    @Test fun multiByteSettingReadsRunOnEachLink(): Unit = runBlocking {
        val gattA = FakeGatt()
        val gattB = FakeGatt()
        val a = watch(A, "CASIO DW-H5600", gattA)
        val b = watch(B, "CASIO DW-H5600", gattB)
        fun replies(tag: Int): (WatchChannel, ByteArray) -> String? = { _, f ->
            when (f[0].toInt() and 0xFF) {
                0x54 -> "0x54 %02X %02X %02X".format(f[1], f[2], tag)
                0x2E -> "0x2E %02X %02X".format(f[1], tag)
                else -> null
            }
        }
        answering(a, gattA, replies(0xAA))
        answering(b, gattB, replies(0xBB))
        val item = byteArrayOf(0x54, 0x03, 0x40)
        val itemA = async { a.api.readSetting(item) { it.size > 2 && it[1] == item[1] && it[2] == item[2] } }
        val itemB = async { b.api.readSetting(item, fresh = true) { it.size > 2 && it[1] == item[1] } }
        val tideA = async { a.api.readSetting(byteArrayOf(0x2E, 0x02)) { it.size > 2 && it[1] == 0x02.toByte() } }
        assertEquals("54 03 40 AA", hex(withTimeout(10_000) { itemA.await() }.frame))
        assertEquals("54 03 40 BB", hex(withTimeout(10_000) { itemB.await() }.frame))
        assertEquals("2E 02 AA", hex(withTimeout(10_000) { tideA.await() }.frame))
        assertTrue("A's requests went out on A", gattA.writes().containsAll(listOf("w 54 03 40", "w 2E 02")))
        assertFalse("A's tide read reached B", gattB.writes().contains("w 2E 02"))

        // A refusal names its status.
        answering(a, gattA) { _, f -> if (f[0] == 0x2E.toByte()) "0xFF 2E 03" else null }
        assertEquals("watch refused: status 03", withTimeout(5_000) { a.api.readSetting(byteArrayOf(0x2E, 0x06)) }.failure)
        // The per-code lock is each watch's own: B's is free while A holds its own.
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val holder = async { a.api.withSettingLock(0x2E) { held.await() } }
        assertEquals(1, withTimeout(2_000) { b.api.withSettingLock(0x2E) { 1 } })
        held.complete(Unit)
        withTimeout(2_000) { holder.await() }
        // B's watch answers while A's read waits: A takes nothing of it and ends without an answer.
        answering(a, gattA) { _, _ -> null }
        val waiting = async { a.api.readSetting(byteArrayOf(0x2E, 0x05), timeoutMs = 500) }
        waitUntil("A's request out") { gattA.writes().contains("w 2E 05") }
        deliver(b, "0x2E 05 BB")
        val reply = withTimeout(5_000) { waiting.await() }
        assertNull("B's answer completed A's read", reply.frame)
        assertTrue(reply.failure.orEmpty().contains("did not answer"))
    }

    private fun hex(b: ByteArray?): String? = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
