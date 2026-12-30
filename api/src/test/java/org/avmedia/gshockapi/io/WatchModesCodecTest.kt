package org.avmedia.gshockapi.io

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The watch mode list (0x52): 19 slots, used ones first, written whole. */
class WatchModesCodecTest {
    private fun frame(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    // Time, notification, heart rate, tide graph, stopwatch, timer, then 13 empty slots.
    private val list = frame(0x52, 0x01, 0x09, 0x02, 0x13, 0x0E, 0x0F, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

    @Test
    fun parseGivesTheUsedSlotsInOrder() {
        assertEquals(listOf(0x01, 0x09, 0x02, 0x13, 0x0E, 0x0F), WatchModesCodec.parse(list))
    }

    @Test
    fun encodeMovesAFunctionAndClearsTheRest() {
        val out = WatchModesCodec.encode(list, listOf(0x01, 0x13, 0x09, 0x0E))!!
        assertArrayEquals(frame(0x52, 0x01, 0x13, 0x09, 0x0E, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), out)
        assertEquals(listOf(0x01, 0x13, 0x09, 0x0E), WatchModesCodec.parse(out))
    }

    @Test
    fun timeAndDateMustBeFirstAndEachFunctionOnce() {
        assertNotNull(WatchModesCodec.refusal(listOf(0x09, 0x01)))
        assertNotNull(WatchModesCodec.refusal(listOf(0x01, 0x09, 0x09)))
        assertNotNull(WatchModesCodec.refusal(listOf(0x01, 0x7F)))
        assertNotNull(WatchModesCodec.refusal(emptyList()))
        assertNull(WatchModesCodec.refusal(listOf(0x01)))
        assertNull(WatchModesCodec.encode(list, listOf(0x09, 0x01)))
    }

    @Test
    fun aShortOrForeignFrameIsNotRead() {
        assertNull(WatchModesCodec.parse(frame(0x52, 0x01, 0x09)))
        assertNull(WatchModesCodec.parse(frame(0x51, 0x01, 0x09, 0x02, 0x13, 0x0E, 0x0F, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)))
        assertNull(WatchModesCodec.encode(frame(0x52, 0x01), listOf(0x01)))
    }
}
