package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Sections in the layout a GBX-H5600 sends, with made-up values; the expected values follow from those bytes. */
class H5600SectionLayoutTest {
    private val zone = ZoneOffset.ofHours(2)

    private fun hex(s: String) = s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())

    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    private fun frame(
        tag: Int,
        body: ByteArray,
    ) = byteArrayOf(tag.toByte()) + le32(body.size + 5) + body

    /** The header of a read at 2025-03-14 09:37 UTC with [steps] and [energy]. */
    private fun header(
        steps: Int,
        energy: Int,
    ) = byteArrayOf(0x00, 0x0F, 0x00, 0x00, 0x00, 25, 3, 14, 9, 37) + le32(0) + le16(steps) + le16(0) + le16(energy)

    private fun notifications(vararg blocks: ByteArray): List<ByteArray> =
        blocks.flatMap { block ->
            block.toList().chunked(512).flatMap { chunk -> chunk.map { (it.toInt() xor 0xFF).toByte() } + listOf<Byte>(0, 0) }
        }.chunked(18).map { byteArrayOf(0x05) + it.toByteArray() }

    /** Current values (0x65) of the read of 2025-03-14 09:37 UTC. */
    private val current =
        hex(
            "5B FE FF FF FF FE FE FF FE FF 60 00 00 00 00 62 00 00 0E 00 0C 05 00 03 14 00 00 00 00 06 29 03 34 12 00 16 14 61 " +
                "FE ".repeat(48) + "00 5E 7C 00 30 00 49 00",
        )

    /** Closed days (0x63) of 2025-03-14 and 2025-03-15. */
    private val closedHex =
        "25 03 14 08 5D B9 9D 05 00 5C 15 19 00 00 4C 1D 00 00 55 00 60 00 00 00 00 62 00 01 02 00 30 0A 00 15 2D 00 00 00 " +
            "00 09 21 05 0C 28 01 14 1E FF 61 " + "FE ".repeat(48) + "00 FF 5E 97 00 2E 00 40 00 64 FF FF"
    private val closed14 = hex(closedHex)
    private val closed15 =
        hex(
            "25 03 15 08 5D 14 2D 05 00 5C 4B 1B 00 00 4C 1D 00 00 5D 00 60 00 00 00 00 62 00 00 00 01 02 1F 00 07 0C 00 00 00 " +
                "00 0E 08 03 3A 01 01 17 33 FF 61 " + "FE ".repeat(48) + "00 FF 5E 88 00 31 00 42 00 64 FF FF",
        )

    @Test
    fun theActivityTimesOfTheCurrentValuesAddUpToTheActiveTime() {
        val slots = frame(0x50, le16(17) + le16(0x0904) + le16(0) + le16(0x0904))
        val energy = frame(0x51, hex("F2 03 04 09 62 07 04 09"))
        val data =
            H5600HealthDecoder.decode(
                notifications(header(steps = 2315, energy = 1730), frame(0x65, current), slots, energy),
                linkedMapOf(0x65 to current.size + 5, 0x50 to 13, 0x51 to 13),
                zone,
            )!!
        val a = data.h5600!!.activity!!
        assertEquals(14, a.runSeconds)
        assertEquals(725, a.walkSeconds)
        assertEquals(200, a.cycleSeconds)
        assertEquals(0, a.sittingSeconds)
        assertEquals(401, a.otherSeconds)
        assertEquals(13938, a.stillSeconds)
        assertEquals(1340, a.activeSeconds)
        assertTrue(a.partsMatchTotal)
        // Running is one of the parts: without it the total would be 14 s off and the warning would fire.
        assertTrue(data.warnings.none { it.contains("differs") })
        assertEquals(1730, data.h5600!!.energyKcal)
        assertTrue(data.warnings.none { it.contains("provisional") })
        // Energy slots are kcal x 128, summed before rounding: (1010 + 1890) / 128 = 22.7, both in hour 11 local.
        assertEquals(23, data.h5600!!.hourlyKcal[11])
        assertEquals(17, data.hourlyByHour[11])
    }

    @Test
    fun aReadWithStepSlotsButNoEnergySlotsKeepsItsSteps() {
        val slots = frame(0x50, le16(40_000) + le16(0x0904) + le16(65_501) + le16(0x0904))
        val data =
            H5600HealthDecoder.decode(
                notifications(header(steps = 2315, energy = 1730), slots),
                linkedMapOf(0x50 to 13),
                zone,
            )!!
        // Up to 65500 a slot is a value; above it, no data.
        assertEquals(40_000, data.hourlyByHour[11])
        assertEquals(listOf(0), data.hourlyIntervals.map { it.index })
    }

    @Test
    fun aClosedDayGoalOutsideTheWatchLimitsIsDropped() {
        fun goal(bytes: String) = H5600HealthDecoder.closedDays(hex(closedHex.replaceFirst("4C 1D 00 00", bytes))).single().stepGoal
        // 120,000 needs the third byte
        assertEquals(120_000, goal("C0 D4 01 00"))
        assertEquals(null, goal("FF FF FF 00"))
        assertEquals(null, goal("32 00 00 00"))
    }

    @Test
    fun aClosedDayHoldsItsFinalTotals() {
        val day = H5600HealthDecoder.closedDays(closed14).single()
        assertEquals(LocalDate.of(2025, 3, 14), day.date)
        assertEquals(8, day.zoneQuarterHours)
        assertEquals(6421, day.steps)
        assertEquals(7500, day.stepGoal)
        assertEquals(85, day.goalPercent)
        // 0x059DB9 = 368057 = kcal x 128.
        assertEquals(2875, day.energyKcal)
        val a = day.activity!!
        assertEquals(4830, a.activeSeconds)
        assertEquals(listOf(62, 2890, 1305, 0, 573), listOf(a.runSeconds, a.walkSeconds, a.cycleSeconds, a.sittingSeconds, a.otherSeconds))
        assertTrue(a.partsMatchTotal)
        assertEquals(151, day.heartRate!!.maxBpm)
        assertEquals(46, day.heartRate!!.minBpm)
        assertEquals(64, day.heartRate!!.restingBpm)
    }

    @Test
    fun closedDaysComeOldestFirstAndTheNewestIsTheDailySummary() {
        val days = H5600HealthDecoder.closedDays(closed15 + closed14)
        assertEquals(listOf(LocalDate.of(2025, 3, 14), LocalDate.of(2025, 3, 15)), days.map { it.date })
        assertEquals(6987, days[1].steps)
        assertEquals(93, days[1].goalPercent)
        assertEquals(2650, days[1].energyKcal)
        assertEquals(5031, days[1].activity!!.activeSeconds)
        assertTrue(days[1].activity!!.partsMatchTotal)

        val data =
            H5600HealthDecoder.decode(
                notifications(header(steps = 0, energy = 8), frame(0x63, closed14 + closed15)),
                linkedMapOf(0x63 to 2 * 109 + 5),
                zone,
            )!!
        assertEquals(2, data.h5600!!.closedDays.size)
        @Suppress("DEPRECATION")
        assertEquals(6987L, data.h5600!!.dailySummary!!.steps)
    }

    @Test
    fun aClosedDayWithoutItsGroupTagsHasNoValues() {
        val broken =
            closed14.copyOf().also {
                it[4] = 0
                it[9] = 0
                it[25] = 0
                it[99] = 0
            }
        val day = H5600HealthDecoder.closedDays(broken).single()
        assertNull(day.energyKcal)
        assertNull(day.steps)
        assertNull(day.activity)
        assertNull(day.heartRate)
        assertTrue(H5600HealthDecoder.closedDays(closed14.copyOf(100)).isEmpty())
    }

    private fun night(): Pair<ByteArray, ByteArray> {
        val lines =
            javaClass.getResourceAsStream(
                "/h5600_night_sample.txt",
            )!!.bufferedReader().readLines().filter { !it.startsWith("#") }
        return hex(lines[0]) to hex(lines[1])
    }

    @Test
    fun theStagesStartAtTheNightsStartNotAtTheStageRecordsOwnTime() {
        val (nightRecord, stageRecord) = night()
        val sleep = H5600SleepDecoder.decode(stageRecord, nightRecord, zone)
        val n = sleep.night!!
        assertEquals(LocalDate.of(2025, 3, 15), n.date)
        // 01:48 to 06:12 UTC.
        assertEquals(LocalDateTime.of(2025, 3, 15, 3, 48), n.fellAsleep)
        assertEquals(LocalDateTime.of(2025, 3, 15, 8, 12), n.wokeUp)
        assertEquals(71, n.sleepScore)
        assertEquals(260, n.totalSleepMinutes)
        assertEquals(4, n.awakeMinutes)
        // The stage record's own time (14 March 20:48:15) lies five hours earlier; the stages follow the night.
        assertEquals(LocalDateTime.of(2025, 3, 15, 3, 48), sleep.stagesStart)
        assertEquals(LocalDateTime.of(2025, 3, 15, 3, 48), sleep.stages.first().time)
        assertEquals("awake", sleep.stages.first().stage)
        assertEquals(LocalDateTime.of(2025, 3, 15, 3, 48, 30), sleep.stages[1].time)
        assertEquals(LocalDateTime.of(2025, 3, 15, 8, 12), sleep.stages.last().time)
        assertTrue(sleep.stages.all { !it.time.isBefore(n.fellAsleep) && !it.time.isAfter(n.wokeUp) })
        // The stages add up to the night's totals.
        val minutes =
            sleep.stages.zipWithNext { a, b -> a.stage to java.time.Duration.between(a.time, b.time).seconds }
                .groupBy({ it.first }, { it.second }).mapValues { (_, s) -> s.sum() / 60 }
        assertEquals(listOf(37, 168, 55), listOf(n.deepMinutes, n.lightMinutes, n.remMinutes))
        assertEquals(n.deepMinutes, minutes["deep"]!!.toInt())
        assertEquals(n.lightMinutes, minutes["light"]!!.toInt())
        assertEquals(n.remMinutes, minutes["rem"]!!.toInt())
    }

    @Test
    fun aStageRecordWithoutANightStartIsLeftOut() {
        val (nightRecord, stageRecord) = night()
        val noStart =
            nightRecord.copyOf().also {
                it[48] = 0xFE.toByte()
                it[49] = 0xFE.toByte()
            }
        val sleep = H5600SleepDecoder.decode(stageRecord, noStart, zone)
        assertTrue(sleep.stages.isEmpty())
        assertNull(sleep.stagesStart)
        // A stage record with no valid time of its own is no record.
        val noMark = stageRecord.copyOf().also { for (i in 0 until 6) it[i] = 0xFE.toByte() }
        assertTrue(H5600SleepDecoder.decode(noMark, nightRecord, zone).stages.isEmpty())
    }

    @Test
    fun aNightAcrossMidnightIsDatedByItsEnd() {
        val (nightRecord, _) = night()
        // 21:40 UTC to 05:10 UTC: the end is on the next day.
        val r =
            nightRecord.copyOf().also {
                it[48] = 21
                it[49] = 40
                it[50] = 5
                it[51] = 10
            }
        val n = H5600SleepDecoder.decode(null, r, zone).night!!
        assertEquals(LocalDateTime.of(2025, 3, 15, 23, 40), n.fellAsleep)
        assertEquals(LocalDateTime.of(2025, 3, 16, 7, 10), n.wokeUp)
        assertEquals(LocalDate.of(2025, 3, 16), n.date)
    }

    @Test
    fun rechargeStatusSixIsVeryGood() {
        val (nightRecord, _) = night()

        fun status(v: Int) =
            H5600SleepDecoder.decode(
                null,
                nightRecord.copyOf().also { it[5] = v.toByte() },
                zone,
            ).night!!.rechargeStatus
        assertEquals(6, status(6))
        assertEquals(1, status(1))
        assertNull(status(0))
        assertNull(status(7))
    }

    @Test
    fun closedDaysWithoutStepRemindersHaveNoneAndOneWithTimesReadsThem() {
        assertTrue(H5600HealthDecoder.closedDays(closed14 + closed15).all { it.stepReminders.isEmpty() })
        val day = closed14.copyOf()
        // Group 0x61 sits at record offset 48: two times, the rest no data.
        assertEquals(0x61, day[48].toInt() and 0xFF)
        day[49] = 0x10; day[50] = 0x15; day[51] = 0x16; day[52] = 0x45
        assertEquals(listOf(java.time.LocalTime.of(10, 15), java.time.LocalTime.of(16, 45)), H5600HealthDecoder.closedDays(day).single().stepReminders)
    }
}
