package org.avmedia.gshockapi.driver

import java.io.File
import org.avmedia.gshockapi.io.CountdownTimerCodec
import org.avmedia.gshockapi.io.H5600Version
import org.avmedia.gshockapi.io.StrideResetCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The countdown timer and breathing length (0x18), the monthly running goal (0x43), the stride reset (0x57) and the
 * version answer (0x20) of the H5600 family, on frames a GBX-H5600 sends.
 */
class H5600SmallSettingsTest {
    private val file = DataFile.load(File("src/main/resources/" + Drivers.H5600_FILE).readText()).getOrThrow()
    private val driver = H5600Driver(file)

    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    /** 10:00 timer, breathing 3 min. */
    private val timer = hex("18 00 0A 00 00 03 00 00 00 00 00 00 00 00 00")

    /** Step goal 8000, no running goal. */
    private val targets = hex("43 40 1F 00 00 00 00 00 00 00 00 00 00 00 00 00 00")

    private fun setting(key: Key<*>) = driver.frameSetting(key.id)!!

    @Test fun timerReadsTheRealFrameAndWritesOnlyItsBytes() {
        val s = setting(Keys.COUNTDOWN_TIMER)
        assertEquals(600, s.decode(timer))
        val out = s.encode(timer, 90)!!
        assertArrayEquals(hex("18 00 01 1E 00 03 00 00 00 00 00 00 00 00 00"), out)
        assertEquals(90, s.decode(out))
        assertEquals(setOf(1, 2, 3), s.touched)
        assertNull(s.encode(timer, 0))
        assertNull(s.encode(timer, 3600))
        assertEquals(3599, CountdownTimerCodec.seconds(CountdownTimerCodec.withSeconds(timer, 3599)!!))
        assertNull(CountdownTimerCodec.seconds(hex("18 00 3C 00")))
        assertNull(CountdownTimerCodec.seconds(hex("19 00 0A 00")))
    }

    @Test fun breathingLengthIsByteFiveOfTheTimerFrame() {
        val s = setting(Keys.BREATHING_MINUTES)
        assertEquals(3, s.decode(timer))
        val out = s.encode(timer, 5)!!
        assertArrayEquals(hex("18 00 0A 00 00 05 00 00 00 00 00 00 00 00 00"), out)
        assertEquals(setOf(5), s.touched)
        assertEquals(20, s.decode(s.encode(timer, 20)!!))
        assertNull(s.encode(timer, 21))
        assertNull(s.encode(timer, 1))
        // The timer stays as it was.
        assertEquals(600, setting(Keys.COUNTDOWN_TIMER).decode(out))
    }

    @Test fun monthlyRunningGoalIsLittleEndianAfterTheStepGoal() {
        val distance = setting(Keys.MONTHLY_RUN_DISTANCE)
        val time = setting(Keys.MONTHLY_RUN_TIME)
        assertEquals(0, distance.decode(targets))
        assertEquals(0, time.decode(targets))
        val d = distance.encode(targets, 1000)!!
        assertArrayEquals(hex("43 40 1F 00 00 00 E8 03 00 00 00 00 00 00 00 00 00"), d)
        val t = time.encode(d, 600)!!
        assertArrayEquals(hex("43 40 1F 00 00 00 E8 03 00 58 02 00 00 00 00 00 00"), t)
        assertEquals(1000, distance.decode(t))
        assertEquals(600, time.decode(t))
        assertEquals(8000, setting(Keys.STEP_GOAL).decode(t))
        assertEquals(setOf(6, 7, 8), distance.touched)
        assertEquals(setOf(9, 10), time.touched)
    }

    @Test fun capabilitiesAndTheAlmanacPlacePerModel() {
        val dw = Drivers.capabilities("CASIO DW-H5600")
        val gbx = Drivers.capabilities("CASIO GBX-H5600")
        for (k in listOf(Keys.COUNTDOWN_TIMER.id, Keys.BREATHING_MINUTES.id, Keys.MONTHLY_RUN_DISTANCE.id, Keys.MONTHLY_RUN_TIME.id)) {
            assertTrue(k, k in dw && k in gbx)
        }
        // The GBX-H5600 too: on the watch it is chosen between this place and the tide port's.
        assertTrue(Keys.ALMANAC_LOCATION in dw)
        assertTrue(Keys.ALMANAC_LOCATION in gbx)
        assertTrue(Keys.ALMANAC_LOCATION in Drivers.capabilities("CASIO GM-H5600"))
    }

    @Test fun strideResetSetsTheCommandAndKeepsTheRest() {
        val read = hex("57 00 00 00 00 00 00 00 00 00")
        val out = StrideResetCodec.withReset(read)!!
        assertArrayEquals(hex("57 02 00 00 00 00 00 00 00 00"), out)
        assertTrue(StrideResetCodec.matches(read, out))
        assertFalse(StrideResetCodec.matches(hex("57 00 01 00 00 00 00 00 00 00"), out))
        assertFalse(StrideResetCodec.matches(hex("57 00 00 00 00 00 00 00"), out))
        assertNull(StrideResetCodec.withReset(hex("43 00")))
    }

    @Test fun versionAnswerOfTheGbx() {
        val v = H5600Version.decode(hex("20 23 07 00 12 00 00 00 00 00 00 00 00 04 02 01 00 09 00 00"))!!
        assertEquals(H5600Version.Version(main = 18, sub = 9, bluetooth = 4), v)
        assertEquals("18", H5600Version.text(v))
        assertNull(H5600Version.decode(hex("28 23 07 00 12")))
        assertEquals(H5600Version.Version(18, null, null), H5600Version.decode(hex("20 23 07 00 12")))
    }
}
