package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Every named byte of the 0x28 condition and the breathing bytes of the 0x18 timer, made-up frames. */
class H5600ConditionBytesTest {
    private fun hex(s: String) = s.split(' ').map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun namesEveryByteOfTheCondition() {
        val f = hex("28 06 1E 00 00 FA 00 00 00 00")
        assertEquals(6, WatchCondition.batteryRaw(f))
        assertEquals(30, WatchCondition.temperature(f))
        assertEquals(0, WatchCondition.flashStatus(f))
        assertEquals(false, WatchCondition.needsEphemeris(f))
        assertEquals(250, WatchCondition.mtu(f))
        assertEquals(false, WatchCondition.activityWaiting(f))
        assertEquals(false, WatchCondition.lifeLogWaiting(f))
    }

    @Test
    fun readsSignedTemperatureFlashBitsEphemerisAndALargeMtu() {
        val f = hex("28 03 FB 22 01 05 02 01 04 00")
        assertEquals(-5, WatchCondition.temperature(f))
        assertEquals(WatchCondition.FLASH_WATCH_SOFTWARE or WatchCondition.FLASH_BLUETOOTH_FIRMWARE, WatchCondition.flashStatus(f))
        assertEquals(true, WatchCondition.needsEphemeris(f))
        assertEquals(517, WatchCondition.mtu(f))
        assertEquals(true, WatchCondition.activityWaiting(f))
        assertEquals(true, WatchCondition.noChange(f))
    }

    @Test
    fun anotherCodeOrAShortFrameIsUnknown() {
        assertNull(WatchCondition.mtu(hex("28 06 1E 00 00 FA")))
        assertNull(WatchCondition.batteryRaw(hex("10 06 1E")))
    }

    @Test
    fun timerFrameNamesTheBreathingLength() {
        val f = hex("18 00 05 1E 00 02 00 00")
        assertEquals(330, CountdownTimerCodec.seconds(f))
        assertEquals(2, CountdownTimerCodec.breathingMinutes(f))
        val out = CountdownTimerCodec.withSeconds(f, 90)!!
        assertEquals(listOf<Byte>(0, 1, 30), out.slice(1..3))
        for (i in f.indices) if (i !in 1..3) assertEquals(f[i], out[i])
        assertNull(CountdownTimerCodec.breathingMinutes(hex("28 00 05 1E 00 02")))
    }
}
