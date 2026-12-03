package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Sections exactly as a GBX-H5600 sent them (frames from field logs); the expected values are what the watch showed. */
class H5600FieldLogTest {
    private val brussels = ZoneId.of("Europe/Brussels")

    private fun hex(s: String) = s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())

    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    private fun frame(tag: Int, body: ByteArray) = byteArrayOf(tag.toByte()) + le32(body.size + 5) + body

    /** The header of a read at 2026-11-27 10:47 UTC with [steps] and [energy]. */
    private fun header(steps: Int, energy: Int) =
        byteArrayOf(0x00, 0x0F, 0x00, 0x00, 0x00, 26, 11, 27, 10, 47) + le32(0) + le16(steps) + le16(0) + le16(energy)

    private fun notifications(vararg blocks: ByteArray): List<ByteArray> =
        blocks.flatMap { block ->
            block.toList().chunked(512).flatMap { chunk -> chunk.map { (it.toInt() xor 0xFF).toByte() } + listOf<Byte>(0, 0) }
        }.chunked(18).map { byteArrayOf(0x05) + it.toByteArray() }

    /** Current values (0x65) of the read of 2026-11-27 10:47 UTC. */
    private val current = hex(
        "5B FE FF FF FF FE FE FF FE FF 60 00 00 00 00 62 00 00 09 00 0A 2E 00 05 2D 00 00 00 00 04 09 04 29 39 00 14 31 61 " +
            "FE ".repeat(48) + "00 5E 82 00 2B 00 4D 00",
    )

    /** Closed days (0x63) of the reads of 2026-11-27 23:04 UTC and 2026-11-28 23:15 UTC. */
    private val closed27 = hex(
        "26 11 27 04 5D 35 AB 07 00 5C 30 14 00 00 40 1F 00 00 40 00 60 00 00 00 00 62 00 00 13 00 3B 19 00 1C 1D 00 00 00 " +
            "00 11 25 04 2E 06 01 2D 32 FF 61 " + "FE ".repeat(48) + "00 FF 5E 8E 00 28 00 4E 00 64 FF FF",
    )
    private val closed28 = hex(
        "26 11 28 04 5D ED 11 06 00 5C 05 1C 00 00 40 1F 00 00 59 00 60 00 00 00 00 62 00 00 00 01 0F 30 00 04 13 00 00 00 " +
            "00 0C 11 07 1D 14 01 20 18 FF 61 " + "FE ".repeat(48) + "00 FF 5E 81 00 33 00 4F 00 64 FF FF",
    )

    @Test
    fun theActivityTimesOfTheCurrentValuesAddUpToTheActiveTime() {
        val slots = frame(0x50, le16(12) + le16(0x0904) + le16(0) + le16(0x0904))
        val energy = frame(0x51, hex("76 04 04 09 44 06 04 09"))
        val data = H5600HealthDecoder.decode(
            notifications(header(steps = 890, energy = 1469), frame(0x65, current), slots, energy),
            linkedMapOf(0x65 to current.size + 5, 0x50 to 13, 0x51 to 13),
            brussels,
        )!!
        val a = data.h5600!!.activity!!
        assertEquals(9, a.runSeconds)
        assertEquals(646, a.walkSeconds)
        assertEquals(345, a.cycleSeconds)
        assertEquals(0, a.sittingSeconds)
        assertEquals(249, a.otherSeconds)
        assertEquals(16917, a.unnamedSeconds)
        assertEquals(1249, a.activeSeconds)
        assertTrue(a.partsMatchTotal)
        // Running is one of the parts: without it the total would be 9 s off and the warning would fire.
        assertTrue(data.warnings.none { it.contains("differs") })
        assertEquals(1469, data.h5600!!.energyKcal)
        assertTrue(data.warnings.none { it.contains("provisional") })
        // Energy slots are kcal x 128, cut to whole kcal: 1142 / 128 = 8 and 1604 / 128 = 12, both in hour 11 local.
        assertEquals(20, data.h5600!!.hourlyKcal[11])
        assertEquals(12, data.hourlyByHour[11])
    }

    @Test
    fun aReadWithStepSlotsButNoEnergySlotsKeepsItsSteps() {
        val slots = frame(0x50, le16(40_000) + le16(0x0904) + le16(65_501) + le16(0x0904))
        val data = H5600HealthDecoder.decode(
            notifications(header(steps = 890, energy = 1469), slots),
            linkedMapOf(0x50 to 13),
            brussels,
        )!!
        // Up to 65500 a slot is a value; above it, no data.
        assertEquals(40_000, data.hourlyByHour[11])
        assertEquals(listOf(0), data.hourlyIntervals.map { it.index })
    }

    @Test
    fun theClosedDayOf27NovemberHoldsItsFinalTotals() {
        val day = H5600HealthDecoder.closedDays(closed27).single()
        assertEquals(LocalDate.of(2026, 11, 27), day.date)
        assertEquals(4, day.zoneQuarterHours)
        assertEquals(5168, day.steps)
        assertEquals(8000, day.stepGoal)
        assertEquals(64, day.goalPercent)
        // 0x07AB35 = 502581 = kcal x 128.
        assertEquals(3926, day.energyKcal)
        val a = day.activity!!
        assertEquals(6350, a.activeSeconds)
        assertEquals(listOf(19, 3565, 1709, 0, 1057), listOf(a.runSeconds, a.walkSeconds, a.cycleSeconds, a.sittingSeconds, a.otherSeconds))
        assertTrue(a.partsMatchTotal)
        assertEquals(142, day.heartRate!!.maxBpm)
        assertEquals(40, day.heartRate!!.minBpm)
        assertEquals(78, day.heartRate!!.restingBpm)
    }

    @Test
    fun closedDaysComeOldestFirstAndTheNewestIsTheDailySummary() {
        val days = H5600HealthDecoder.closedDays(closed28 + closed27)
        assertEquals(listOf(LocalDate.of(2026, 11, 27), LocalDate.of(2026, 11, 28)), days.map { it.date })
        assertEquals(7173, days[1].steps)
        assertEquals(89, days[1].goalPercent)
        assertEquals(5544, days[1].activity!!.activeSeconds)
        assertTrue(days[1].activity!!.partsMatchTotal)

        val data = H5600HealthDecoder.decode(
            notifications(header(steps = 0, energy = 8), frame(0x63, closed27 + closed28)),
            linkedMapOf(0x63 to 2 * 109 + 5),
            brussels,
        )!!
        assertEquals(2, data.h5600!!.closedDays.size)
        @Suppress("DEPRECATION")
        assertEquals(7173L, data.h5600!!.dailySummary!!.steps)
    }

    @Test
    fun aClosedDayWithoutItsGroupTagsHasNoValues() {
        val broken = closed27.copyOf().also { it[4] = 0; it[9] = 0; it[25] = 0; it[99] = 0 }
        val day = H5600HealthDecoder.closedDays(broken).single()
        assertNull(day.energyKcal)
        assertNull(day.steps)
        assertNull(day.activity)
        assertNull(day.heartRate)
        assertTrue(H5600HealthDecoder.closedDays(closed27.copyOf(100)).isEmpty())
    }

    private fun night(): Pair<ByteArray, ByteArray> {
        val lines = javaClass.getResourceAsStream("/h5600_night_2026-11-28.txt")!!.bufferedReader().readLines().filter { !it.startsWith("#") }
        return hex(lines[0]) to hex(lines[1])
    }

    @Test
    fun theStagesStartAtTheNightsStartNotAtTheStageRecordsOwnTime() {
        val (nightRecord, stageRecord) = night()
        val sleep = H5600SleepDecoder.decode(stageRecord, nightRecord, brussels)
        val n = sleep.night!!
        assertEquals(LocalDate.of(2026, 11, 28), n.date)
        // 02:22 to 06:24 UTC.
        assertEquals(LocalDateTime.of(2026, 11, 28, 3, 22), n.fellAsleep)
        assertEquals(LocalDateTime.of(2026, 11, 28, 7, 24), n.wokeUp)
        assertEquals(52, n.sleepScore)
        // The stage record's own time (27 November 21:22:07) lies five hours earlier; the stages follow the night.
        assertEquals(LocalDateTime.of(2026, 11, 28, 3, 22), sleep.stagesStart)
        assertEquals(LocalDateTime.of(2026, 11, 28, 3, 22), sleep.stages.first().time)
        assertEquals("awake", sleep.stages.first().stage)
        assertEquals(LocalDateTime.of(2026, 11, 28, 3, 22, 30), sleep.stages[1].time)
        assertTrue(sleep.stages.all { !it.time.isBefore(n.fellAsleep) && !it.time.isAfter(n.wokeUp) })
        // The stages add up to the night's totals.
        val minutes = sleep.stages.zipWithNext { a, b -> a.stage to java.time.Duration.between(a.time, b.time).seconds }
            .groupBy({ it.first }, { it.second }).mapValues { (_, s) -> s.sum() / 60 }
        assertEquals(n.deepMinutes, minutes["deep"]!!.toInt())
        assertEquals(n.lightMinutes, minutes["light"]!!.toInt())
        assertEquals(n.remMinutes, minutes["rem"]!!.toInt())
    }

    @Test
    fun aStageRecordWithoutANightStartIsLeftOut() {
        val (nightRecord, stageRecord) = night()
        val noStart = nightRecord.copyOf().also { it[48] = 0xFE.toByte(); it[49] = 0xFE.toByte() }
        val sleep = H5600SleepDecoder.decode(stageRecord, noStart, brussels)
        assertTrue(sleep.stages.isEmpty())
        assertNull(sleep.stagesStart)
        // A stage record with no valid time of its own is no record.
        val noMark = stageRecord.copyOf().also { for (i in 0 until 6) it[i] = 0xFE.toByte() }
        assertTrue(H5600SleepDecoder.decode(noMark, nightRecord, brussels).stages.isEmpty())
    }

    @Test
    fun aNightAcrossMidnightIsDatedByItsEnd() {
        val (nightRecord, _) = night()
        // 22:40 UTC to 05:10 UTC: the end is on the next day.
        val r = nightRecord.copyOf().also { it[48] = 22; it[49] = 40; it[50] = 5; it[51] = 10 }
        val n = H5600SleepDecoder.decode(null, r, brussels).night!!
        assertEquals(LocalDateTime.of(2026, 11, 28, 23, 40), n.fellAsleep)
        assertEquals(LocalDateTime.of(2026, 11, 29, 6, 10), n.wokeUp)
        assertEquals(LocalDate.of(2026, 11, 29), n.date)
    }

    @Test
    fun rechargeStatusSixIsVeryGood() {
        val (nightRecord, _) = night()
        fun status(v: Int) = H5600SleepDecoder.decode(null, nightRecord.copyOf().also { it[5] = v.toByte() }, brussels).night!!.rechargeStatus
        assertEquals(6, status(6))
        assertEquals(1, status(1))
        assertNull(status(0))
        assertNull(status(7))
    }

    @Test
    fun theClosedDaysOfTheFieldLogsHaveNoStepReminderAndOneWithTimesReadsThem() {
        assertTrue(H5600HealthDecoder.closedDays(closed27 + closed28).all { it.stepReminders.isEmpty() })
        val day = closed27.copyOf()
        // Group 0x61 sits at record offset 48: two times, the rest no data.
        assertEquals(0x61, day[48].toInt() and 0xFF)
        day[49] = 0x10; day[50] = 0x15; day[51] = 0x16; day[52] = 0x45
        assertEquals(listOf(java.time.LocalTime.of(10, 15), java.time.LocalTime.of(16, 45)), H5600HealthDecoder.closedDays(day).single().stepReminders)
    }
}
