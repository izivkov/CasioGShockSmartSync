package org.avmedia.gshockapi.io

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerNameCodecTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** A GBX-H5600's answer for timer 1: "WORKOUT_1" filled with 00 to 20 bytes. */
    private val read = bytes(0x44, 0x01, 0x57, 0x4F, 0x52, 0x4B, 0x4F, 0x55, 0x54, 0x5F, 0x31, 0, 0, 0, 0, 0, 0, 0, 0, 0)

    @Test
    fun theRequestNamesTheTimer() = assertArrayEquals(bytes(0x44, 0x03), TimerNameCodec.request(3))

    @Test
    fun parsesTheWatchsAnswer() {
        assertEquals(TimerNameCodec.Name(1, "WORKOUT_1"), TimerNameCodec.parse(read))
        val five = read.copyOf().also { it[1] = 5; it[10] = 0x35 }
        assertEquals("WORKOUT_5", TimerNameCodec.parse(five)!!.name)
    }

    @Test
    fun anEmptyNameShowsTheDefault() {
        val empty = TimerNameCodec.parse(bytes(0x44, 0x02, 0, 0, 0))!!
        assertEquals("", empty.name)
        assertEquals("WORKOUT_2", empty.shown)
    }

    @Test
    fun refusesOtherFrames() {
        assertNull(TimerNameCodec.parse(bytes(0x44, 0x01)))
        assertNull(TimerNameCodec.parse(read.copyOf().also { it[0] = 0x45 }))
        assertNull(TimerNameCodec.parse(read.copyOf().also { it[1] = 0 }))
        assertNull(TimerNameCodec.parse(read.copyOf().also { it[1] = 6 }))
    }

    @Test
    fun writesTheNameFilledWithZerosAtTheReadLength() {
        val out = TimerNameCodec.withName(read, "SQUATS")!!
        assertEquals(read.size, out.size)
        assertArrayEquals(bytes(0x44, 0x01, 0x53, 0x51, 0x55, 0x41, 0x54, 0x53, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), out)
        assertEquals("SQUATS", TimerNameCodec.parse(out)!!.name)
        val changed = read.indices.filter { read[it] != out[it] }.toSet()
        assertTrue(TimerNameCodec.NAME_BYTES.containsAll(changed))
    }

    @Test
    fun fourteenCharactersFitAndSignsAreKept() {
        val out = TimerNameCodec.withName(read, "AB/+-_?&123456")!!
        assertEquals("AB/+-_?&123456", TimerNameCodec.parse(out)!!.name)
        assertEquals(0, out[16].toInt())
    }

    @Test
    fun emptyWritesTheWatchsDefault() {
        val other = TimerNameCodec.withName(read.copyOf().also { it[1] = 4 }, "")!!
        assertEquals("WORKOUT_4", TimerNameCodec.parse(other)!!.name)
    }

    @Test
    fun refusesNamesTheWatchCannotShow() {
        assertNull(TimerNameCodec.withName(read, "squats"))
        assertNull(TimerNameCodec.withName(read, "A B"))
        assertNull(TimerNameCodec.withName(read, "ABCDEFGHIJKLMNO"))
        assertNull(TimerNameCodec.withName(bytes(0x44, 0x01, 0, 0), "ABC"))
        assertFalse(TimerNameCodec.valid("Ä"))
    }

    @Test
    fun cleanMakesATypedTextOneTheWatchTakes() {
        assertEquals("SQUAT_2", TimerNameCodec.clean("squat_2"))
        assertEquals("HIIT", TimerNameCodec.clean("h i.i!t"))
        assertEquals("ABCDEFGHIJKLMN", TimerNameCodec.clean("abcdefghijklmnop"))
    }
}
