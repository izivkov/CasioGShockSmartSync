package org.avmedia.gshockapi.io

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The LifeLog job's outbox wait ([receiveOrIdle]): a write that is queued just as the 200 ms idle turn ends is never lost
 * (a receive inside a timeout could take it and be cancelled in the same moment: the watch then waited for an echo or
 * a block ack that never went out, and the read stalled).
 */
class OutboxIdleReceiveTest {
    @Test fun anIdleTurnWithNothingQueuedEndsWithNull() = runBlocking {
        val outbox = Channel<Int?>(Channel.UNLIMITED)
        assertNull(outbox.receiveOrIdle(5))
    }

    @Test fun everyWriteQueuedAtTheEdgeOfAnIdleTurnIsReceivedInOrder() = runBlocking {
        val outbox = Channel<Int?>(Channel.UNLIMITED)
        val count = 3_000
        val got = ArrayList<Int>()
        withContext(Dispatchers.Default) {
            launch {
                for (i in 0 until count) {
                    // Around the end of a 1 ms turn, on another thread: the race the timeout lost writes in.
                    if (i % 3 == 0) delay(1)
                    outbox.trySend(i)
                }
                outbox.trySend(null)
            }
            while (true) {
                val r = outbox.receiveOrIdle(1) ?: continue
                got += r.getOrNull() ?: break
            }
        }
        assertEquals((0 until count).toList(), got)
    }
}
