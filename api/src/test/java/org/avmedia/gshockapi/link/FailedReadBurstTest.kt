package org.avmedia.gshockapi.link

import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.log.TestLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A settings read whose request went out but got no answer (the link ended under it) is not a read in the sync's line. */
class FailedReadBurstTest {
    init { TestLog.install() }

    @Test fun aReadTheLinkEndedUnderIsCountedAsFailed() = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(testLinks(), "AB:00:00:00:00:57", gatt)
        // The watch's own setup is done: the connection setup's hold ends with it.
        link.connection.keepAlive.onSetup("47 01")
        waitUntil("the setup's stretch ended", ms = 5_000) { !link.fast.held }
        gatt.down = true
        val reply = link.rawSettings.read(org.avmedia.gshockapi.io.LinkRawSettings.requestFor(0x20), 2_000, fresh = true)
        assertNull(reply.frame)
        waitUntil("the read's stretch ended", ms = 5_000) { !link.fast.held && link.fast.last?.what == "settings read" }
        val burst = link.fast.last!!
        assertEquals(0, burst.reads)
        assertEquals(1, burst.failed)
        assertTrue(burst.summary(), burst.summary().startsWith("settings read: 0 reads (1 failed), 0 writes"))
    }
}
