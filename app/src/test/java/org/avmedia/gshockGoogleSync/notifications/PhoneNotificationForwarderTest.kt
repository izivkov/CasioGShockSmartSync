package org.avmedia.gshockGoogleSync.notifications

import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockGoogleSync.watch.KeyValueStore
import org.avmedia.gshockGoogleSync.watch.WatchStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * After re-pairing, phone notifications stopped and the App log said nothing at all. Each forwarded
 * notification now has one line; a watch without notifications gets none; lost notification access is shown.
 */
class PhoneNotificationForwarderTest {
    private class Mem : KeyValueStore {
        val m = HashMap<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
        override fun delete(key: String) { m.remove(key) }
        override fun keys(): Set<String> = m.keys.toSet()
    }

    private val own = "org.avmedia.gshockGoogleSync"
    private val gbx = "gshock-aaaaaaaaaa01"
    private val ocw = "gshock-bbbbbbbbbb02"
    private val chat = PostedNotification("com.chat", flags = 0, importance = 4)
    private val kv = Mem()
    private val settings = PhoneNotificationSettings(kv, WatchStore(kv, pickLegacyOwner = { gbx }))
    private val logs = ArrayList<String>()
    private var watch = gbx
    private var supported = true
    private var now = 0L
    private val forwarder = PhoneNotificationForwarder(settings, { supported }, { watch }, { logs += it }, clock = { now })

    @Test fun eachNotificationHasOneLineWithTheAppAndNoText() {
        assertTrue(forwarder.decide(chat, "Chat", own))
        assertEquals(listOf("Phone notification from Chat: sent"), logs)
        settings.setMode(gbx, PhoneNotificationMode.SELECTED)
        assertFalse(forwarder.decide(chat, "Chat", own))
        assertEquals("Phone notification from Chat: skipped (app not chosen)", logs.last())
    }

    @Test fun theSameSkipIsNotRepeatedForAMinute() {
        settings.setMode(gbx, PhoneNotificationMode.SELECTED)
        settings.setAllowed(gbx, "com.music", true)
        val music = PostedNotification("com.music", PhoneNotificationPolicy.FLAG_ONGOING_EVENT, 4)
        repeat(5) { forwarder.decide(music, "Music", own) }
        assertEquals(1, logs.size)
        now = 61_000L
        forwarder.decide(music, "Music", own)
        assertEquals(2, logs.size)
    }

    @Test fun aWatchWithoutNotificationsGetsNoWriteAndOneLinePerSession() {
        watch = ocw
        supported = false
        repeat(3) { assertFalse(forwarder.decide(chat, "Chat", own)) }
        assertEquals(1, logs.size)
        assertTrue(logs[0], logs[0].contains("cannot show"))
        forwarder.newSession()
        forwarder.decide(chat, "Chat", own)
        assertEquals(2, logs.size)
    }

    @Test fun eachWatchUsesItsOwnChoice() {
        settings.setMode(gbx, PhoneNotificationMode.OFF)
        assertFalse(forwarder.decide(chat, "Chat", own))
        watch = "gshock-cccccccccc03"
        assertTrue(forwarder.decide(chat, "Chat", own))
    }

    @Test fun accessOffIsShownAndLoggedOnce() {
        var granted = false
        val access = NotificationAccessCheck({ granted }, { logs += it })
        assertNotNull(access.warning(PhoneNotificationMode.ALL))
        assertNotNull(access.warning(PhoneNotificationMode.SELECTED))
        assertEquals(1, logs.size)
        assertTrue(logs[0], logs[0].contains("notification access"))
        assertNull("off needs no access", access.warning(PhoneNotificationMode.OFF))
        granted = true
        assertNull(access.warning(PhoneNotificationMode.ALL))
    }

    /** "Choose apps" froze the screen for seconds; the list is read off the main thread, once. */
    @Test fun theAppListIsReadOffTheCallersThreadAndOncePerSession() = runBlocking {
        val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        var loads = 0
        var loadedOn: Thread? = null
        val cache = SessionListCache(io) { loads++; loadedOn = Thread.currentThread(); listOf(AppEntry("a", "A")) }
        assertEquals(1, cache.get().size)
        assertEquals(1, cache.get().size)
        assertEquals(1, loads)
        assertNotEquals(Thread.currentThread(), loadedOn)
        io.close()
    }

    private fun call(content: String, flags: Int = 0) =
        PostedNotification("nl.voipgrid.vialer", flags, importance = 4, key = "0|nl.voipgrid.vialer|1|null|10123", content = content)

    @Test fun anUpdateOfACallNotificationDoesNotBeepAgain() {
        assertTrue(forwarder.decide(call("Incoming call\nJan"), "Vialer", own))
        now = 1_000L
        assertFalse(forwarder.decide(call("Incoming call\nJan"), "Vialer", own))
        now = 2_000L
        assertFalse(forwarder.decide(call("Ongoing call\nJan"), "Vialer", own))
        now = 120_000L
        assertFalse(forwarder.decide(call("Ongoing call\nJan"), "Vialer", own))
        assertEquals(1, logs.count { it.endsWith("sent") })
    }

    @Test fun onlyAlertOnceIsRespected() {
        assertTrue(forwarder.decide(call("a"), "Vialer", own))
        now = 60_000L
        assertFalse(forwarder.decide(call("b", PhoneNotificationPolicy.FLAG_ONLY_ALERT_ONCE), "Vialer", own))
    }

    @Test fun newContentAlertsAgainAfterAWhile() {
        assertTrue(forwarder.decide(call("message 1"), "Chat", own))
        now = 31_000L
        assertTrue(forwarder.decide(call("message 2"), "Chat", own))
    }

    @Test fun afterRemovalTheNextCallBeepsAgain() {
        val first = call("Incoming call\nJan")
        assertTrue(forwarder.decide(first, "Vialer", own))
        forwarder.removed(first.key)
        now = 5_000L
        assertTrue(forwarder.decide(call("Incoming call\nPiet"), "Vialer", own))
    }

    @Test fun withoutAKeyEveryPostIsSentAsBefore() {
        assertTrue(forwarder.decide(chat, "Chat", own))
        assertTrue(forwarder.decide(chat, "Chat", own))
    }
}
