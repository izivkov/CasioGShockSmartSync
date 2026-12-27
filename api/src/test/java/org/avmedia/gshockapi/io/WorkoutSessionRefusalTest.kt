package org.avmedia.gshockapi.io

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.avmedia.gshockapi.log.TestLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.1.210, a workout read right after a LifeLog read: the poll answered `00 01 07` (preparing), then `00 00 00`; in place of
 * the `00 1C` echo DRSP gave `00 FE FF FF FF FF FF` and the read waited until the link dropped. [FakeWatch] with the first
 * poll answered `00 01 07` ([preparing]) and the first [refusals] session requests answered `00 FE`; [echoes] false: no echo.
 */
private class RefusingWatch(
    private val inbox: Channel<WorkoutMsg>,
    private val preparing: Boolean,
    private val refusals: Int,
    private val echoes: Boolean = true,
) : WorkoutLink {
    private val inner = FakeWatch(inbox)
    val writes = mutableListOf<String>()
    private var polls = 0
    private var sessions = 0

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    override fun bulk(data: ByteArray) {
        writes += "bulk " + hex(data)
        if (data.size == 3 && data.all { it.toInt() == 0 } && preparing && polls++ == 0) {
            inbox.trySend(WorkoutMsg(H5600Channel.CONVOY, byteArrayOf(0, 1, 7)))
            return
        }
        inner.bulk(data)
    }

    override fun drsp(data: ByteArray) {
        writes += "drsp " + hex(data)
        if (data.size == 10 && data[0].toInt() == 0 && data[1].toInt() == 0x1C) {
            if (sessions++ < refusals) {
                inbox.trySend(WorkoutMsg(H5600Channel.DRSP, byteArrayOf(0, 0xFE.toByte(), -1, -1, -1, -1, -1)))
                return
            }
            if (!echoes) return
        }
        inner.drsp(data)
    }

    val sessionRequests get() = writes.count { it == "drsp 00 1C 00 00 00 00 00 00 00 00" }
}

class WorkoutSessionRefusalTest {
    init { TestLog.install() }

    @Test fun aRefusalWhileThePollSaidPreparingIsAskedOnceMoreAndTheReadGoesOn() = runTest {
        val inbox = Channel<WorkoutMsg>(Channel.UNLIMITED)
        val watch = RefusingWatch(inbox, preparing = true, refusals = 1)
        val result = WorkoutTransfer(watch, inbox, sink = { true }).run()
        assertNull(result.error)
        assertEquals(1, result.downloaded)
        assertEquals("the session asked again after ready", 2, watch.sessionRequests)
    }

    @Test fun aSecondRefusalEndsTheStartWithAbortAndCloseSequence() = runTest {
        val inbox = Channel<WorkoutMsg>(Channel.UNLIMITED)
        val watch = RefusingWatch(inbox, preparing = true, refusals = 5)
        val result = WorkoutTransfer(watch, inbox, sink = { true }).run()
        assertTrue(result.error.orEmpty(), result.error.orEmpty().contains("refused the session"))
        assertTrue(result.refused)
        assertEquals(2, watch.sessionRequests)
        assertTrue("close sequence: ${watch.writes}", watch.writes.contains("bulk 04 01 30 01 40 01 04 00 DC 05"))
        assertEquals("drsp 03 1C", watch.writes.last())
        assertTrue("ended within seconds, not at the link drop: $currentTime", currentTime < 10_000L)
    }

    @Test fun theCloseSequenceAsksTheIdleShapeSetForTransferEnds() = runTest {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        try {
            val inbox = Channel<WorkoutMsg>(Channel.UNLIMITED)
            val watch = RefusingWatch(inbox, preparing = true, refusals = 5)
            WorkoutTransfer(watch, inbox, sink = { true }).run()
            assertTrue("close sequence: ${watch.writes}", watch.writes.contains("bulk 04 01 F0 00 F0 00 00 00 DC 05"))
        } finally {
            TransferEndLink.shape = { LinkIdleShape.DEFAULT }
        }
    }

    @Test fun noEchoAfterReadyEndsTheStartWithinItsLimit() = runTest {
        val inbox = Channel<WorkoutMsg>(Channel.UNLIMITED)
        val watch = RefusingWatch(inbox, preparing = true, refusals = 0, echoes = false)
        val result = WorkoutTransfer(watch, inbox, sink = { true }).run()
        assertTrue(result.error.orEmpty(), result.error.orEmpty().contains("no 00 1C echo"))
        assertEquals("asked once more 2 s after ready", 2, watch.sessionRequests)
        assertTrue(watch.writes.contains("bulk 04 01 30 01 40 01 04 00 DC 05"))
        assertEquals("drsp 03 1C", watch.writes.last())
        assertTrue("$currentTime", currentTime <= WorkoutTransfer.ECHO_AFTER_READY_MS + 2 * 5_000L + 2_000L)
    }

    @Test fun aWatchThatEchoesAtOnceIsAskedOnce() = runTest {
        val inbox = Channel<WorkoutMsg>(Channel.UNLIMITED)
        val watch = RefusingWatch(inbox, preparing = false, refusals = 0)
        assertNull(WorkoutTransfer(watch, inbox, sink = { true }).run().error)
        assertEquals(1, watch.sessionRequests)
        assertFalse(WorkoutTransfer.isSessionRefusal(byteArrayOf(0, 0x1C)))
        assertTrue(WorkoutTransfer.isSessionRefusal(byteArrayOf(0, 0xFE.toByte(), -1)))
    }
}
