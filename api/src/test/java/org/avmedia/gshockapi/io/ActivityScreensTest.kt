package org.avmedia.gshockapi.io

import java.io.File
import org.avmedia.gshockapi.driver.Drivers
import org.avmedia.gshockapi.driver.Keys
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The measurement screen items (0x4E) on the frames the GBX-H5600 sends, and the screen list (0x58) on frames built from
 * its layout (the watch's answer was never read).
 */
class ActivityScreensTest {
    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    private val running = hex("4E 01 01 02 00 06 03 00 04 05 00")
    private val walking = hex("4E 02 01 02 00 0B 08 00 12 16 00")
    private val gym = hex("4E 06 01 0B 00 00 00 00 00 00 00")
    private val interval = hex("4E 0E 00 00 00 00 00 00 00 00 00")

    @Test fun theRealItemFramesReadPerScreenMainSubOneSubTwo() {
        assertEquals(listOf(listOf(1, 2, 0), listOf(6, 3, 0), listOf(4, 5, 0)), ActivityFaceCodec.parse(running, 1))
        assertEquals(listOf(listOf(1, 2, 0), listOf(0x0B, 8, 0), listOf(0x12, 0x16, 0)), ActivityFaceCodec.parse(walking, 2))
        assertEquals(listOf(listOf(1, 0x0B, 0), listOf(0, 0, 0), listOf(0, 0, 0)), ActivityFaceCodec.parse(gym, 6))
        assertEquals(6, ActivityFaceCodec.item(running, 1, 1, ActivityFaceCodec.MAIN))
        assertEquals(3, ActivityFaceCodec.item(running, 1, 1, ActivityFaceCodec.SUB1))
        assertNull(ActivityFaceCodec.item(running, 2, 0, 0))
        assertTrue(ActivityFaceCodec.layoutOk(interval, 0x0E))
        assertEquals("1: 01 Split time, 02 Distance, 00 Empty", ActivityFaceCodec.describe(ActivityFaceCodec.parse(running, 1)!!.take(1)))
    }

    @Test fun anItemWriteChangesOnlyItsByteAndKeepsTheLength() {
        // Running, screen 2 sub 1: pace to average pace.
        val out = ActivityFaceCodec.withItem(running, 1, 1, ActivityFaceCodec.SUB1, 0x07)!!
        assertEquals("4E 01 01 02 00 06 07 00 04 05 00", hex(out))
        val changed = running.indices.filter { running[it] != out[it] }.toSet()
        assertEquals(setOf(ActivityFaceCodec.offset(1, ActivityFaceCodec.SUB1)), changed)
        assertTrue(changed.all { it in ActivityFaceCodec.BYTES })
        // Gym, screen 2 from empty to calories and heart rate.
        val g = ActivityFaceCodec.encode(gym, 6, listOf(listOf(1, 0x0B, 0), listOf(0x0A, 0x0C, 0), listOf(0, 0, 0)))!!
        assertEquals("4E 06 01 0B 00 0A 0C 00 00 00 00", hex(g))
        // The same items: the same frame, nothing to write.
        assertArrayEquals(walking, ActivityFaceCodec.encode(walking, 2, ActivityFaceCodec.parse(walking, 2)!!))
    }

    @Test fun anItemOrFrameOutsideTheLayoutIsRefused() {
        assertNull(ActivityFaceCodec.withItem(running, 1, 0, 0, 0x17))
        assertNull(ActivityFaceCodec.withItem(running, 1, 3, 0, 1))
        assertNull(ActivityFaceCodec.withItem(running, 2, 0, 0, 1))
        assertNull(ActivityFaceCodec.withItem(hex("4E 01 01 02 00 06 03"), 1, 0, 0, 1))
        assertNull(ActivityFaceCodec.encode(running, 1, listOf(listOf(1, 2, 0))))
    }

    /** `58 01`, nine slots: measurement screens 1 and 2, heart rate; the reply length is the layout's, not seen on a watch. */
    private val list = hex("58 01 01 02 05 00 00 00 00 00 00")

    @Test fun theScreenListReadsUsedSlotsInOrder() {
        assertEquals(listOf(1, 2, 5), ActivityScreenListCodec.parse(list, 1))
        assertNull(ActivityScreenListCodec.parse(list, 2))
        assertNull(ActivityScreenListCodec.parse(hex("58 01 01 02"), 1))
        assertEquals("01 Measurement screen 1, 05 Heart rate", ActivityScreenListCodec.describe(listOf(1, 5)))
        assertArrayEquals(hex("58 0E"), ActivityScreenListCodec.request(0x0E))
    }

    @Test fun aListWriteIsTheWholeListFromSlotZeroThenZeros() {
        val out = ActivityScreenListCodec.encode(list, 1, listOf(1, 5, 2, 4))!!
        assertEquals("58 01 01 05 02 04 00 00 00 00 00", hex(out))
        assertTrue(list.indices.filter { list[it] != out[it] }.all { it in ActivityScreenListCodec.BYTES })
        // Bytes after the nine slots stay as read.
        assertEquals("58 01 01 03 00 00 00 00 00 00 00 7F", hex(ActivityScreenListCodec.encode(hex("58 01 01 02 05 00 00 00 00 00 00 7F"), 1, listOf(1, 3))))
        // The interval timer starts with its own screen.
        assertEquals("58 0E 0B 05 00 00 00 00 00 00 00", hex(ActivityScreenListCodec.encode(hex("58 0E 0B 00 00 00 00 00 00 00 00"), 0x0E, listOf(0x0B, 5))))
        assertEquals(listOf(1, 2, 5, 4), ActivityScreenListCodec.show(1, listOf(1, 2, 5), 4, true))
        assertEquals(listOf(1, 5), ActivityScreenListCodec.show(1, listOf(1, 2, 5), 2, false))
        assertEquals(listOf(1, 2), ActivityScreenListCodec.show(1, listOf(1, 2), 1, false))
    }

    @Test fun aListThatBreaksTheLayoutIsRefused() {
        assertNull(ActivityScreenListCodec.encode(list, 1, emptyList()))
        assertNull(ActivityScreenListCodec.encode(list, 1, listOf(2, 1)))
        assertNull(ActivityScreenListCodec.encode(list, 1, listOf(1, 2, 2)))
        assertNull(ActivityScreenListCodec.encode(list, 1, listOf(1, 0x0C)))
        assertNull(ActivityScreenListCodec.encode(list, 1, listOf(1, 2, 3, 4, 5, 9, 0x0B, 6)))
        assertNull(ActivityScreenListCodec.encode(list, 0x0E, listOf(1, 5)))
        assertNull(ActivityScreenListCodec.encode(list, 2, listOf(1)))
    }

    @Test fun theFamilyOffersItemsAndScreensPerActivity() {
        val f = ActivityModels.H5600
        // Every item the watch has shown is offered for its activity.
        for ((activity, frame) in listOf(1 to running, 2 to walking, 6 to gym)) {
            val shown = ActivityFaceCodec.parse(frame, activity)!!.flatten().toSet()
            assertTrue("$activity", ActivityModels.screenItems(f, activity).containsAll(shown))
            assertTrue("$activity", ActivityModels.screenItems(f, activity).none { it in 0x0D..0x11 })
        }
        assertEquals(emptyList<Int>(), ActivityModels.screenItems(f, 0x0E))
        assertTrue(0x02 !in ActivityModels.screenItems(f, 6))
        assertEquals(listOf(2, 3, 5, 4, 9), ActivityModels.extraScreens(f, 1))
        assertEquals(listOf(5, 4, 9), ActivityModels.extraScreens(f, 0x0E))
        assertEquals(emptyList<Int>(), ActivityModels.extraScreens(null, 1))
        assertEquals(emptyList<Int>(), ActivityModels.extraScreens(f, 3))
        // The fixed first screen plus every extra one fits the watch's limit.
        assertTrue(1 + ActivityModels.extraScreens(f, 1).size <= ActivityScreenListCodec.MAX_USED)
    }

    @Test fun theFamilyHasTheKeys() {
        for (name in listOf("CASIO GBX-H5600", "CASIO DW-H5600")) {
            assertTrue(name, Keys.WORKOUT_SCREENS.id in Drivers.capabilities(name))
            assertTrue(name, Keys.WORKOUT_SCREEN_ITEMS.id in Drivers.capabilities(name))
        }
        assertTrue(File("src/main/resources/" + Drivers.H5600_FILE).readText().contains("\"workout.screens\": \"0x58"))
    }
}
