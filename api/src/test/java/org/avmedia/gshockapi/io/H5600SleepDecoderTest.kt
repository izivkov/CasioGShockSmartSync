package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** Sleep sections on made-up records: the watch keeps UTC, the decoder gives the wall clock of the zone it is handed. */
class H5600SleepDecoderTest {
    private fun bcd(value: Int): Byte = (((value / 10) shl 4) or (value % 10)).toByte()

    /** A 55-byte nightly record for 2026-11-21 with every field set. */
    private fun fullNight(): ByteArray {
        val r = ByteArray(55) { 0xFE.toByte() }
        val b = ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN)
        r[0] = bcd(26)
        r[1] = bcd(11)
        r[2] = bcd(21)
        r[3] = (-16).toByte()
        r[5] = 3
        r[6] = 4
        r[12] = 52
        r[13] = 55
        b.putShort(14, 1100)
        b.putShort(16, 1150)
        b.putShort(18, 48)
        b.putShort(20, 50)
        b.putFloat(22, 14.5f)
        b.putFloat(26, 15.0f)
        r[30] = 82
        r[34] = 7
        r[35] = 12
        r[40] = 18
        r[42] = 1
        r[43] = 40
        r[44] = 1
        r[45] = 20
        r[46] = 4
        r[47] = 12
        r[48] = 23
        r[49] = 10
        r[50] = 6
        r[51] = 22
        return r
    }

    private fun stageRecord(): ByteArray {
        val r = ByteArray(2016)
        val b = ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN)
        r[0] = bcd(26)
        r[1] = bcd(11)
        r[2] = bcd(21)
        r[3] = bcd(23)
        r[4] = bcd(10)
        r[5] = bcd(0)
        val pairs = listOf(0 to -2, 600 to -5, 2400 to -6, 5400 to -3, 7200 to -2)
        for (i in 0 until 250) {
            val at = 8 + i * 8
            if (i < pairs.size) {
                b.putInt(at, pairs[i].first)
                b.putInt(at + 4, pairs[i].second)
            } else {
                b.putInt(at, -2)
                b.putInt(at + 4, 0x7FFFFFFE)
            }
        }
        return r
    }

    @Test
    fun aNightIsDatedByTheLocalDateOfItsEnd() {
        // 23:10 to 06:22 UTC on a record dated the 21st: the night ends on the 22nd.
        assertEquals(LocalDate.of(2026, 11, 22), H5600SleepDecoder.decode(null, fullNight()).night!!.date)
    }

    @Test
    fun readsTheStageTimelineAsSecondsFromItsNightsStart() {
        // The stage record's own time (23:10 here) is only a validity mark; the night's start (0x5A) anchors it.
        val r = stageRecord()
        r[3] = bcd(5)
        val data = H5600SleepDecoder.decode(r, fullNight())
        val start = LocalDateTime.of(2026, 11, 21, 23, 10)
        assertEquals(start, data.stagesStart)
        assertEquals(
            listOf(
                "awake" to start,
                "light" to start.plusSeconds(600),
                "deep" to start.plusSeconds(2400),
                "rem" to start.plusSeconds(5400),
                "awake" to start.plusSeconds(7200),
            ),
            data.stages.map { it.stage to it.time },
        )
    }

    @Test
    fun aTimelineWithoutANightToAnchorItIsLeftOut() {
        val data = H5600SleepDecoder.decode(stageRecord(), null)
        assertTrue(data.stages.isEmpty())
        assertNull(data.stagesStart)
    }

    private val paris = ZoneId.of("Europe/Paris")

    @Test
    fun nightTimesAreUtcAndComeOutInTheGivenZone() {
        val r = fullNight()
        r[0] = bcd(25)
        r[1] = bcd(1)
        r[2] = bcd(14)
        r[3] = 4
        r[48] = 1
        r[49] = 5
        r[50] = 5
        r[51] = 40
        val night = H5600SleepDecoder.decode(null, r, paris).night!!
        assertEquals(LocalDateTime.of(2025, 1, 14, 2, 5), night.fellAsleep)
        assertEquals(LocalDateTime.of(2025, 1, 14, 6, 40), night.wokeUp)
        assertEquals(4, night.zoneQuarterHours)
        assertEquals("the totals do not depend on the zone", 432, night.totalSleepMinutes)
    }

    @Test
    fun summerTimeComesFromTheZoneNotTheZoneByte() {
        val r = fullNight()
        r[0] = bcd(25)
        r[1] = bcd(7)
        r[2] = bcd(9)
        r[3] = 4
        r[48] = 0
        r[49] = 30
        r[50] = 6
        r[51] = 0
        val night = H5600SleepDecoder.decode(null, r, paris).night!!
        assertEquals(LocalDateTime.of(2025, 7, 9, 2, 30), night.fellAsleep)
        assertEquals(LocalDateTime.of(2025, 7, 9, 8, 0), night.wokeUp)
    }

    @Test
    fun aUtcNightOverMidnightGetsItsDayBeforeTheZone() {
        // 23:10 to 06:22 UTC: waking is the next day, then both move an hour on (falling asleep past local midnight).
        val night = H5600SleepDecoder.decode(null, fullNight(), ZoneOffset.ofHours(1)).night!!
        assertEquals(LocalDateTime.of(2026, 11, 22, 0, 10), night.fellAsleep)
        assertEquals(LocalDateTime.of(2026, 11, 22, 7, 22), night.wokeUp)
    }

    @Test
    fun theStageTimelineMovesWithTheZoneAndKeepsItsSpacing() {
        val data = H5600SleepDecoder.decode(stageRecord(), fullNight(), ZoneOffset.ofHours(-4))
        val start = LocalDateTime.of(2026, 11, 21, 19, 10)
        assertEquals(start, data.stagesStart)
        assertEquals(
            listOf(
                start,
                start.plusSeconds(600),
                start.plusSeconds(2400),
                start.plusSeconds(5400),
                start.plusSeconds(7200),
            ),
            data.stages.map {
                it.time
            },
        )
    }

    @Test
    fun withoutAZoneTheTimesStayUtc() {
        assertEquals(
            H5600SleepDecoder.decode(stageRecord(), fullNight()),
            H5600SleepDecoder.decode(stageRecord(), fullNight(), ZoneOffset.UTC),
        )
    }

    @Test
    fun heartRateVariabilityFeFeIsNoData() {
        // FE FE is 65278 as a u16: below the old 0xFFFE limit, it came out as a value.
        val r = fullNight()
        r[18] = 0xFE.toByte()
        r[19] = 0xFE.toByte()
        assertNull(H5600SleepDecoder.decode(null, r).night!!.heartRateVariability)
        r[18] = 0xFF.toByte()
        r[19] = 0xFF.toByte()
        assertNull(H5600SleepDecoder.decode(null, r).night!!.heartRateVariability)
    }

    /** Two nights without a read in between: two 0x5A records and two 0x53 records, each timeline on its own night. */
    @Test
    fun everyNightOfTheReadKeepsItsOwnTimeline() {
        val older = fullNight()
        older[2] = bcd(20)
        val olderStages = stageRecord()
        olderStages[2] = bcd(20)
        val data = H5600SleepDecoder.decode(olderStages + stageRecord(), older + fullNight())
        val byNight = data.stagesByNight
        assertEquals(setOf(LocalDate.of(2026, 11, 21), LocalDate.of(2026, 11, 22)), byNight.keys)
        assertEquals(LocalDateTime.of(2026, 11, 20, 23, 10), byNight[LocalDate.of(2026, 11, 21)]!!.first().time)
        assertEquals(LocalDateTime.of(2026, 11, 21, 23, 10), byNight[LocalDate.of(2026, 11, 22)]!!.first().time)
        // The newest one is still the transfer's timeline.
        assertEquals(LocalDateTime.of(2026, 11, 21, 23, 10), data.stagesStart)
    }
}
