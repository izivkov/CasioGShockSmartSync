package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.model.SleepData
import org.avmedia.gshockapi.model.SleepNight
import org.avmedia.gshockapi.model.SleepStage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Decodes the sleep sections of a DW-H5600 LifeLog: 0x53 (stage timeline, 2016 bytes per night) and
 * 0x5A (nightly record, 55 bytes per day). Pure: bytes in, values out. A value the watch marks "no data"
 * (all ones, or all ones minus one) comes out as null.
 *
 * Time zone: the watch keeps these times in UTC, like the LifeLog header and the 0x72 records (a BCD time followed
 * by the record's zone bytes). Every time is turned into the wall clock of the zone given to [decode].
 * The 0x5A start and end (hours and minutes at offsets 48 to 51) are UTC on the record's date; an end before the start
 * is on the next day. The night's date is the local date of its end. The zone byte (offset 3, quarter hours) held the
 * phone's offset; whether it holds daylight saving time is not known, so the zone given is used.
 *
 * Night recovery in the 0x5A record (little-endian): 5 status 1..6, 6 level within it 0..100, 7 nervous system feedback
 * 1..5, 8 float nervous system charge, 12/13 heart rate and its usual value, 14/16 u16 beat interval and its usual value
 * (ms), 18/20 u16 heart rate variability and its usual value (ms), 22/26 float breathing rate and its usual value,
 * 30 sleep score, 31 sleep feedback 1..5, 52/53/54 signed tip codes for sleep, exercise and energy.
 *
 * Stage timeline: 0x53 record i belongs to 0x5A record i, and its seconds count from that record's start (verified
 * against field logs). The BCD time at the head of a 0x53 record is only a validity mark: it can lie hours away from
 * the night, so no time is taken from it. A timeline without a night start to anchor it is left out.
 */
object H5600SleepDecoder {
    const val STAGE_RECORD_BYTES = 2016
    const val NIGHT_RECORD_BYTES = 55
    private const val STAGE_START = 8
    private const val STAGE_PAIRS = 250
    private const val UNUSED_TIME = 0xFFFFFFFEL
    private const val MAX_STAGE_SECONDS = 48L * 3600

    private const val STAGE_AWAKE = -2
    private const val STAGE_REM = -3
    private const val STAGE_LIGHT = -5
    private const val STAGE_DEEP = -6

    /** [zone]: the zone whose wall clock the times are given in; UTC leaves them as the watch keeps them. */
    fun decode(
        stageBody: ByteArray?,
        nightBody: ByteArray?,
        zone: ZoneId = ZoneOffset.UTC,
    ): SleepData {
        val read = records(nightBody, NIGHT_RECORD_BYTES).map { night(it, zone) }
        val nights = read.mapNotNull { it?.first }.sortedBy { it.date }
        val timelines = records(stageBody, STAGE_RECORD_BYTES).mapIndexedNotNull { i, r ->
            read.getOrNull(i)?.second?.let { start -> timeline(r, start, zone) }
        }
        val newest = timelines.maxByOrNull { it.first }
        return SleepData(
            night = nights.lastOrNull { !it.isEmpty },
            nights = nights,
            stages = newest?.second.orEmpty(),
            stagesStart = newest?.first,
        )
    }

    private fun records(
        body: ByteArray?,
        size: Int,
    ): List<ByteArray> = if (body == null) emptyList() else (0 until body.size / size).map { body.copyOfRange(it * size, (it + 1) * size) }

    /** A UTC wall time as the wall time of [zone]. */
    internal fun local(
        utc: LocalDateTime,
        zone: ZoneId,
    ): LocalDateTime = utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDateTime()

    /** The stages of one 0x53 record, timed from [start] (UTC, its night's 0x5A start). */
    private fun timeline(
        record: ByteArray,
        start: LocalDateTime,
        zone: ZoneId,
    ): Pair<LocalDateTime, List<SleepStage>>? {
        Bcd.dateTime(record, 0, withSeconds = true) ?: return null
        val buffer = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN)
        val stages = mutableListOf<SleepStage>()
        for (pair in 0 until STAGE_PAIRS) {
            val at = STAGE_START + pair * 8
            val seconds = buffer.getInt(at).toLong() and 0xFFFFFFFFL
            if (seconds == UNUSED_TIME) break
            val name =
                when (buffer.getInt(at + 4)) {
                    STAGE_AWAKE -> "awake"
                    STAGE_REM -> "rem"
                    STAGE_LIGHT -> "light"
                    STAGE_DEEP -> "deep"
                    else -> null
                }
            if (name == null || seconds > MAX_STAGE_SECONDS) continue
            stages += SleepStage(local(start.plusSeconds(seconds), zone), name)
        }
        return if (stages.isEmpty()) null else local(start, zone) to stages.sortedBy { it.time }
    }

    /** One 0x5A record and its start in UTC (null when it has none). */
    private fun night(
        record: ByteArray,
        zone: ZoneId,
    ): Pair<SleepNight, LocalDateTime?>? {
        val recordDate = Bcd.date(record, 0) ?: return null
        val buffer = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN)
        fun u8(at: Int) = Bcd.validU8(record[at])
        fun u16(at: Int) = (buffer.getShort(at).toInt() and 0xFFFF).takeIf { it < 0xFE00 } // FE FE or FF FF: no data
        fun float(at: Int) = buffer.getFloat(at).takeIf { it.isFinite() && it > 0f && it < MAX_BREATHING }
        fun feedback(at: Int) = u8(at)?.takeIf { it in 1..5 }
        // A signed byte; 0x7E and -2 mark "no tip".
        fun tip(at: Int) = record[at].toInt().takeIf { it > 0 && it != NO_TIP }
        fun minutes(at: Int): Int? {
            val hours = u8(at) ?: return null
            val minutes = u8(at + 1) ?: return null
            return if (minutes < 60) hours * 60 + minutes else null
        }
        fun clock(at: Int): LocalDateTime? {
            val hour = u8(at) ?: return null
            val minute = u8(at + 1) ?: return null
            return if (hour < 24 && minute < 60) recordDate.atTime(hour, minute) else null
        }
        val fellAsleep = clock(48)
        var wokeUp = clock(50)
        if (fellAsleep != null && wokeUp != null && wokeUp.isBefore(fellAsleep)) wokeUp = wokeUp.plusDays(1)
        // Both are UTC: the day is settled first, then they are turned into the zone's wall clock.
        val date = wokeUp?.let { local(it, zone).toLocalDate() } ?: recordDate
        return SleepNight(
            date = date,
            zoneQuarterHours = record[3].toInt().takeIf { it != -1 && it != -2 },
            sleepScore = u8(30)?.takeIf { it in 1..100 },
            // 1 (very poor) to 6 (very good).
            rechargeStatus = u8(5)?.takeIf { it in 1..6 },
            rechargeLevel = u8(6)?.takeIf { it in 0..100 },
            fellAsleep = fellAsleep?.let { local(it, zone) },
            wokeUp = wokeUp?.let { local(it, zone) },
            totalSleepMinutes = minutes(34),
            deepMinutes = minutes(44),
            lightMinutes = minutes(46),
            remMinutes = minutes(42),
            awakeMinutes = u8(40),
            heartRateNight = u8(12)?.takeIf { it in 20..250 },
            heartRateBaseline = u8(13)?.takeIf { it in 20..250 },
            heartRateVariability = u16(18),
            breathingRate = float(22),
            breathingBaseline = float(26),
            ansFeedback = feedback(7),
            ansCharge = buffer.getFloat(8).takeIf { it.isFinite() && it >= MIN_ANS_CHARGE && it <= MAX_ANS_CHARGE },
            beatIntervalMs = u16(14),
            beatIntervalBaselineMs = u16(16),
            heartRateVariabilityBaseline = u16(20),
            sleepFeedback = feedback(31),
            tipSleep = tip(52),
            tipExercise = tip(53),
            tipVitality = tip(54),
        ) to fellAsleep
    }

    private const val MAX_BREATHING = 80f
    // The charge runs from about -10 to +10; below -20 (or not a number) is "no data".
    private const val MIN_ANS_CHARGE = -20f
    private const val MAX_ANS_CHARGE = 20f
    private const val NO_TIP = 0x7E
}

/** Binary-coded decimal bytes of the LifeLog and the "all ones" no-data marks. */
internal object Bcd {
    /** One BCD byte as 0..99, or null for a no-data mark or a byte with a digit above 9. */
    fun byte(value: Byte): Int? {
        val v = value.toInt() and 0xFF
        val high = v shr 4
        val low = v and 0x0F
        return if (high > 9 || low > 9) null else high * 10 + low
    }

    /** A plain byte, or null when it is the no-data mark (0xFF, or 0xFE). */
    fun validU8(value: Byte): Int? = (value.toInt() and 0xFF).takeIf { it < 0xFE }

    fun date(
        bytes: ByteArray,
        at: Int,
    ): LocalDate? {
        val year = byte(bytes[at]) ?: return null
        val month = byte(bytes[at + 1]) ?: return null
        val day = byte(bytes[at + 2]) ?: return null
        return runCatching { LocalDate.of(2000 + year, month, day) }.getOrNull()
    }

    /** Year, month, day, hour, minute (and second when [withSeconds]) as BCD bytes. */
    fun dateTime(
        bytes: ByteArray,
        at: Int,
        withSeconds: Boolean = false,
    ): LocalDateTime? {
        val date = date(bytes, at) ?: return null
        val hour = byte(bytes[at + 3]) ?: return null
        val minute = byte(bytes[at + 4]) ?: return null
        val second = if (withSeconds) byte(bytes[at + 5]) ?: return null else 0
        return runCatching { date.atTime(hour, minute, second) }.getOrNull()
    }
}
