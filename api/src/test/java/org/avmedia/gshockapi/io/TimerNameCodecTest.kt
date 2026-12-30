package org.avmedia.gshockapi.io

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The interval timer's names (0x44): `44 <n>` and the name in ASCII, filled with 00; a write changes only the name. */
class TimerNameCodecTest {
    private fun frame(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    private fun answer(
        n: Int,
        name: String,
    ) = frame(0x44, n) + name.toByteArray(Charsets.US_ASCII) + ByteArray(18 - name.length)

    @Test
    fun theWatchsOwnNameIsRead() {
        val read = answer(3, "WORKOUT_3")
        assertEquals(20, read.size)
        assertEquals(TimerNameCodec.Name(3, "WORKOUT_3"), TimerNameCodec.parse(read))
    }

    @Test
    fun aNameThatFillsTheFrameIsReadWhole() {
        assertEquals("ABCDEFGHIJKLMNOPQR", TimerNameCodec.parse(answer(1, "ABCDEFGHIJKLMNOPQR"))!!.name)
    }

    @Test
    fun theRequestNamesTheTimer() = assertArrayEquals(frame(0x44, 0x05), TimerNameCodec.request(5))

    @Test
    fun otherFramesAreNotRead() {
        assertNull(TimerNameCodec.parse(answer(0, "WORKOUT_1")))
        assertNull(TimerNameCodec.parse(answer(6, "WORKOUT_1")))
        assertNull(TimerNameCodec.parse(frame(0x44, 0x01)))
        assertNull(TimerNameCodec.parse(frame(0x2A, 0x01, 0x41)))
    }

    @Test
    fun aNewNameReplacesTheOldOneAndIsFilledWith00() {
        val written = TimerNameCodec.withName(answer(2, "WORKOUT_2"), "HILL+5")!!
        assertArrayEquals(answer(2, "HILL+5"), written)
        assertEquals(TimerNameCodec.Name(2, "HILL+5"), TimerNameCodec.parse(written))
    }

    @Test
    fun theWatchsOwnNameCanBeWrittenBack() {
        val renamed = answer(4, "SPRINT")
        assertArrayEquals(answer(4, "WORKOUT_4"), TimerNameCodec.withName(renamed, TimerNameCodec.default(4)))
    }

    @Test
    fun aWriteTouchesOnlyTheNameBytes() {
        val read = answer(1, "WORKOUT_1")
        val written = TimerNameCodec.withName(read, "ROW/BIKE_10")!!
        assertEquals(read.size, written.size)
        val changed = read.indices.filter { read[it] != written[it] }.toSet()
        assertTrue(TimerNameCodec.nameBytes(read).containsAll(changed))
        assertEquals((2 until 20).toSet(), TimerNameCodec.nameBytes(read))
    }

    @Test
    fun namesTheWatchCannotShowAreRefused() {
        val read = answer(1, "WORKOUT_1")
        assertEquals("ABCDEFGHIJKLMN", TimerNameCodec.parse(TimerNameCodec.withName(read, "ABCDEFGHIJKLMN")!!)!!.name)
        assertNull(TimerNameCodec.withName(read, "ABCDEFGHIJKLMNO"))
        assertNull(TimerNameCodec.withName(read, ""))
        assertNull(TimerNameCodec.withName(read, "run"))
        assertNull(TimerNameCodec.withName(read, "A B"))
        assertNull(TimerNameCodec.withName(read, "A.B"))
        assertTrue(TimerNameCodec.valid("A/B+C-D_E?F&G9"))
        assertFalse(TimerNameCodec.valid("É"))
    }

    @Test
    fun otherFramesAreNotWritten() {
        assertNull(TimerNameCodec.withName(answer(6, "WORKOUT_1"), "LAP"))
        assertNull(TimerNameCodec.withName(frame(0x2A, 0x01, 0x41), "LAP"))
        assertNull(TimerNameCodec.withName(frame(0x44, 0x01, 0, 0), "LAP"))
    }
}
