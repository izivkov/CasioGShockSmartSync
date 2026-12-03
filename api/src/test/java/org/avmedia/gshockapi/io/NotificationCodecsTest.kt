package org.avmedia.gshockapi.io

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0x42 and 0x3D frames built from the documented layouts (frame byte = value index + 1). */
class NotificationCodecsTest {
    private fun frame(code: Int, vararg values: Int) = byteArrayOf(code.toByte()) + values.map { it.toByte() }.toByteArray()

    private fun changed(a: ByteArray, b: ByteArray) = a.indices.filter { a[it] != b[it] }.toSet()

    // 0x42: flags 0b1001 = sound mode 1, vibration mode 2; sound mask 0x0105, vibration mask 0x4002, pattern 2, extra byte 0x77.
    private val sounds = frame(0x42, 0b1001, 0x05, 0x01, 0x02, 0x40, 2, 0x77)

    @Test
    fun parsesModesMasksAndPattern() {
        val s = NotificationSoundCodec.parse(sounds)!!
        assertEquals(1, s.soundMode)
        assertEquals(2, s.vibrationMode)
        assertEquals(0x0105, s.soundMask)
        assertEquals(0x4002, s.vibrationMask)
        assertEquals(2, s.pattern)
        assertTrue(s.soundOn(0) && s.soundOn(2) && s.soundOn(8) && !s.soundOn(1))
        assertTrue(s.vibrationOn(1) && s.vibrationOn(14) && !s.vibrationOn(0))
    }

    @Test
    fun theSoundModeChangesOnlyBitsZeroAndOneOfIndexZero() {
        val flags = frame(0x42, 0b1111_1001, 0, 0, 0, 0, 1)
        val after = NotificationSoundCodec.withSoundMode(flags, 2)!!
        assertEquals(0b1111_1010, after[1].toInt() and 0xFF)
        assertEquals(NotificationSoundCodec.MODE_BYTES, changed(flags, after))
    }

    @Test
    fun theVibrationModeChangesOnlyBitsTwoAndThree() {
        val after = NotificationSoundCodec.withVibrationMode(sounds, 0)!!
        assertEquals(0b0001, after[1].toInt())
        assertEquals(NotificationSoundCodec.MODE_BYTES, changed(sounds, after))
    }

    @Test
    fun oneSoundEventChangesOneBitOfTheMask() {
        val on = NotificationSoundCodec.withSoundEvent(sounds, 9, true)!!
        assertEquals(0x0305, NotificationSoundCodec.parse(on)!!.soundMask)
        assertEquals(setOf(3), changed(sounds, on))
        val off = NotificationSoundCodec.withSoundEvent(sounds, 0, false)!!
        assertEquals(0x0104, NotificationSoundCodec.parse(off)!!.soundMask)
        assertEquals(NotificationSoundCodec.SOUND_MASK_BYTES.containsAll(changed(sounds, off)), true)
    }

    @Test
    fun oneVibrationEventLeavesTheSoundMaskAlone() {
        val after = NotificationSoundCodec.withVibrationEvent(sounds, 14, false)!!
        assertEquals(0x0002, NotificationSoundCodec.parse(after)!!.vibrationMask)
        assertEquals(0x0105, NotificationSoundCodec.parse(after)!!.soundMask)
        assertTrue(NotificationSoundCodec.VIBRATION_MASK_BYTES.containsAll(changed(sounds, after)))
    }

    @Test
    fun thePatternChangesOnlyIndexFiveAndTheExtraByteStays() {
        val after = NotificationSoundCodec.withPattern(sounds, 3)!!
        assertEquals(NotificationSoundCodec.PATTERN_BYTES, changed(sounds, after))
        assertEquals(0x77, after[7].toInt())
    }

    @Test
    fun badInputIsRefused() {
        assertNull(NotificationSoundCodec.parse(frame(0x42, 3, 0, 0, 0, 0, 1)))
        assertNull(NotificationSoundCodec.parse(frame(0x42, 0, 0, 0, 0, 0, 4)))
        assertNull(NotificationSoundCodec.parse(frame(0x42, 0, 0, 0, 0))) // 4 value bytes is too short; 5 is the real answer of a GBX-H5600
        assertNull(NotificationSoundCodec.parse(frame(0x41, 0, 0, 0, 0, 0, 1)))
        assertNull(NotificationSoundCodec.withSoundMode(sounds, 3))
        assertNull(NotificationSoundCodec.withSoundEvent(sounds, 15, true))
        assertNull(NotificationSoundCodec.withPattern(sounds, 4))
        assertEquals(15, NotificationSoundCodec.EVENTS.size)
    }

    // 0x3D: command 0x30 as a read returns it; direction 1 (right to left); quiet 2 (during training); pop-up 1; unknown bytes 0xA5 and 0x5A.
    private fun manager(cmd: Int = 0x30, lang: Int = 0b1111_1101, night: Int = 0b1111_1010, popUp: Int = 0xF1) =
        frame(0x3D, cmd, lang, 0xA5, 0, 0, 0, night, 0, 0, 0, 0, 0, 0, 0x5A, 0, 0, popUp)

    @Test
    fun parsesDirectionQuietAndPopUp() {
        val s = NotificationManagerCodec.parse(manager())!!
        assertEquals(NotificationManagerCodec.Setting(1, 2, 1), s)
    }

    @Test
    fun aDirectionChangeSetsCommand31AndTouchesOnlyItsBits() {
        val before = manager()
        val after = NotificationManagerCodec.withTextDirection(before, 0)!!
        assertEquals(0x31, after[1].toInt())
        assertEquals(0b1111_1100, after[2].toInt() and 0xFF)
        assertEquals(NotificationManagerCodec.DIRECTION_BYTES, changed(before, after))
        assertEquals(0, NotificationManagerCodec.parse(after)!!.direction)
        assertEquals(2, NotificationManagerCodec.parse(after)!!.quiet)
    }

    @Test
    fun aQuietChangeSetsCommand32AndTouchesOnlyBitsZeroToTwo() {
        val before = manager()
        val after = NotificationManagerCodec.withQuiet(before, 7)!!
        assertEquals(0x32, after[1].toInt())
        assertEquals(0b1111_1111, after[7].toInt() and 0xFF)
        assertEquals(NotificationManagerCodec.QUIET_BYTES, changed(before, after))
        assertEquals(0b1111_1100, NotificationManagerCodec.withQuiet(before, 4)!![7].toInt() and 0xFF)
        assertEquals(0b1111_1000, NotificationManagerCodec.withQuiet(before, 0)!![7].toInt() and 0xFF)
    }

    @Test
    fun everyKnownValueRoundTrips() {
        for (d in NotificationManagerCodec.DIRECTIONS) for (q in NotificationManagerCodec.QUIET) {
            val start = manager(lang = 0, night = 0)
            val f = NotificationManagerCodec.withQuiet(NotificationManagerCodec.withTextDirection(start, d)!!, q)!!
            val s = NotificationManagerCodec.parse(f)!!
            assertEquals(d, s.direction)
            assertEquals(q, s.quiet)
        }
    }

    @Test
    fun anUnknownValueIsReadButNeverWrittenOverAndLeavesTheOtherFieldWritable() {
        val f = manager(lang = 0b1111_1110, night = 0b1111_1101) // direction 2, quiet 5: neither known
        val s = NotificationManagerCodec.parse(f)!!
        assertEquals(2, s.direction)
        assertEquals(5, s.quiet)
        assertNull(NotificationManagerCodec.withTextDirection(f, 0))
        assertNull(NotificationManagerCodec.withQuiet(f, 0))
        val g = manager(lang = 0b1111_1110) // direction 2, quiet known
        assertEquals(0b1111_1111, NotificationManagerCodec.withQuiet(g, 7)!![7].toInt() and 0xFF)
    }

    @Test
    fun aValueTheWatchAlreadyHasIsNotAChangeAndKeepsTheReadCommand() {
        val before = manager()
        assertArrayEquals(before, NotificationManagerCodec.withTextDirection(before, 1))
        assertArrayEquals(before, NotificationManagerCodec.withQuiet(before, 2))
    }

    @Test
    fun aShortOrForeignManagerFrameOrAnUnknownValueIsRefused() {
        assertNull(NotificationManagerCodec.parse(frame(0x3D, 0x30, 1, 2, 3)))
        assertNull(NotificationManagerCodec.parse(frame(0x42, *IntArray(17))))
        assertNull(NotificationManagerCodec.withTextDirection(manager(), 2))
        assertNull(NotificationManagerCodec.withQuiet(manager(), 1))
        assertNull(NotificationManagerCodec.withQuiet(manager(), 8))
        assertFalse(NotificationManagerCodec.withTextDirection(frame(0x3D, 1), 1) != null)
    }

    // The checked write, with a fake watch that reports command 0x30 on every read, as the watch does.
    private class Watch(var value: ByteArray) {
        val writes = mutableListOf<ByteArray>()

        suspend fun read(code: Int): ByteArray = value.copyOf()

        suspend fun write(frame: ByteArray) {
            writes += frame.copyOf()
            value = frame.copyOf().also { it[1] = 0x30 }
        }
    }

    @Test
    fun theManagerWriteIsReadBackAndEveryOtherByteIsKept() = runBlocking {
        val watch = Watch(manager())
        val original = manager()
        val result = SafeSettingWrite(watch::read, watch::write).update(
            NotificationManagerCodec.CODE, NotificationManagerCodec.QUIET_BYTES, NotificationManagerCodec::expectedBack,
        ) { NotificationManagerCodec.withQuiet(it, 6) }
        assertEquals(SettingWriteResult.Done, result)
        assertEquals(1, watch.writes.size)
        assertEquals(0x32, watch.writes[0][1].toInt())
        for (i in original.indices) if (i !in NotificationManagerCodec.QUIET_BYTES) assertEquals(original[i], watch.value[i])
    }

    @Test
    fun anUnchangedManagerValueWritesNothing() = runBlocking {
        val watch = Watch(manager())
        val result = SafeSettingWrite(watch::read, watch::write).update(
            NotificationManagerCodec.CODE, NotificationManagerCodec.DIRECTION_BYTES, NotificationManagerCodec::expectedBack,
        ) { NotificationManagerCodec.withTextDirection(it, 1) }
        assertEquals(SettingWriteResult.Unchanged, result)
        assertTrue(watch.writes.isEmpty())
    }

    // A GBX-H5600, exact answers.
    @Test
    fun theRealSoundAnswerOfFiveValueBytesParsesWithoutAPatternAndIsWrittenBackAsFive() {
        val real = byteArrayOf(0x42, 0x0A, 0xFF.toByte(), 0x7F, 0xFF.toByte(), 0x7F)
        val s = NotificationSoundCodec.parse(real)!!
        assertEquals(2, s.soundMode)
        assertEquals(2, s.vibrationMode)
        assertEquals(0x7FFF, s.soundMask)
        assertEquals(0x7FFF, s.vibrationMask)
        assertEquals(null, s.pattern)
        assertEquals(null, NotificationSoundCodec.withPattern(real, 1))
        assertEquals(6, NotificationSoundCodec.withSoundMode(real, 0)!!.size)
    }

    @Test
    fun theRealNotificationManagerAnswerParses() {
        val real = "3D 30 00 02 01 00 03 00 2F 28 00 28 00 28 00 FA 00 00".split(' ').map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(NotificationManagerCodec.Setting(0, 0, 0), NotificationManagerCodec.parse(real)) // left to right, never quiet
        assertEquals(true, NotificationManagerCodec.parse(real.copyOf(17)) != null)
    }
}
