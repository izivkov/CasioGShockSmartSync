package org.avmedia.gshockapi.link

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.casio.NotificationSender
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** A text in several chunks and a link that drops between two of them: the watch never gets the rest alone. */
class NotificationLinkDropTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val links = testLinks()
    private val side = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() = side.cancel()

    private fun sizes(gatt: FakeGatt) = gatt.writes().map { it.split(' ').size - 1 }

    /** The link of [link] drops and comes back [awayMs] later, after the write number [after] of [gatt]. */
    private fun dropAfter(link: WatchLink, gatt: FakeGatt, after: Set<Int>, awayMs: Long = 60) {
        val count = AtomicInteger()
        gatt.onWrite = {
            if (count.incrementAndGet() in after) {
                side.launch {
                    delay(15) // the chunk's write result came, the next chunk waits for its spacing
                    link.onGattLost()
                    delay(awayMs)
                    link.onGattReady().await()
                }
            }
        }
    }

    /** The watch's start commands (3D 00, 01, 02) are handed on: the app sends its notifications again there. A pause or our own read's answer is not one. */
    @Test fun aStartCommandOfTheWatchIsHandedOn(): Unit = runBlocking {
        val link = readyLink(links, "S", FakeGatt())
        val starts = mutableListOf<Int>()
        link.notifications.gate.onStart = { starts += it }
        listOf("3D 11 00 02", "3D 30 00 02 01 00 03 00 2F 28", "3D 01 00 02", "3D 10", "3D 02", "3D 00", "3D 20").forEach(link.notifications.gate::onManager)
        assertEquals(listOf(1, 2, 0), starts)
    }

    /** A link that ends says how many texts it carried: the watch's list is empty after the next link. */
    @Test fun theLinkEndSaysHowManyTextsItCarried(): Unit = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(links, "N", gatt)
        link.notifications.sender.holdPollMs = 5
        TestLog.clear()
        withTimeout(10_000) { link.notifications.sender.send(ByteArray(10)).await() }
        withTimeout(10_000) { link.notifications.sender.send(ByteArray(12)).await() }
        var ended = 0
        link.notifications.onLinkEnded = { ended++ }
        link.onGattLost()
        assertEquals(1, ended)
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { it.contains("link ended, 2 notifications were sent since the last link") })
        TestLog.clear()
        link.onGattReady().await()
        link.onGattLost()
        assertTrue(TestLog.recentEvents().toString(), TestLog.recentEvents().any { it.contains("link ended, 0 notifications were sent since the last link") })
    }

    @Test fun aDropAfterTheFirstChunkSendsTheWholeTextOnceMoreOnTheNextLink(): Unit = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(links, "A", gatt)
        link.notifications.sender.spacingMs = 150
        link.notifications.sender.holdPollMs = 5
        dropAfter(link, gatt, after = setOf(1))
        TestLog.clear()
        val text = ByteArray(50) { it.toByte() }
        val outcome = withTimeout(10_000) { link.notifications.sender.send(text).await() }
        assertEquals(NotificationSender.Outcome.SENT, outcome)
        // The first chunk on the old link, then all three on the new one: never chunk two or three alone.
        assertEquals(listOf(20, 20, 20, 10), sizes(gatt))
        val sent = gatt.writes().drop(1).flatMap { w -> w.split(' ').drop(1).map { it.toInt(16).toByte() } }
        assertEquals("the text on the new link is the whole text", text.toList(), sent)
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { it.endsWith("notification text: the link dropped between two chunks, the whole text is sent once more") })
        assertTrue(lines.toString(), lines.any { it.contains("notification text sent (50 bytes)") })
    }

    /** A phone call that ended while its text waited for the link buzzed late on the next one. */
    @Test fun aTextCancelledWhileItWaitsForTheLinkIsNotWrittenOnTheNextOne(): Unit = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(links, "A", gatt)
        val sender = link.notifications.sender
        sender.holdPollMs = 5
        link.onGattLost()
        TestLog.clear()
        val ended = sender.send(ByteArray(12))
        val wanted = sender.send(ByteArray(14))
        delay(50)
        ended.cancel()
        delay(20)
        link.onGattReady().await()
        assertEquals(NotificationSender.Outcome.SENT, withTimeout(10_000) { wanted.await() })
        assertEquals("only the text still wanted", listOf(14), sizes(gatt))
        assertTrue(TestLog.recentEvents().toString(), TestLog.recentEvents().any { it.contains("its sender stopped waiting before it went out") })
    }

    @Test fun aTextCancelledAfterADropBetweenItsChunksIsNotSentOnceMore(): Unit = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(links, "A", gatt)
        val sender = link.notifications.sender
        sender.spacingMs = 100
        sender.holdPollMs = 5
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        gatt.onWrite = { first.complete(Unit) }
        val text = sender.send(ByteArray(50))
        first.await()
        delay(20)
        link.onGattLost()
        delay(150)
        text.cancel()
        link.onGattReady().await()
        assertEquals(NotificationSender.Outcome.SENT, withTimeout(10_000) { sender.send(ByteArray(12)).await() })
        assertEquals("its first chunk on the old link, then only the next text", listOf(20, 12), sizes(gatt))
    }

    /** On a link that is up a text on its way still goes out whole: half a text never stays on the watch. */
    @Test fun aTextCancelledBetweenItsChunksGoesOutWhole(): Unit = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(links, "A", gatt)
        val sender = link.notifications.sender
        sender.spacingMs = 50
        sender.holdPollMs = 5
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        gatt.onWrite = { first.complete(Unit) }
        val text = sender.send(ByteArray(50))
        first.await()
        text.cancel()
        assertEquals(NotificationSender.Outcome.SENT, withTimeout(10_000) { sender.send(ByteArray(12)).await() })
        assertEquals(listOf(20, 20, 10, 12), sizes(gatt))
    }

    @Test fun aSecondDropDropsTheTextAndSaysSo(): Unit = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(links, "A", gatt)
        link.notifications.sender.spacingMs = 150
        link.notifications.sender.holdPollMs = 5
        // The first chunk of the first try and the first chunk of the second try are each followed by a drop.
        dropAfter(link, gatt, after = setOf(1, 2))
        TestLog.clear()
        val outcome = withTimeout(10_000) { link.notifications.sender.send(ByteArray(50)).await() }
        assertEquals(NotificationSender.Outcome.WRITE_FAILED, outcome)
        assertEquals("only the two first chunks went out", listOf(20, 20), sizes(gatt))
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { it.endsWith("notification text: the link dropped again between two chunks") })
        assertTrue(lines.toString(), lines.any { it.endsWith("notification text dropped: a chunk write failed") })
    }

    @Test fun aTextThatFitsOneChunkIsNotSentTwice(): Unit = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(links, "A", gatt)
        dropAfter(link, gatt, after = setOf(1))
        val outcome = withTimeout(10_000) { link.notifications.sender.send(ByteArray(12)).await() }
        assertEquals(NotificationSender.Outcome.SENT, outcome)
        delay(200)
        assertEquals(listOf(12), sizes(gatt))
    }

    /** The last chunk's write result came and the link dropped right then: the whole text was sent once more and shown twice. */
    @Test fun aDropRightAfterTheLastChunkWentOutDoesNotSendTheTextTwice(): Unit = runBlocking {
        val link = readyLink(links, "A", FakeGatt())
        val sender = link.notifications.sender
        sender.spacingMs = 5
        sender.holdPollMs = 5
        val drops = AtomicInteger()
        val written = java.util.concurrent.CopyOnWriteArrayList<Int>()
        sender.linkDrops = { drops.get() }
        sender.writer = { chunk ->
            written += chunk.size
            if (written.size == 3) drops.incrementAndGet() // the watch has the chunk, then the link goes
            true
        }
        TestLog.clear()
        val outcome = withTimeout(10_000) { sender.send(ByteArray(50)).await() }
        assertEquals(NotificationSender.Outcome.SENT, outcome)
        assertEquals("the three chunks once", listOf(20, 20, 10), written.toList())
        assertTrue(TestLog.recentEvents().none { it.contains("the whole text is sent once more") })
    }

    /** A drop after a chunk in the middle is still what it was: the whole text once more. */
    @Test fun aDropAfterAMiddleChunkStillSendsTheWholeTextOnceMore(): Unit = runBlocking {
        val link = readyLink(links, "A", FakeGatt())
        val sender = link.notifications.sender
        sender.spacingMs = 5
        sender.holdPollMs = 5
        val drops = AtomicInteger()
        val written = java.util.concurrent.CopyOnWriteArrayList<Int>()
        sender.linkDrops = { drops.get() }
        sender.writer = { chunk ->
            written += chunk.size
            if (written.size == 2) drops.incrementAndGet()
            true
        }
        assertEquals(NotificationSender.Outcome.SENT, withTimeout(10_000) { sender.send(ByteArray(50)).await() })
        assertEquals(listOf(20, 20, 20, 20, 10), written.toList())
    }

    /** Texts handed over one after the other each started in a coroutine of their own: two could reach the watch swapped. */
    @Test fun textsGoOutInTheOrderTheyWereHandedOver(): Unit = runBlocking {
        val link = readyLink(links, "A", FakeGatt())
        val sender = link.notifications.sender
        sender.holdPollMs = 5
        val written = java.util.concurrent.CopyOnWriteArrayList<Int>()
        sender.writer = { chunk ->
            written += chunk[0].toInt()
            true
        }
        val order = (1..100).toList()
        val sent = order.map { n -> sender.send(ByteArray(4) { n.toByte() }) }
        withTimeout(20_000) { sent.forEach { it.await() } }
        assertEquals(order, written.toList())
    }
}
