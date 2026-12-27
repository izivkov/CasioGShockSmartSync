package org.avmedia.gshockapi.io

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A wire whose read requests wait for their turn ([turn]) behind another job, as on a busy link. */
private class QueuedSettingLink : SettingLink {
    val turn = CompletableDeferred<Unit>()
    val requests = ArrayList<List<Int>>()
    var onRequest: (ByteArray) -> Unit = {}

    override fun sendRequest(bytes: ByteArray) {
        requests += bytes.map { it.toInt() and 0xFF }
        onRequest(bytes)
    }

    override suspend fun sendRequestChecked(bytes: ByteArray, onSent: () -> Boolean): String? {
        turn.await()
        if (onSent()) sendRequest(bytes)
        return null
    }

    override fun sendPacket(packet: IntArray) {}

    override suspend fun sendChecked(bytes: ByteArray): Boolean = true
}

/**
 * A settings read takes only answers to its own request: none while that request still waits for its turn (the answer
 * then is another job's, such as the LifeLog setup's GET 43), and a reader that joined it with a shorter time limit
 * fails only itself.
 */
class RawSettingTurnTest {
    private val link = QueuedSettingLink()

    @Before fun install() {
        RawSettingIO.link = link
        RawSettingIO.settleMs = 0
    }

    @After fun release() {
        RawSettingIO.link = RawSettingIO.linkWire
        RawSettingIO.settleMs = 1_000L
    }

    @Test fun anAnswerBeforeTheReadsOwnRequestWentOutIsLeftToItsOwner() = runBlocking {
        val read = async { RawSettingIO.read(byteArrayOf(0x43), 2_000) }
        delay(100)
        // Another job's GET 43 is answered while this read waits for its turn: it goes on to that job.
        assertFalse("not taken by the waiting read", RawSettingIO.offer("0x43 40 1F 00"))
        assertFalse(read.isCompleted)
        link.onRequest = { RawSettingIO.offer("0x43 01 02 00") }
        link.turn.complete(Unit)
        assertArrayEquals(byteArrayOf(0x43, 1, 2, 0), read.await().frame)
        assertEquals(1, link.requests.size)
    }

    @Test fun aJoinerThatTimesOutDoesNotFailTheReadItJoined() = runBlocking {
        link.turn.complete(Unit)
        val owner = async { RawSettingIO.read(byteArrayOf(0x51), 2_000) }
        while (link.requests.isEmpty()) delay(5)
        val joiner = async { RawSettingIO.read(byteArrayOf(0x51), 100) }
        assertNull("the joiner ends at its own limit", joiner.await().frame)
        assertFalse("the read it joined goes on", owner.isCompleted)
        assertEquals("the joiner asked nothing of its own", 1, link.requests.size)
        assertTrue(RawSettingIO.offer("0x51 07 08"))
        assertArrayEquals("the owner still gets the late answer", byteArrayOf(0x51, 7, 8), owner.await().frame)
    }
}
