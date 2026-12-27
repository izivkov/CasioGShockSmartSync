package org.avmedia.gshockapi.io

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunLocationFramesTest {
    @After fun clear() { RunLocationFrames.listener = null }

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    @Test fun answers() {
        assertEquals("48 03 00 C8 00 14 0A 00 00 34 01 40 01 01 00 DC 05", hex(RunLocationFrames.answer(RunLocationFrames.READY)))
        assertEquals("48 05 00 C8 00 14 0A 34 12 34 01 40 01 01 00 DC 05", hex(RunLocationFrames.answer(RunLocationFrames.DISTANCE, 0x1234)))
        assertEquals("48 05 00 C8 00 14 0A FF FF 34 01 40 01 01 00 DC 05", hex(RunLocationFrames.answer(RunLocationFrames.DISTANCE, 70_000)))
    }

    @Test fun commandOfTheWatchsFrame() {
        assertEquals(RunLocationFrames.SUSPEND, RunLocationFrames.commandOf(byteArrayOf(0x48, 0x07)))
        assertNull(RunLocationFrames.commandOf(byteArrayOf(0x49, 0x00)))
        assertNull(RunLocationFrames.commandOf(byteArrayOf(0x48)))
    }

    @Test fun aFrameReachesTheListenerWithItsReply() {
        var got: Pair<String, Int>? = null
        val sent = mutableListOf<ByteArray>()
        RunLocationFrames.listener = { watch, command, reply -> got = watch to command; reply(RunLocationFrames.answer(RunLocationFrames.READY)) }
        RunLocationFrames.onFrame("AA:BB", byteArrayOf(0x48, 0x00)) { sent += it }
        assertEquals("AA:BB" to 0, got)
        assertEquals(3, sent.single()[1].toInt())
    }
}
