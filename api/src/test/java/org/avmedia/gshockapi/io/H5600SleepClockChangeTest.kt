package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Nights over a clock change, made-up records: times are UTC, local times come from the zone per instant. */
class H5600SleepClockChangeTest {
    private val brussels = ZoneId.of("Europe/Brussels")

    private fun bcd(value: Int): Byte = (((value / 10) shl 4) or (value % 10)).toByte()

    private fun night(y: Int, mo: Int, d: Int, start: Pair<Int, Int>, end: Pair<Int, Int>, zoneByte: Int = 4): ByteArray {
        val r = ByteArray(55) { 0xFE.toByte() }
        r[0] = bcd(y); r[1] = bcd(mo); r[2] = bcd(d)
        r[3] = zoneByte.toByte()
        r[30] = 80
        r[48] = start.first.toByte(); r[49] = start.second.toByte()
        r[50] = end.first.toByte(); r[51] = end.second.toByte()
        return r
    }

    private fun stages(y: Int, mo: Int, d: Int, pairs: List<Pair<Int, Int>>): ByteArray {
        val r = ByteArray(2016)
        val b = ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN)
        r[0] = bcd(y); r[1] = bcd(mo); r[2] = bcd(d); r[3] = bcd(20); r[4] = bcd(30); r[5] = bcd(0)
        for (i in 0 until 250) {
            val at = 8 + i * 8
            if (i < pairs.size) {
                b.putInt(at, pairs[i].first); b.putInt(at + 4, pairs[i].second)
            } else {
                b.putInt(at, -2); b.putInt(at + 4, 0x7FFFFFFE)
            }
        }
        return r
    }

    @Test
    fun autumnNightIsCountedOnUtc() {
        val n = H5600SleepDecoder.decode(null, night(27, 10, 30, 20 to 30, 4 to 30), brussels).night!!
        assertEquals(LocalDateTime.of(2027, 10, 30, 22, 30), n.fellAsleep)
        assertEquals(LocalDateTime.of(2027, 10, 31, 5, 30), n.wokeUp)
        assertEquals(LocalDate.of(2027, 10, 31), n.date)
        // The local times are 7 hours apart; 8 hours passed.
        assertEquals(480, n.inBedMinutes)
    }

    @Test
    fun autumnStagesStayInTheirOrderThroughTheRepeatedHour() {
        // From 20:30 UTC: 0 s, 3 h 45 (00:15 UTC, 02:15 summer time), 4 h 40 (01:10 UTC, 02:10 winter time).
        val body = stages(27, 10, 30, listOf(0 to -5, 13500 to -6, 16800 to -3))
        val data = H5600SleepDecoder.decode(body, night(27, 10, 30, 20 to 30, 4 to 30), brussels)
        assertEquals(listOf("light", "deep", "rem"), data.stages.map { it.stage })
        assertEquals(
            listOf(LocalDateTime.of(2027, 10, 30, 22, 30), LocalDateTime.of(2027, 10, 31, 2, 15), LocalDateTime.of(2027, 10, 31, 2, 10)),
            data.stages.map { it.time },
        )
    }

    @Test
    fun springNightSkipsTheMissingHour() {
        val n = H5600SleepDecoder.decode(null, night(27, 3, 27, 22 to 0, 5 to 0), brussels).night!!
        assertEquals(LocalDateTime.of(2027, 3, 27, 23, 0), n.fellAsleep)
        assertEquals(LocalDateTime.of(2027, 3, 28, 7, 0), n.wokeUp)
        // The local times are 8 hours apart; 7 hours passed.
        assertEquals(420, n.inBedMinutes)
    }

    @Test
    fun theZoneByteIsNotUsed() {
        val four = H5600SleepDecoder.decode(null, night(26, 12, 3, 22 to 10, 6 to 40, zoneByte = 4), brussels).night!!
        val eight = H5600SleepDecoder.decode(null, night(26, 12, 3, 22 to 10, 6 to 40, zoneByte = 8), brussels).night!!
        assertEquals(four.copy(zoneQuarterHours = null), eight.copy(zoneQuarterHours = null))
        assertEquals(LocalDateTime.of(2026, 12, 3, 23, 10), four.fellAsleep)
    }

    @Test
    fun noWakeUpGivesNoLength() {
        val r = night(26, 12, 3, 22 to 10, 6 to 40)
        r[50] = 0xFE.toByte()
        assertEquals(null, H5600SleepDecoder.decode(null, r, brussels).night!!.inBedMinutes)
    }
}
