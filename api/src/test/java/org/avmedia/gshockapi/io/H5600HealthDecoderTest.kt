package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Builds a LifeLog stream by hand, so the decoder is checked without a watch or a capture.
 * Expected values are worked out from the layout, not copied from the decoder.
 */
class H5600HealthDecoderTest {
    private val zone = ZoneId.of("America/Toronto")

    private fun le16(value: Int) = byteArrayOf(value.toByte(), (value shr 8).toByte())

    private fun le32(value: Int) = byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte(), (value shr 24).toByte())

    private fun record(
        value: Int,
        flag: Int = 0x08F0,
    ) = le16(value) + le16(flag)

    private fun frame(
        tag: Int,
        records: List<ByteArray>,
    ): ByteArray {
        val body = records.fold(ByteArray(0)) { acc, next -> acc + next }
        return byteArrayOf(tag.toByte()) + le32(body.size + 5) + body
    }

    /** 2026-10-26 22:18 UTC, the time of the 26 October 2026 capture. */
    private fun header(
        steps: Int,
        energy: Int,
        stepsTail: ByteArray = byteArrayOf(0, 0),
        utc: ByteArray = byteArrayOf(26, 10, 26, 22, 18),
    ): ByteArray =
        byteArrayOf(0x00, 0x0F, 0x00, 0x00, 0x00) + utc +
            le32(0) + le16(steps) + stepsTail + le16(energy)

    /**
     * Bulk notifications as the watch sends them: each block in chunks of 512 bytes with a 2-byte
     * checksum after each chunk, payload XOR 0xFF, cut into 0x05-prefixed notifications of 18 bytes.
     */
    private fun notifications(vararg blocks: ByteArray): List<ByteArray> =
        blocks.flatMap { block ->
            block.toList().chunked(512).flatMap { chunk ->
                chunk.map { (it.toInt() xor 0xFF).toByte() } + listOf<Byte>(0x00, 0x00)
            }
        }.chunked(18).map { byteArrayOf(0x05) + it.toByteArray() }

    @Test
    fun decodesTimeStepsEnergyAndSlotsIntoLocalHours() {
        val steps = frame(0x50, listOf(record(10), record(20), record(30)))
        val energy = frame(0x51, listOf(record(100, 0), record(200, 0), record(300, 0)))
        val head = header(steps = 624, energy = 1263)
        val announced = mapOf(0x50 to 17, 0x51 to 17)

        val data = H5600HealthDecoder.decode(notifications(head, steps, energy), announced, zone)

        assertNotNull(data)
        // 22:18 UTC is 18:18 in Toronto (EDT, before the 1 November change)
        assertEquals(LocalDateTime.of(2026, 10, 26, 18, 18), data!!.timestamp)
        assertEquals(1, data.dayOfWeek) // Monday, ISO numbering as in the ABL-100 model
        assertEquals(624, data.currentDaySteps)
        // three slots at 18:18, 18:13 and 18:08 local, all in hour 18
        assertEquals(60, data.hourlyByHour[18])
        assertEquals(3, data.hourlyIntervals.size)
        assertEquals(1263, data.h5600?.energyKcal)
        // Energy slots are kcal x 128, summed per hour before rounding: 100 + 200 + 300 is 4.69 kcal, shown as 5.
        assertEquals(5, data.h5600?.hourlyKcal?.get(18))
    }

    /** Hour 23 had 179 steps before 18:00: yesterday's late slots must not count as today's. */
    @Test
    fun slotsOfThePreviousDayAreNotCountedInTodaysHours() {
        val steps = frame(0x50, listOf(record(10), record(20), record(30), record(179)))
        val energy = frame(0x51, listOf(record(100, 0), record(200, 0), record(300, 0), record(400, 0)))
        // 04:13 UTC on 27 October = 00:13 in Toronto: slots at 00:13, 00:08, 00:03 and 23:58 of the day before
        val head = header(steps = 60, energy = 1263, utc = byteArrayOf(26, 10, 27, 4, 13))
        val data = H5600HealthDecoder.decode(notifications(head, steps, energy), mapOf(0x50 to 21, 0x51 to 21), zone)!!
        assertEquals(LocalDateTime.of(2026, 10, 27, 0, 13), data.timestamp)
        assertEquals(60, data.hourlyByHour[0])
        assertEquals(null, data.hourlyByHour[23])
        assertEquals(4, data.hourlyIntervals.size)
    }

    @Test
    fun doesNotReportStepsWhenTheHeaderLayoutIsNotRecognised() {
        val steps = frame(0x50, listOf(record(10)))
        val energy = frame(0x51, listOf(record(100, 0)))
        val head = header(steps = 624, energy = 1263, stepsTail = byteArrayOf(0x84.toByte(), 0x04))

        val data = H5600HealthDecoder.decode(notifications(head, steps, energy), mapOf(0x50 to 17, 0x51 to 17), zone)

        assertNotNull(data)
        assertNull(data!!.currentDaySteps)
        assertTrue(data.warnings.any { it.contains("not reported") })
    }

    @Test
    fun returnsNullWhenTheStreamHasNoLifeLogHeader() {
        val notStream = notifications(ByteArray(40) { 0x11 })

        assertNull(H5600HealthDecoder.decode(notStream, emptyMap(), zone))
    }

    @Test
    fun readsWatchConditionFlagsForLifeLogAndActivityLog() {
        val head = header(steps = 0, energy = 0)
        // Workouts waiting (byte 7 is 1) and LifeLog waiting (byte 9).
        val condition = byteArrayOf(0x28, 0x06, 0x1A, 0, 0, 0xFA.toByte(), 0, 1, 0, 1)

        val data = H5600HealthDecoder.decode(notifications(head), emptyMap(), zone, watchCondition = condition)

        assertEquals(true, data?.h5600?.lifeLogPending)
        assertEquals(true, data?.h5600?.activityLogPending)
    }

    @Test
    fun byteEightAloneIsNoWaitingWorkout() {
        val head = header(steps = 0, energy = 0)
        // Byte 8 is 04 while a workout runs on the watch; nothing is waiting.
        val running = byteArrayOf(0x28, 0x06, 0x1A, 0, 0, 0xFA.toByte(), 0, 0, 4, 0)

        val data = H5600HealthDecoder.decode(notifications(head), emptyMap(), zone, watchCondition = running)

        assertEquals(false, data?.h5600?.lifeLogPending)
        assertEquals(false, data?.h5600?.activityLogPending)
    }

    @Test
    fun readsActivityTimesAndHeartRateFromCurrentStats() {
        // Values from the 2026-11-16 sync: walk 2932 s, bike 24 s, other 60 s, active 3016 s,
        // max 156, min 47, resting 62 bpm.
        val body = ByteArray(94)
        body[15] = 0x62

        fun putHms(
            offset: Int,
            hours: Int,
            minutes: Int,
            seconds: Int,
        ) {
            body[offset] = hours.toByte()
            body[offset + 1] = minutes.toByte()
            body[offset + 2] = seconds.toByte()
        }
        putHms(16, 0, 0, 0)
        putHms(19, 0, 48, 52)
        putHms(22, 0, 0, 24)
        putHms(28, 0, 1, 0)
        putHms(34, 0, 50, 16)
        body[88] = 0x9C.toByte()
        body[90] = 0x2F
        body[92] = 0x3E

        val data =
            H5600HealthDecoder.decode(
                notifications(header(steps = 0, energy = 0), frame(0x65, listOf(body))),
                mapOf(0x65 to 99),
                zone,
            )

        assertNotNull(data)
        assertEquals(2932, data!!.h5600?.activity?.walkSeconds)
        assertEquals(24, data.h5600?.activity?.cycleSeconds)
        assertEquals(60, data.h5600?.activity?.otherSeconds)
        assertEquals(3016, data.h5600?.activity?.activeSeconds)
        assertEquals(156, data.h5600?.heartRate?.maxBpm)
        assertEquals(47, data.h5600?.heartRate?.minBpm)
        assertEquals(62, data.h5600?.heartRate?.restingBpm)
        assertTrue(data.warnings.none { it.contains("differs") })
    }

    @Test
    fun eachHeartRateRecordCarriesItsReliability() {
        // Newest first: 100, 75, 50, 25, 0, then 254 (no reliability) and a value outside the steps.
        val records = listOf(100, 75, 50, 25, 0, 254, 33).map { byteArrayOf(80, it.toByte(), 0x00, 0x08) }
        val f = frame(0x52, records)
        val slots = H5600HealthDecoder.decode(notifications(header(0, 0), f), mapOf(0x52 to f.size), zone)!!.h5600!!.heartRateSlots
        assertEquals(listOf(null, null, 0, 25, 50, 75, 100), slots.map { it.reliability })
        assertEquals(List(7) { 80 }, slots.map { it.bpm })
    }

    /** A read at [utc] (year-2000, month, day, hour, minute) with [count] step slots of 10 and energy slots of 1 kcal. */
    private fun evenRead(
        utc: ByteArray,
        count: Int,
        zone: ZoneId,
    ) = H5600HealthDecoder.decode(
        notifications(
            header(steps = 0, energy = 0, utc = utc),
            frame(0x50, List(count) { record(10) }),
            frame(0x51, List(count) { record(128, 0) }),
        ),
        mapOf(0x50 to count * 4 + 5, 0x51 to count * 4 + 5),
        zone,
    )!!

    /** Last read 21:40, next 07:10 (a night without reads, Amsterdam): the read's 114 slots reach back to 21:45 the day before. */
    @Test
    fun theFirstReadAfterMidnightKeepsYesterdaysLateSlotsAsTheirOwnHours() {
        val ams = ZoneId.of("Europe/Amsterdam")
        // 2026-12-09 06:10 UTC is 07:10 CET.
        val data = evenRead(byteArrayOf(26, 12, 9, 6, 10), 114, ams)
        assertEquals(LocalDateTime.of(2026, 12, 9, 7, 10), data.timestamp)
        assertEquals(870, data.hourlyByHour.filterNotNull().sum())
        val earlier = data.h5600!!.earlierHours
        val day = java.time.LocalDate.of(2026, 12, 8)
        assertEquals(listOf(day to 21, day to 22, day to 23), earlier.map { it.date to it.hour })
        assertEquals(listOf(30, 120, 120), earlier.map { it.steps })
        assertEquals(listOf(3, 12, 12), earlier.map { it.kcal })
    }

    /** A read just after midnight: the slots before 00:00 go to the day before's hour 23, not today's. */
    @Test
    fun aReadAtTenPastMidnightSplitsItsSlotsOverTwoDays() {
        val ams = ZoneId.of("Europe/Amsterdam")
        // 2026-12-08 23:10 UTC is 00:10 CET on 12-09: slots at 00:10, 00:05, 00:00 today, 23:55, 23:50, 23:45 the day before.
        val data = evenRead(byteArrayOf(26, 12, 8, 23, 10), 6, ams)
        assertEquals(30, data.hourlyByHour[0])
        assertNull(data.hourlyByHour[23])
        val e = data.h5600!!.earlierHours.single()
        assertEquals(java.time.LocalDate.of(2026, 12, 8), e.date)
        assertEquals(23, e.hour)
        assertEquals(30, e.steps)
        assertEquals(3, e.kcal)
    }

    /** The night of the autumn change (25 October 2026, Amsterdam): the repeated hour 02 has 24 slots. */
    @Test
    fun anOvernightGapOverTheAutumnChange() {
        val ams = ZoneId.of("Europe/Amsterdam")
        // 2026-10-25 06:10 UTC is 07:10 CET; 126 slots reach back to 19:45 UTC on 10-24, 21:45 CEST.
        val data = evenRead(byteArrayOf(26, 10, 25, 6, 10), 126, ams)
        assertEquals(240, data.hourlyByHour[2])
        val earlier = data.h5600!!.earlierHours
        assertEquals(listOf(21, 22, 23), earlier.map { it.hour })
        assertEquals(listOf(30, 120, 120), earlier.map { it.steps })
        assertEquals(1260, data.hourlyByHour.filterNotNull().sum() + earlier.sumOf { it.steps!! })
    }

    /** The night of the spring change (28 March 2027, Amsterdam): no hour 02, every slot kept on its own day. */
    @Test
    fun anOvernightGapOverTheSpringChange() {
        val ams = ZoneId.of("Europe/Amsterdam")
        // 2027-03-28 05:10 UTC is 07:10 CEST; 114 slots reach back to 19:45 UTC on 03-27, 20:45 CET.
        val data = evenRead(byteArrayOf(27, 3, 28, 5, 10), 114, ams)
        assertNull(data.hourlyByHour[2])
        val earlier = data.h5600!!.earlierHours
        assertEquals(listOf(20, 21, 22, 23), earlier.map { it.hour })
        assertEquals(listOf(30, 120, 120, 120), earlier.map { it.steps })
        assertEquals(1140, data.hourlyByHour.filterNotNull().sum() + earlier.sumOf { it.steps!! })
    }

    @Test
    fun theAnnouncedLineNamesTheSectionsInOrderAndThoseNotConfirmed() {
        assertEquals(
            "LifeLog announced: 00/20 50/64; not confirmed: 50; stalled",
            H5600HealthDecoder.announcedLine(linkedMapOf(0 to 20, 0x50 to 64), setOf(0), "stalled"),
        )
        assertEquals(
            "LifeLog announced: 00/20 5A/12; done",
            H5600HealthDecoder.announcedLine(linkedMapOf(0 to 20, 0x5A to 12), setOf(0, 0x5A), "done"),
        )
        assertEquals("LifeLog announced: none; not ready", H5600HealthDecoder.announcedLine(emptyMap(), emptySet(), "not ready"))
    }
}
