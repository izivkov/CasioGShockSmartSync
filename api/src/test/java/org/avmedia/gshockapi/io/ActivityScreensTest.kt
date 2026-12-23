package org.avmedia.gshockapi.io

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The measurement screen items (0x4E) and the screen list (0x58) on frames in the layouts a GBX-H5600 sends. */
class ActivityScreensTest {
    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    private val running = hex("4E 01 01 02 00 06 03 00 04 05 00")
    private val walking = hex("4E 02 01 02 00 0B 08 00 12 16 00")
    private val gym = hex("4E 06 01 0B 00 00 00 00 00 00 00")

    @Test
    fun anItemWriteChangesOnlyItsByte() {
        // Running, screen 1 sub 1: distance to calories.
        val out = ActivityFaceCodec.withItem(running, 1, 0, ActivityFaceCodec.SUB1, 0x0A)!!
        assertEquals("4E 01 01 0A 00 06 03 00 04 05 00", hex(out))
        val changed = running.indices.filter { running[it] != out[it] }.toSet()
        assertEquals(setOf(ActivityFaceCodec.offset(0, ActivityFaceCodec.SUB1)), changed)
        assertTrue(changed.all { it in ActivityFaceCodec.BYTES })
        // Gym, screen 2 from empty to calories and heart rate.
        val g = ActivityFaceCodec.encode(gym, 6, listOf(listOf(1, 0x0B, 0), listOf(0x0A, 0x0C, 0), listOf(0, 0, 0)))!!
        assertEquals("4E 06 01 0B 00 0A 0C 00 00 00 00", hex(g))
        // The same items: the same frame.
        assertArrayEquals(walking, ActivityFaceCodec.encode(walking, 2, ActivityFaceCodec.parse(walking, 2)!!))
    }

    @Test
    fun anItemOrFrameOutsideTheLayoutIsRefused() {
        assertNull(ActivityFaceCodec.withItem(running, 1, 0, 0, 0x17))
        assertNull(ActivityFaceCodec.withItem(running, 1, 3, 0, 1))
        assertNull(ActivityFaceCodec.withItem(running, 2, 0, 0, 1))
        assertNull(ActivityFaceCodec.withItem(hex("4E 01 01 02 00 06 03"), 1, 0, 0, 1))
        assertNull(ActivityFaceCodec.encode(running, 1, listOf(listOf(1, 2, 0))))
    }

    /** Running: measurement screens 1 to 3, heart rate, current time. */
    private val list = hex("58 01 01 02 03 05 04 00 00 00 00")

    @Test
    fun theScreenListReadsUsedSlotsInOrder() {
        assertEquals(listOf(1, 2, 3, 5, 4), ActivityScreenListCodec.parse(list, 1))
        assertEquals(listOf(0x0B, 5, 4), ActivityScreenListCodec.parse(hex("58 0E 0B 05 04 00 00 00 00 00 00"), 0x0E))
        assertNull(ActivityScreenListCodec.parse(list, 2))
        assertNull(ActivityScreenListCodec.parse(hex("58 01 01 02"), 1))
        assertArrayEquals(hex("58 0E"), ActivityScreenListCodec.request(0x0E))
    }

    @Test
    fun aListWriteIsTheWholeListFromSlotZeroThenZeros() {
        val out = ActivityScreenListCodec.encode(list, 1, listOf(1, 2, 5, 3, 4, 9))!!
        assertEquals("58 01 01 02 05 03 04 09 00 00 00", hex(out))
        assertTrue(list.indices.filter { list[it] != out[it] }.all { it in ActivityScreenListCodec.BYTES })
        // Bytes after the nine slots stay as read.
        assertEquals(
            "58 01 01 03 00 00 00 00 00 00 00 7F",
            hex(ActivityScreenListCodec.encode(hex("58 01 01 02 05 00 00 00 00 00 00 7F"), 1, listOf(1, 3))),
        )
        // The interval timer starts with its own screen.
        assertEquals(
            "58 0E 0B 05 00 00 00 00 00 00 00",
            hex(ActivityScreenListCodec.encode(hex("58 0E 0B 05 04 00 00 00 00 00 00"), 0x0E, listOf(0x0B, 5))),
        )
    }

    @Test
    fun aListThatBreaksTheLayoutIsRefused() {
        assertNull(ActivityScreenListCodec.encode(list, 1, emptyList()))
        assertNull(ActivityScreenListCodec.encode(list, 1, listOf(2, 1)))
        assertNull(ActivityScreenListCodec.encode(list, 1, listOf(1, 2, 2)))
        assertNull(ActivityScreenListCodec.encode(list, 1, listOf(1, 0x0C)))
        assertNull(ActivityScreenListCodec.encode(list, 1, listOf(1, 2, 3, 4, 5, 9, 0x0B, 6)))
        assertNull(ActivityScreenListCodec.encode(list, 0x0E, listOf(1, 5)))
        assertNull(ActivityScreenListCodec.encode(list, 2, listOf(1)))
    }
}
