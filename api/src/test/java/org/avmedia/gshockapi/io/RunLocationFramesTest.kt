package org.avmedia.gshockapi.io

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The workout's phone distance (0x48): the watch's commands and the phone's 16-byte answers. */
class RunLocationFramesTest {
    @After
    fun clear() {
        RunLocationFrames.listener = null
    }

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    @Test
    fun answers() {
        assertEquals("48 03 00 C8 00 14 0A 00 00 34 01 40 01 01 00 DC 05", hex(RunLocationFrames.answer(RunLocationFrames.READY)))
        val distance = RunLocationFrames.answer(RunLocationFrames.DISTANCE, 0x1234)
        assertEquals("48 05 00 C8 00 14 0A 34 12 34 01 40 01 01 00 DC 05", hex(distance))
        val capped = RunLocationFrames.answer(RunLocationFrames.DISTANCE, 70_000)
        assertEquals("48 05 00 C8 00 14 0A FF FF 34 01 40 01 01 00 DC 05", hex(capped))
    }

    @Test
    fun commandOfTheWatchsFrame() {
        assertEquals(RunLocationFrames.SUSPEND, RunLocationFrames.commandOf(byteArrayOf(0x48, 0x07)))
        assertNull(RunLocationFrames.commandOf(byteArrayOf(0x49, 0x00)))
        assertNull(RunLocationFrames.commandOf(byteArrayOf(0x48)))
    }

    @Test
    fun aFrameReachesTheListenerWithItsReply() {
        var got: Int? = null
        val sent = mutableListOf<ByteArray>()
        RunLocationFrames.listener = { command, reply ->
            got = command
            reply(RunLocationFrames.answer(RunLocationFrames.READY))
        }
        RunLocationFrames.onFrame(byteArrayOf(0x48, 0x00)) { sent += it }
        assertEquals(RunLocationFrames.START, got)
        assertEquals(RunLocationFrames.READY, sent.single()[1].toInt())
    }

    @Test
    fun withoutAListenerNothingIsSent() {
        val sent = mutableListOf<ByteArray>()
        RunLocationFrames.onFrame(byteArrayOf(0x48, 0x01)) { sent += it }
        assertTrue(sent.isEmpty())
    }
}
