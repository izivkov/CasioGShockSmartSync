package org.avmedia.gshockapi.link

import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.casio.MessageDispatcher
import org.avmedia.gshockapi.casio.WatchLink as SingleWatchLink
import org.avmedia.gshockapi.log.TestLog
import org.avmedia.gshockapi.protocols.H5600Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * There is no focus: the single-watch calls always run on the single-watch link, and a notification goes to the link
 * of the watch that sent it.
 */
@Suppress("DEPRECATION")
class FocusedLinkTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(15)

    private val links = testLinks()

    private val kind1 = "0x10 17 62 07 38 85 CD 7F 01 03 0F FF FF FF FF 24 00 00 00"

    @Test fun theFacadeIsAlwaysTheSingleWatchLink(): Unit = runBlocking {
        readyLink(links, "B", FakeGatt())
        assertSame(SingleWatchLink.single, SingleWatchLink.link)
        assertSame(SingleWatchLink.single, SingleWatchLink.receiving())
        assertSame(SingleWatchLink.single.api, SingleWatchLink.api)
    }

    @Test fun aNotificationOfARegistryWatchReachesItsOwnLink(): Unit = runBlocking {
        val a = readyLink(links, "A", FakeGatt())
        val b = readyLink(links, "B", FakeGatt())
        // A's manager delivers A's frame: the dispatcher routes it to A only.
        SingleWatchLink.deliveringFor(a) { MessageDispatcher.onReceived(kind1, H5600Protocol) }
        assertEquals(1, a.button.getConnectionKind())
        assertNull(b.button.getConnectionKind())
        // A registry link's own dispatcher, as its manager calls it.
        b.dispatcher.onReceived(kind1, H5600Protocol)
        assertEquals(1, b.button.getConnectionKind())
    }
}
