package org.avmedia.gshockapi.link

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.avmedia.gshockapi.log.TestLog

/**
 * The keep-alive's and the setup's writes answer a frame of their own link: a drop ends them, and none goes out on the
 * next link (an old `49 01`, `0x11` or `39 03` before that link's own `0x10` exchange).
 */
class SetupWritesEndWithLinkTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(15)

    private val links = testLinks()

    @Test fun writesQueuedOnALinkThatDroppedAreNotMadeOnTheNext() = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(links, "D", gatt)
        val air = CompletableDeferred<Unit>()
        gatt.hold = air
        // The first write is on the air, two more wait behind it.
        link.connection.keepAlive.onCheck("49 00")
        waitUntil("49 01 on the air") { gatt.writes() == listOf("w 49 01") }
        link.connection.keepAlive.onSetup("47 02")
        link.connection.keepAlive.writer.writeAllFeatures(byteArrayOf(0x39, 0x03))
        link.connection.keepAlive.writer.request(0x11)
        link.onGattLost()
        // A frame handled after the drop asks nothing either.
        link.connection.keepAlive.onCheck("49 00")
        air.complete(Unit)
        gatt.hold = null
        check(link.onGattReady().await().ok)
        delay(300)
        assertEquals("only the write that was on the air", listOf("w 49 01"), gatt.writes())
        // The new link's own writes go out.
        link.connection.keepAlive.onCheck("49 00")
        waitUntil("49 01 on the new link") { gatt.writes() == listOf("w 49 01", "w 49 01") }
    }
}
