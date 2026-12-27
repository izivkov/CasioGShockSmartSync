package org.avmedia.gshockapi.casio

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Notification texts: chunks of MTU - 4 (20 before the MTU is known), spaced, held back while the watch or a transfer says stop. */
class NotificationSenderTest {
    private val written = CopyOnWriteArrayList<Int>()
    private var transferRunning = false

    @Before fun install() {
        NotificationGate.reset()
        NotificationSender.spacingMs = 1
        NotificationSender.holdPollMs = 5
        NotificationSender.holdLimitMs = 2_000
        NotificationSender.busy = { transferRunning }
        NotificationSender.writer = { written += it.size; true }
    }

    @After fun restore() {
        NotificationGate.reset()
        NotificationSender.spacingMs = 2_000
        NotificationSender.holdPollMs = 500
        NotificationSender.holdLimitMs = 10 * 60_000L
        NotificationSender.busy = { org.avmedia.gshockapi.io.H5600HealthIO.isActive || org.avmedia.gshockapi.io.H5600WorkoutIO.isActive }
        NotificationSender.writer = { WatchLink.writeChecked(org.avmedia.gshockapi.ble.GetSetMode.NOTIFY, it) }
    }

    private fun waitFor(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 3_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out; written=$written" }
            Thread.sleep(5)
        }
    }

    @Test fun twentyByteChunksUntilTheMtuIsKnown() = runBlocking {
        NotificationSender.send(ByteArray(50)).join()
        assertEquals(listOf(20, 20, 10), written.toList())
    }

    @Test fun theChunkIsTheMtuFromTheConditionMinusFour() = runBlocking {
        NotificationGate.onCondition("0x28 00 00 00 00 B9 00 00 00 00")
        NotificationSender.send(ByteArray(200)).join()
        assertEquals(listOf(181, 19), written.toList())
    }

    @Test fun aFailedWriteDropsTheRest() = runBlocking {
        NotificationSender.writer = { written += it.size; false }
        NotificationSender.send(ByteArray(50)).join()
        assertEquals(listOf(20), written.toList())
    }

    @Test fun heldBackWhileTheWatchHasPausedItAndSentAfterTheStartCommand() {
        NotificationGate.onManager("0x3D 11")
        val job = NotificationSender.send(ByteArray(30))
        Thread.sleep(100)
        assertTrue(written.isEmpty())
        NotificationGate.onManager("0x3D 02")
        waitFor { written.size == 2 }
        runBlocking { job.join() }
        assertEquals(listOf(20, 10), written.toList())
    }

    @Test fun heldBackWhileATransferRunsAndSentAfterIt() {
        transferRunning = true
        val job = NotificationSender.send(ByteArray(10))
        Thread.sleep(100)
        assertTrue(written.isEmpty())
        transferRunning = false
        runBlocking { job.join() }
        assertEquals(listOf(10), written.toList())
    }

    @Test fun theValueOfOurOwnReadIsNotACommand() {
        NotificationGate.onManager("0x3D 30 00 02 01")
        assertTrue(NotificationGate.allowed())
    }

    // A plugin's text was reported "done" before anything was written; the caller now gets how it ended.
    @Test fun aSentTextSaysSent() = runBlocking {
        assertEquals(NotificationSender.Outcome.SENT, NotificationSender.send(ByteArray(30)).await())
    }

    @Test fun aFailedChunkSaysWriteFailed() = runBlocking {
        NotificationSender.writer = { written += it.size; false }
        assertEquals(NotificationSender.Outcome.WRITE_FAILED, NotificationSender.send(ByteArray(30)).await())
    }

    @Test fun aTextHeldTooLongSaysSo() = runBlocking {
        NotificationSender.holdLimitMs = 50
        NotificationGate.onManager("0x3D 11")
        assertEquals(NotificationSender.Outcome.HELD_TOO_LONG, NotificationSender.send(ByteArray(10)).await())
        assertTrue(written.isEmpty())
    }

    @Test fun anEmptyTextIsNotSent() = runBlocking {
        assertEquals(NotificationSender.Outcome.EMPTY, NotificationSender.send(ByteArray(0)).await())
    }

    // A delete and the text that takes its place are one unit: a pause the watch says after the delete went out does
    // not hold the text back (the watch would keep the delete alone).
    @Test fun aPauseAfterTheFirstOfAUnitDoesNotHoldTheRest() = runBlocking {
        NotificationSender.writer = { written += it.size; if (written.size == 1) NotificationGate.onManager("0x3D 11"); true }
        val outcomes = WatchLink.notifications.sender.sendTogether(listOf(ByteArray(7), ByteArray(12))).await()
        assertEquals(listOf(NotificationSender.Outcome.SENT, NotificationSender.Outcome.SENT), outcomes)
        assertEquals(listOf(7, 12), written.toList())
    }

    @Test fun aUnitHeldBeforeItsFirstGoesOutWholeAfterTheStartCommand() {
        NotificationGate.onManager("0x3D 11")
        val unit = WatchLink.notifications.sender.sendTogether(listOf(ByteArray(7), ByteArray(12)))
        Thread.sleep(100)
        assertTrue(written.isEmpty())
        NotificationGate.onManager("0x3D 02")
        runBlocking { unit.await() }
        assertEquals(listOf(7, 12), written.toList())
    }

    @Test fun aFailedFirstEndsTheUnit() = runBlocking {
        NotificationSender.writer = { written += it.size; false }
        val outcomes = WatchLink.notifications.sender.sendTogether(listOf(ByteArray(7), ByteArray(12))).await()
        assertEquals(listOf(NotificationSender.Outcome.WRITE_FAILED), outcomes)
        assertEquals(listOf(7), written.toList())
    }

    // A text held by a pause whose sender stopped waiting (the link ended) never goes out, also not after a later start
    // command: it went out ahead of the next link's own delete before.
    @Test fun aHeldTextWhoseSenderStoppedWaitingIsNeverWritten() {
        NotificationGate.onManager("0x3D 11")
        val held = NotificationSender.send(ByteArray(9))
        val heldUnit = WatchLink.notifications.sender.sendTogether(listOf(ByteArray(7), ByteArray(12)))
        Thread.sleep(50)
        held.cancel()
        heldUnit.cancel()
        NotificationGate.onManager("0x3D 01")
        assertEquals(NotificationSender.Outcome.SENT, runBlocking { NotificationSender.send(ByteArray(5)).await() })
        Thread.sleep(50)
        assertEquals(listOf(5), written.toList())
    }
}
