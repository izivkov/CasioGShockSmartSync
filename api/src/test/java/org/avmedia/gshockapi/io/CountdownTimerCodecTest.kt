package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The H5600 timer frame (0x18): the countdown in bytes 1 to 3 and the breathing length in byte 5 never undo each other. */
class CountdownTimerCodecTest {
    private fun frame(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    // 10'00", breathing 3 minutes.
    private val timer = frame(0x18, 0x00, 0x0A, 0x00, 0x00, 0x03, 0, 0, 0, 0, 0, 0, 0, 0, 0)

    @Test
    fun theTimerChangeKeepsTheBreathingLength() {
        assertEquals(600, CountdownTimerCodec.seconds(timer))
        val out = CountdownTimerCodec.withSeconds(timer, 56 * 60 + 10)!!
        assertEquals(listOf(0x00, 0x38, 0x0A, 0x00, 0x03), (1..5).map { out[it].toInt() })
        assertEquals(3370, CountdownTimerCodec.seconds(out))
        assertEquals(3, CountdownTimerCodec.breathingMinutes(out))
    }

    @Test
    fun theBreathingChangeKeepsTheTimer() {
        val out = CountdownTimerCodec.withBreathingMinutes(timer, 4)!!
        assertEquals(4, out[5].toInt())
        for (i in timer.indices) if (i != 5) assertEquals("byte $i", timer[i], out[i])
    }

    @Test
    fun outOfRangeIsRefused() {
        assertNull(CountdownTimerCodec.withSeconds(timer, 0))
        assertNull(CountdownTimerCodec.withSeconds(timer, 3600))
        assertNull(CountdownTimerCodec.withBreathingMinutes(timer, 11))
        assertNull(CountdownTimerCodec.seconds(frame(0x18, 0x00, 0x0A)))
        assertNull(CountdownTimerCodec.seconds(frame(0x18, 0x00, 0x3C, 0x00, 0x00, 0x03)))
    }
}
