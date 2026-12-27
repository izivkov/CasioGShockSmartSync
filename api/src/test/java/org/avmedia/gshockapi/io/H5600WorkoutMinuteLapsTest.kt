package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One-minute walking laps and the guessed sports, on made-up records built from the layouts. */
class H5600WorkoutMinuteLapsTest {
    private fun hex(s: String) = s.split(' ').filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    private val normal = hex(
        "25 FE 00 01 00 00 01 00 00 00 A0 42 12 30 5A 64 50 02 00 01 00 6E 00 46 00 00 00 A0 42 00 03 00 14 00 37 00 37 00 FE FF",
    )

    // Motion sensor kind: same head and values up to the pause flag, then arm swing 18 and lap number 2.
    private val motion = hex("31 FE 00 02 00 00 01 00 00 00 A0 42 12 30 5A 64 50 02 00 01 00 6E 00 46 00 00 00 20 43 00 12 00 02 00")

    @Test
    fun readsANormalMinuteLap() {
        assertEquals(40, normal.size)
        assertEquals(40, WorkoutRecords.MINUTE_LAP_BYTES)
        val lap = WorkoutRecords.minuteLaps(normal).single()
        assertEquals(60, lap.atSeconds)
        assertEquals(60, lap.lapSeconds)
        assertFalse(lap.manual)
        assertEquals(80.0, lap.distance!!, 0.001)
        assertEquals(750, lap.pace)
        assertNull(lap.speed)
        assertEquals(90, lap.hrAvg); assertEquals(100, lap.hrMax); assertEquals(80, lap.hrMin)
        assertEquals(2, lap.ascent); assertEquals(1, lap.descent)
        assertEquals(110, lap.cadence)
        assertEquals(70, lap.stride)
        assertEquals(80.0, lap.totalDistance!!, 0.001)
        assertEquals(3.0, lap.extras["cadDiff"])
        assertEquals(20.0, lap.extras["armSwing"])
        assertEquals(55.0, lap.extras["cadL"])
        assertEquals(55.0, lap.extras["cadR"])
        assertEquals(-2.0, lap.extras["cadRatio"])
    }

    @Test
    fun aMotionSensorLapAfterANormalOneIsReadWithItsOwnSize() {
        assertEquals(34, motion.size)
        assertEquals(34, WorkoutRecords.MINUTE_LAP_MS_BYTES)
        val laps = WorkoutRecords.minuteLaps(normal + motion)
        assertEquals(2, laps.size)
        val ms = laps[1]
        assertEquals(1, ms.index)
        assertEquals(120, ms.atSeconds)
        assertEquals(160.0, ms.totalDistance!!, 0.001)
        assertEquals(18.0, ms.extras["armSwing"])
        assertEquals(2.0, ms.extras["msLapNo"])
        assertNull(ms.extras["cadDiff"])
        assertNull(laps[0].extras["msLapNo"])
    }

    @Test
    fun aCutRecordIsDroppedWithoutACrash() {
        assertTrue(WorkoutRecords.minuteLaps(normal.copyOf(20)).isEmpty())
        assertEquals(1, WorkoutRecords.minuteLaps(normal + motion.copyOf(10)).size)
        assertTrue(WorkoutRecords.minuteLaps(ByteArray(0)).isEmpty())
    }

    @Test
    fun theWalkingLapNamesTheArmSwingAndBothCadences() {
        val lap = Bytes().u8(0x22).u8(0xFE).u8(0).bcd(1).bcd(0).hms(0, 1, 0)
            .f(80f).ms(12, 30).f(6.4f).u8(90).u8(100).u8(80).u16(2).u16(1).u16(110).u16(70).f(80f).u8(0)
            .u16(3).u16(20).u16(54).u16(56).u16(0xFFFE).bytes()
        val l = WorkoutRecords.laps(5, lap).single()
        assertEquals(20.0, l.extras["armSwing"])
        assertEquals(54.0, l.extras["cadL"])
        assertEquals(56.0, l.extras["cadR"])
        assertEquals(-2.0, l.extras["cadRatio"])
    }

    private fun headerWithMinuteLaps(sport: Int, minuteBytes: Int): WorkoutHeader {
        val h = WorkoutTestData.header(sport = sport)
        WorkoutTestData.at(h, 26, Bytes().u32(minuteBytes.toLong()).bytes())
        return WorkoutHeader.decode(h)!!
    }

    @Test
    fun aWalkingSessionKeepsItsMinuteLaps() {
        val payload = normal + normal
        val h = headerWithMinuteLaps(5, payload.size)
        val s = WorkoutSessionBuilder.build(3, h, emptyList(), emptyList(), listOf(WorkoutTestData.block(payload)))
        assertEquals(2, s.minuteLaps.size)
        assertEquals(listOf(0, 1), s.minuteLaps.map { it.index })
        assertEquals("Workout read: slot 3 minute laps 80 bytes announced, 80 read, 2 records", WorkoutSessionBuilder.minuteLapLine(3, h, listOf(WorkoutTestData.block(payload)), s))
    }

    @Test
    fun anotherSportHasNoMinuteLaps() {
        val h = headerWithMinuteLaps(1, normal.size)
        assertTrue(WorkoutSessionBuilder.build(0, h, emptyList(), emptyList(), listOf(WorkoutTestData.block(normal))).minuteLaps.isEmpty())
    }

    @Test
    fun aGuessedSportIsDecodedLikeWalkingAndLoggedOnceWithItsHeader() {
        val h = WorkoutHeader.decode(WorkoutTestData.header(sport = 6))!!
        assertTrue(WorkoutSportFamily.isInferred(6))
        assertEquals(WorkoutSportFamily.WALKING, WorkoutSportFamily.of(6))
        assertEquals(WorkoutRecords.lapRecordSize(5), WorkoutRecords.lapRecordSize(6))
        val line = WorkoutSessionBuilder.inferredLine(4, h)!!
        assertTrue(line.startsWith("Workout read: slot 4 sport 6 has no known layout"))
        assertTrue(line.endsWith(h.raw.joinToString(" ") { "%02X".format(it) }))
        assertEquals(1, line.lines().size)
        assertNull(WorkoutSessionBuilder.inferredLine(4, WorkoutHeader.decode(WorkoutTestData.header(sport = 5))!!))
    }
}
