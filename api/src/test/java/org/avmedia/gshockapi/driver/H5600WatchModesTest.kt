package org.avmedia.gshockapi.driver

import java.io.File
import org.avmedia.gshockapi.io.WatchModesCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The watch mode list (0x52), the wrist side (0x45) and wear detection (0x13) of the H5600 family, on the frames the
 * GBX-H5600 sends.
 */
class H5600WatchModesTest {
    private val file = DataFile.load(File("src/main/resources/" + Drivers.H5600_FILE).readText()).getOrThrow()
    private val driver = H5600Driver(file)

    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    /** The GBX-H5600's list, as read 182 times: the order of the manual's mode overview. */
    private val modes = hex("52 01 09 13 02 0A 08 0E 0F 10 11 07 03 05 06 00 00 00 00 00")
    private val gbx = listOf(0x01, 0x09, 0x13, 0x02, 0x0A, 0x08, 0x0E, 0x0F, 0x10, 0x11, 0x07, 0x03, 0x05, 0x06)

    /** Profile: male, left wrist, metric. */
    private val profile = hex("45 00 7F FE 7F FF 6F E6 FE FE 00")

    /** Basic settings: hourly signal on (0x20), wear detection bit clear, night 22:00 to 09:30. */
    private val basic = hex("13 05 00 00 00 00 00 00 00 00 00 00 20 16 00 09 1E")

    @Test fun theRealListReadsInTheWatchsOrder() {
        assertEquals(gbx, WatchModesCodec.parse(modes))
        assertEquals("01 Time and date, 09 Notification, 13 Tide graph", WatchModesCodec.describe(gbx.take(3)))
        assertNull(WatchModesCodec.parse(hex("52 01 09")))
        assertNull(WatchModesCodec.parse(hex("51 01 09 13 02 0A 08 0E 0F 10 11 07 03 05 06 00 00 00 00 00")))
    }

    @Test fun aWriteIsTheWholeListFromSlotOneThenZeros() {
        // Tide hidden, Timer before Stopwatch: the rest moves up, no gaps.
        val wanted = listOf(0x01, 0x09, 0x02, 0x0A, 0x08, 0x0F, 0x0E, 0x10, 0x11, 0x07, 0x03, 0x05, 0x06)
        val out = WatchModesCodec.encode(modes, wanted)!!
        assertEquals("52 01 09 02 0A 08 0F 0E 10 11 07 03 05 06 00 00 00 00 00 00", hex(out))
        assertEquals(wanted, WatchModesCodec.parse(out))
        // The same list gives the same frame: nothing to write.
        assertArrayEquals(modes, WatchModesCodec.encode(modes, gbx))
    }

    @Test fun aListThatBreaksTheLayoutIsRefused() {
        assertNull(WatchModesCodec.encode(modes, emptyList()))
        assertNull(WatchModesCodec.encode(modes, listOf(0x09, 0x01)))
        assertNull(WatchModesCodec.encode(modes, listOf(0x01, 0x09, 0x09)))
        assertNull(WatchModesCodec.encode(modes, listOf(0x01, 0x14)))
        assertNull(WatchModesCodec.encode(modes, listOf(0x01) + (2..0x13).toList() + 0x01))
        assertNull(WatchModesCodec.encode(hex("52 01"), listOf(0x01)))
    }

    @Test fun theDriverReadsAndWritesTheListAsOneSetting() {
        val s = driver.frameSetting(Keys.WATCH_MODES.id)!!
        assertEquals(0x52, s.code)
        assertEquals((1..19).toSet(), s.touched)
        assertEquals(gbx, s.decode(modes))
        assertEquals("52 01 09 13 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00", hex(s.encode(modes, listOf(1, 9, 0x13))))
        assertNull(s.encode(modes, listOf("01")))
        for (name in listOf("CASIO GBX-H5600", "CASIO DW-H5600")) {
            assertTrue(name, Keys.WATCH_MODES.id in Drivers.capabilities(name))
        }
    }

    @Test fun theWristIsBitOneOfTheProfileFlags() {
        val s = driver.frameSetting(Keys.WRIST_SIDE.id)!!
        assertEquals("left", s.decode(profile))
        val right = s.encode(profile, "right")!!
        assertEquals("45 02 7F FE 7F FF 6F E6 FE FE 00", hex(right))
        assertEquals("right", s.decode(right))
        assertEquals(hex(profile), hex(s.encode(right, "left")))
        // Sex stays: a female profile keeps bit 0.
        assertEquals("45 03 7F FE 7F FF 6F E6 FE FE 00", hex(s.encode(hex("45 01 7F FE 7F FF 6F E6 FE FE 00"), "right")))
        assertEquals(setOf(1), s.touched)
        assertNull(s.encode(profile, "middle"))
        assertNull(s.decode(hex("45 00 8A")))
    }

    @Test fun wearDetectionIsBitSixBesideTheHourlySignal() {
        val s = driver.frameSetting(Keys.WEAR_DETECTION.id)!!
        assertEquals(false, s.decode(basic))
        val on = s.encode(basic, true)!!
        assertEquals("13 05 00 00 00 00 00 00 00 00 00 00 60 16 00 09 1E", hex(on))
        assertEquals(true, s.decode(on))
        assertEquals(true, driver.frameSetting(Keys.HOURLY_SIGNAL.id)!!.decode(on))
        assertEquals(hex(basic), hex(s.encode(on, false)))
        assertEquals(setOf(12), s.touched)
    }
}
