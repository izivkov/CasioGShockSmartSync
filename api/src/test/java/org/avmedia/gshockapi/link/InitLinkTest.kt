package org.avmedia.gshockapi.link

import android.bluetooth.BluetoothDevice
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.InitCheck
import org.avmedia.gshockapi.ble.Connection
import org.avmedia.gshockapi.ble.ConnectionState
import org.avmedia.gshockapi.ble.GShock
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.ble.IDataReceived
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * An init belongs to the link it began on: when that link ends or is replaced it ends quietly, releases nothing and says
 * nothing for the next link, which gets an init of its own. A silent link that is still up is released.
 */
class InitLinkTest {
    private val address = "AA:BB:CC:DD:EE:71"
    private val gatt = FakeGatt()
    private val manager = FakeManager()
    private val events = CopyOnWriteArrayList<String>()

    /** Kind 14: the watch came back by itself. */
    private val kind14 = "0x10 17 62 07 38 85 CD 7F 0E 03 0F FF FF FF FF 24 00 00 00"

    private class FakeManager : GShock {
        @Volatile var releases = 0
        override var connectionState = ConnectionState.CONNECTED
        override suspend fun connect(device: BluetoothDevice, onConnected: (String, String) -> Unit) = Unit
        override fun release() { releases++; connectionState = ConnectionState.DISCONNECTED }
        override fun close() = Unit
        override fun setDataCallback(dataCallback: IDataReceived?) = Unit
        override fun currentDataCallback(): IDataReceived? = null
        override fun enableNotifications() = Unit
        override suspend fun write(handle: GetSetMode, data: ByteArray) = Unit
        override suspend fun writeChecked(handle: GetSetMode, data: ByteArray) = false
        override fun isServiceSupported(handle: GetSetMode) = true
    }

    @Before fun start() {
        TestLog.install()
        // The connection's first use gives the single-watch link its radio: put back, other tests' frames must not reach it.
        val single = org.avmedia.gshockapi.casio.WatchLink.single
        val before = single.gatt
        Connection.linkOf(address)
        single.gatt = before
        TestLog.clear()
    }

    @After fun end() = Connection.disconnect(address)

    private suspend fun linkUp(): WatchLink {
        val link = readyLink(Connection.links, address, gatt)
        link.connection.setup.busy = { true } // the kind is noted, no setup writes start
        Connection.keepForTest(address, manager, link)
        return link
    }

    /** The link ends and the watch comes back on the same connection, as its manager reports them. */
    private suspend fun relink(link: WatchLink, away: () -> Unit = {}) {
        link.onGattLost()
        away()
        link.connection.setup.reset()
        check(link.onGattReady().await().ok)
    }

    /** An init of [link] on the link that is up now, with what follows it, as the API runs it. */
    private suspend fun init(link: WatchLink, number: Int = link.api.linkNumber): Boolean =
        InitCheck.finish(link.api.initialize(number), { Connection.disconnectLink(link, number) }) { e, _ -> events += e }

    private fun lines(part: String) = TestLog.recentEvents().count { part in it }

    @Test fun anInitWhoseLinkWasReplacedLeavesTheNewLinkAlone() = runBlocking {
        val link = linkUp()
        val old = async(Dispatchers.Default) { init(link) }
        waitUntil("the init asks") { gatt.writes().isNotEmpty() }
        relink(link)
        // The new link's kind answer is not the old init's.
        deliver(link, kind14)
        assertFalse(withTimeout(2_000) { old.await() })
        assertEquals(0, manager.releases)
        assertSame(link, Connection.linkOf(address))
        assertEquals(LinkState.READY, link.state.value)
        assertEquals(emptyList<String>(), events.toList())
        assertEquals(1, lines(InitCheck.LINK_ENDED))
        assertEquals(0, lines("answered nothing"))
    }

    @Test fun anInitWhoseLinkEndedWithNoNewOneEndsQuietly() = runBlocking {
        val link = linkUp()
        val old = async(Dispatchers.Default) { init(link) }
        waitUntil("the init asks") { gatt.writes().isNotEmpty() }
        link.onGattLost()
        assertFalse(withTimeout(2_000) { old.await() })
        // Its connection stays: the watch comes back on it by itself.
        assertEquals(0, manager.releases)
        assertSame(link, Connection.linkOf(address))
        assertEquals(emptyList<String>(), events.toList())
        assertEquals(1, lines(InitCheck.LINK_ENDED))
        assertEquals(0, lines("answered nothing"))
        // One asked while the link is away asks nothing and ends too.
        val asked = gatt.writes().size
        assertFalse(withTimeout(1_000) { init(link) })
        assertEquals(asked, gatt.writes().size)
        assertEquals(0, manager.releases)
    }

    @Test fun aSilentLinkThatIsStillUpIsReleased() = runTest {
        val link = linkUp()
        assertFalse(init(link))
        assertEquals(1, manager.releases)
        assertNull(Connection.linkOf(address))
        assertNull(Connection.links[address])
        assertEquals(listOf("ConnectionFailed"), events.toList())
        assertEquals(1, lines("answered nothing"))
        assertEquals(0, lines(InitCheck.LINK_ENDED))
        // A connect after it gets a link of its own, not the closed one.
        assertNotSame(link, Connection.links.open(address, gatt))
        Connection.links.close(address)
    }

    @Test fun theNewLinksOwnInitCompletes() = runBlocking {
        val link = linkUp()
        val old = async(Dispatchers.Default) { init(link) }
        waitUntil("the init asks") { gatt.writes().isNotEmpty() }
        // The watch answers from the new link on: its kind and its app information.
        relink(link) {
            answering(link, gatt) { channel, frame ->
                if (channel != WatchChannel.READ_REQUEST) null
                else when (frame[0].toInt()) { 0x10 -> kind14; 0x22 -> "0x22 01 02 03 04 05 06 07 08 09 0A 01"; else -> null }
            }
        }
        assertFalse(withTimeout(2_000) { old.await() })
        assertTrue(withTimeout(12_000) { init(link) })
        assertEquals(listOf("ButtonPressedInfoReceived", "WatchInitializationCompleted"), events.toList())
        assertEquals(0, manager.releases)
    }

    /** The silence was judged, then the link was replaced before the release: the new one is not closed. */
    @Test fun aReleaseThatComesAfterTheRelinkClosesNothing() = runBlocking {
        val link = linkUp()
        val number = link.api.linkNumber
        val silent = InitCheck.decide(null, automatic = false, kindKnown = false)
        relink(link)
        assertFalse(InitCheck.finish(silent, { Connection.disconnectLink(link, number) }) { e, _ -> events += e })
        assertEquals(0, manager.releases)
        assertSame(link, Connection.linkOf(address))
        assertEquals(emptyList<String>(), events.toList())
        assertEquals(1, lines(InitCheck.LINK_ENDED))
    }

    /** The next link cannot start between the look and the taking: its start waits for them. */
    @Test fun aNewLinksStartWaitsForTheLook() = runBlocking {
        val setup = linkUp().connection.setup
        val number = setup.linkNumber
        var start: kotlinx.coroutines.Deferred<Unit>? = null
        val ran = withContext(Dispatchers.IO) {
            setup.ifOnLink(number) {
                start = async(Dispatchers.Default) { setup.reset() }
                Thread.sleep(150)
                assertEquals(number, setup.linkNumber)
                assertFalse(start!!.isCompleted)
            }
        }
        assertTrue(ran)
        withTimeout(2_000) { start!!.await() }
        delay(1)
        assertFalse(setup.ifOnLink(number) { error("another link") })
    }
}
