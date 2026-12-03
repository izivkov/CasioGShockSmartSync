package org.avmedia.gshockapi.casio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.ble.GetSetMode
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchQueueTest {
    @Test
    fun clearingPendingReadReportsLinkReasonInsteadOfWatchRefusal() = runBlocking {
        val requestSent = CompletableDeferred<Unit>()
        val queue =
            WatchQueue(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                transport = WatchTransport { _, _ ->
                    requestSent.complete(Unit)
                    true
                },
            )

        val result = queue.enqueue(GetSetMode.GET, byteArrayOf(0x13))
        requestSent.await()
        queue.clear("The link to the watch was closed.")

        assertEquals("The link to the watch was closed.", result.await().reason)
    }
}
