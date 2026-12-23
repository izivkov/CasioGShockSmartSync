package org.avmedia.gshockapi.io

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The program timer (0x2A): BCD seconds and minutes per timer, a plain repeat count, the third byte of a timer kept. */
class ProgramTimerCodecTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun changed(
        a: ByteArray,
        b: ByteArray,
    ) = a.indices.filter { a[it] != b[it] }.toSet()

    /** Repeat 1, timer 1 10'00", timers 2 to 5 0'00". */
    private val read = bytes(0x2A, 0x01, 0x00, 0x10, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

    @Test
    fun parsesRepeatAndFiveTimers() {
        val s = ProgramTimerCodec.parse(read)!!
        assertEquals(1, s.repeat)
        assertEquals(5, s.timers.size)
        assertEquals(ProgramTimerCodec.Timer(10, 0, 0), s.timers[0])
        assertEquals(600, s.timers[0].totalSeconds)
        (1..4).forEach { assertEquals(ProgramTimerCodec.Timer(0, 0, 0), s.timers[it]) }
    }

    @Test
    fun refusesOtherFrames() {
        assertNull(ProgramTimerCodec.parse(read.copyOf(16)))
        assertNull(ProgramTimerCodec.parse(read.copyOf().also { it[0] = 0x2B }))
        assertNull(ProgramTimerCodec.parse(read.copyOf().also { it[2] = 0x6A }))
        assertNull(ProgramTimerCodec.withRepeat(bytes(0x2A, 1), 2))
    }

    @Test
    fun theDocumentedExampleIsEncodedByteForByte() {
        // Repeat 3, timer 1 1'30", timer 2 0'45" (third bytes 0 and 3 kept).
        val start =
            read.copyOf().also {
                it[4] = 0
                it[7] = 3
            }
        val repeated = ProgramTimerCodec.withRepeat(start, 3)!!
        val out = ProgramTimerCodec.withTimer(ProgramTimerCodec.withTimer(repeated, 1, 1, 30)!!, 2, 0, 45)!!
        assertArrayEquals(bytes(0x2A, 0x03, 0x30, 0x01, 0x00, 0x45, 0x00, 0x03, 0, 0, 0, 0, 0, 0, 0, 0, 0), out)
    }

    @Test
    fun repeatChangesOnlyItsByteAndKeepsTheRange() {
        val out = ProgramTimerCodec.withRepeat(read, 10)!!
        assertEquals(ProgramTimerCodec.REPEAT_BYTES, changed(read, out))
        assertEquals(10, ProgramTimerCodec.parse(out)!!.repeat)
        assertNull(ProgramTimerCodec.withRepeat(read, 0))
        assertNull(ProgramTimerCodec.withRepeat(read, 11))
    }

    @Test
    fun aTimerChangesOnlyItsMinutesAndSecondsAndKeepsItsThirdByte() {
        val withThirdBytes =
            read.copyOf().also {
                it[4] = 2
                it[16] = 3
            }
        for (n in 1..5) {
            val out = ProgramTimerCodec.withTimer(withThirdBytes, n, 59, 59)!!
            assertEquals(17, out.size)
            assertEquals(ProgramTimerCodec.timerBytes(n), changed(withThirdBytes, out))
            val t = ProgramTimerCodec.parse(out)!!.timers[n - 1]
            assertEquals(59, t.minutes)
            assertEquals(59, t.seconds)
            assertEquals(ProgramTimerCodec.parse(withThirdBytes)!!.timers[n - 1].kind, t.kind)
        }
        assertEquals(0x59.toByte(), ProgramTimerCodec.withTimer(read, 5, 59, 7)!![15])
        assertEquals(0x07.toByte(), ProgramTimerCodec.withTimer(read, 5, 59, 7)!![14])
    }

    /** Each timer is seconds then minutes, both BCD: 0'30" is `30 00`, 1'05" is `05 01`, 10'00" is `00 10`. */
    @Test
    fun minutesAndSecondsAreBcdSecondsFirst() {
        assertArrayEquals(bytes(0x30, 0x00, 0x00), ProgramTimerCodec.withTimer(read, 1, 0, 30)!!.copyOfRange(2, 5))
        assertArrayEquals(bytes(0x05, 0x01, 0x00), ProgramTimerCodec.withTimer(read, 1, 1, 5)!!.copyOfRange(2, 5))
        assertArrayEquals(bytes(0x00, 0x10, 0x00), ProgramTimerCodec.withTimer(read, 1, 10, 0)!!.copyOfRange(2, 5))
        val oneFive =
            read.copyOf().also {
                it[2] = 0x05
                it[3] = 0x01
            }
        assertEquals(ProgramTimerCodec.Timer(1, 5, 0), ProgramTimerCodec.parse(oneFive)!!.timers[0])
    }

    /** A minutes byte written as 0x1E came back from the watch as 0x24 (24 minutes): 0x1E is not BCD and is unreadable. */
    @Test
    fun theWatchCorrectedNonBcdAndTheCodecRefusesIt() {
        assertNull(ProgramTimerCodec.parse(read.copyOf().also { it[3] = 0x1E }))
        assertEquals(24, ProgramTimerCodec.parse(read.copyOf().also { it[3] = 0x24 })!!.timers[0].minutes)
        assertEquals(30, ProgramTimerCodec.parse(read.copyOf().also { it[3] = 0x30 })!!.timers[0].minutes)
    }

    /** The repeat byte is a plain number: 10 is 0x0A, not BCD 0x10. */
    @Test
    fun repeatIsPlain() {
        assertEquals(0x0A.toByte(), ProgramTimerCodec.withRepeat(read, 10)!![1])
    }

    @Test
    fun refusesValuesOutsideTheRanges() {
        assertNull(ProgramTimerCodec.withTimer(read, 0, 1, 0))
        assertNull(ProgramTimerCodec.withTimer(read, 6, 1, 0))
        assertNull(ProgramTimerCodec.withTimer(read, 1, 60, 0))
        assertNull(ProgramTimerCodec.withTimer(read, 1, 0, 60))
        assertNull(ProgramTimerCodec.withTimer(read, 1, -1, 0))
    }
}
