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
        // Energy slots are kcal x 128, each cut to whole kcal: 100, 200 and 300 are 0, 1 and 2.
        assertEquals(3, data.h5600?.hourlyKcal?.get(18))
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
        fun flags(condition: ByteArray) =
            H5600HealthDecoder.decode(notifications(head), emptyMap(), zone, watchCondition = condition)
                ?.h5600.let { it?.lifeLogPending to it?.activityLogPending }
        fun flags(b7: Int, b8: Int, b9: Int) = flags(byteArrayOf(0x28, 0x06, 0x1A, 0, 0, 0xFA.toByte(), 0, b7.toByte(), b8.toByte(), b9.toByte()))

        // b7 1 or 2: workouts wait; b9 bit 0: LifeLog waits; b8 (time, home, do not change) is neither.
        assertEquals(true to true, flags(1, 0, 1))
        assertEquals(false to true, flags(2, 0, 0))
        assertEquals(false to false, flags(0, 4, 0))
        assertEquals(false to false, flags(3, 7, 2))
        assertEquals(true to false, flags(0, 0, 3))
        assertEquals(null to null, flags(byteArrayOf(0x28, 6)))
    }

    @Test
    fun readsActivityTimesAndHeartRateFromCurrentStats() {
        // Values from the 2026-11-16 sync: walk 2932 s, bike 24 s, other 60 s, active 3016 s,
        // max 156, min 47, resting 62 bpm.
        val body = ByteArray(94)
        body[15] = 0x62
        fun putHms(offset: Int, hours: Int, minutes: Int, seconds: Int) {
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

        val data = H5600HealthDecoder.decode(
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

    private fun bcd(value: Int): Byte = (((value / 10) shl 4) or (value % 10)).toByte()

    /** A made-up 0x5A record for 2025-02-03: score 54, fell asleep 04:04 UTC, woke up 09:59 UTC. */
    private fun nightRecord(): ByteArray =
        ByteArray(55) { 0xFE.toByte() }.also { r ->
            r[0] = bcd(25); r[1] = bcd(2); r[2] = bcd(3)
            r[30] = 54; r[48] = 4; r[49] = 4; r[50] = 9; r[51] = 59
        }

    /** A made-up 0x53 record starting 2025-02-03 03:41:00 UTC: awake, then light 23 minutes later, deep at 04:34. */
    private fun stageRecord(): ByteArray =
        ByteArray(2016).also { r ->
            val b = java.nio.ByteBuffer.wrap(r).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            r[0] = bcd(25); r[1] = bcd(2); r[2] = bcd(3); r[3] = bcd(3); r[4] = bcd(41); r[5] = bcd(0)
            val pairs = listOf(0 to -2, 1380 to -5, 3180 to -6)
            for (i in 0 until 250) {
                val at = 8 + i * 8
                if (i < pairs.size) { b.putInt(at, pairs[i].first); b.putInt(at + 4, pairs[i].second) } else { b.putInt(at, -2); b.putInt(at + 4, 0x7FFFFFFE) }
            }
        }

    @Test
    fun framesAreFoundInTheOrderTheyWereAnnouncedNotOnlyInTheExpectedOrder() {
        // The nightly record announced (and sent) before the stage timeline, and a section the decoder does not know
        // between them: each is still found, and the unknown one is not read as part of the night.
        val night = frame(0x5A, listOf(nightRecord()))
        val unknown = frame(0x73, listOf(ByteArray(12) { 0x11 }))
        val stages = frame(0x53, listOf(stageRecord()))
        val announced = linkedMapOf(0x5A to night.size, 0x73 to unknown.size, 0x53 to stages.size)
        val data = H5600HealthDecoder.decode(notifications(header(100, 10), night, unknown, stages), announced, zone)!!
        val sleep = data.h5600!!.sleep!!
        assertEquals(54, sleep.night?.sleepScore)
        assertEquals(1, sleep.nights.size)
        // The watch's UTC times come out in the read's zone (UTC-5 in February).
        assertEquals(LocalDateTime.of(2025, 2, 2, 23, 4), sleep.night?.fellAsleep)
        assertEquals(LocalDateTime.of(2025, 2, 3, 4, 59), sleep.night?.wokeUp)
        // The stages count from the night's start, not from the stage record's own time (22:41).
        assertEquals(LocalDateTime.of(2025, 2, 2, 23, 4), sleep.stagesStart)
        assertEquals(
            listOf("awake" to LocalDateTime.of(2025, 2, 2, 23, 4), "light" to LocalDateTime.of(2025, 2, 2, 23, 27), "deep" to LocalDateTime.of(2025, 2, 2, 23, 57)),
            sleep.stages.map { it.stage to it.time },
        )
    }
    @Test
    fun sectionsLineNamesTheSectionsTheConditionBytesAndTheNights() {
        val night = frame(0x5A, listOf(nightRecord()))
        val stages = frame(0x53, listOf(stageRecord()))
        val steps = frame(0x50, listOf(record(10)))
        val announced = linkedMapOf(0x5A to night.size, 0x53 to stages.size, 0x50 to steps.size)
        val data = H5600HealthDecoder.decode(notifications(header(100, 10), night, stages, steps), announced, zone)!!
        val tags = H5600HealthDecoder.sectionTags(data.raw!!, announced)
        assertEquals(listOf(0x50, 0x53, 0x5A), tags)
        val condition = ByteArray(10).also { it[8] = 0x04 }
        assertEquals(
            "LifeLog sections: 50 53 5A; 0x28 b7=00 b8=04 b9=00; nights 2025-02-03",
            H5600HealthDecoder.sectionsLine(tags, condition, data.h5600!!.sleep!!.nights.map { it.date }),
        )
    }

    @Test
    fun sectionsLineWithoutAConditionAnswerOrSections() {
        assertEquals("LifeLog sections: none; 0x28 b7=-- b8=-- b9=--", H5600HealthDecoder.sectionsLine(emptyList(), null))
        assertEquals("LifeLog sections: 65 72; 0x28 b7=00 b8=01 b9=--", H5600HealthDecoder.sectionsLine(listOf(0x72, 0x65).sorted(), byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1)))
    }

    /** The header's steps are a u32 at 14: a day above 65535 steps keeps its count. */
    @Test
    fun headerStepsAboveSixtyFiveThousandAreReadAsU32() {
        val steps = 70_123 // 0x000111EB: low half 0x11EB, high half 0x0001
        val head = header(steps = steps and 0xFFFF, energy = 900, stepsTail = le16(steps shr 16))
        val data = H5600HealthDecoder.decode(notifications(head), emptyMap(), zone)
        assertNotNull(data)
        assertEquals(70_123, data!!.currentDaySteps)
        assertTrue(data.warnings.none { it.contains("not reported") })
    }
}
