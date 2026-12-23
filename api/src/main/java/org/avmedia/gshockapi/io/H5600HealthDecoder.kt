package org.avmedia.gshockapi.io

import android.os.Build
import androidx.annotation.RequiresApi
import org.avmedia.gshockapi.model.ActivityPeriod
import org.avmedia.gshockapi.model.ActivitySeconds
import org.avmedia.gshockapi.model.ClosedDay
import org.avmedia.gshockapi.model.DailySummary
import org.avmedia.gshockapi.model.DatedHour
import org.avmedia.gshockapi.model.H5600HealthData
import org.avmedia.gshockapi.model.HeartRateSamples
import org.avmedia.gshockapi.model.HeartRateSummary
import org.avmedia.gshockapi.model.StepCounterData
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Decodes one complete DW-H5600 LifeLog transfer into the shared [StepCounterData] model.
 *
 * Pure functional core: no BLE, no I/O. The transfer driver collects the CONVOY notifications
 * and the DRSP index announcements, then calls [decode].
 *
 * Stream layout, from the transfer captures:
 * - Every bulk notification starts with 0x05. The watch sends each block (the header, then one block
 *   per announced frame, in announcement order) as chunks of 512 data bytes, each followed by a
 *   2-byte checksum (CRC-16/KERMIT over the chunk as received, low byte first; see [checksumFailure], a mismatch is a
 *   warning). A chunk spans several notifications, so a checksum is not at the end of a
 *   notification. Prefix and checksums are removed (see [lifeLogStream]), then every byte is
 *   XOR'd with 0xFF.
 * - The stream begins with a 20-byte header: magic `00 0F 00 00 00`, then the UTC time
 *   (year-2000, month, day, hour, minute), the payload length, the day's steps (u16 at 14,
 *   valid only when bytes 16-17 are zero) and the energy of the day so far (u16 at 18, kcal).
 * - Frames follow. Each frame is a type byte, a 4-byte LE length and a body. A frame is found by
 *   searching for its exact header, which uses the length announced for it.
 * - 5-minute step and energy slots (frames 0x50 and 0x51) are 4-byte records: u16 value, u16 flag.
 *   The newest slot is first; slot i is 5*i minutes before the header time. A step slot holds steps, an energy slot
 *   kcal times 128. A value above [MAX_SLOT_VALUE] is a "no data" mark.
 * - Current stats (0x65) are tagged groups: 0x62 at body offset 15 holds seven h:m:s activity times (see
 *   [ActivitySeconds]), 0x5E at 87 the daily max, min and resting heart rate as u16 LE (offsets 88, 90 and 92).
 *   Heart-rate samples (0x52) are 4-byte records whose first byte is bpm.
 * - Closed days (0x63) are records of [CLOSED_DAY_BYTES] each, decoded by [closedDays].
 */
@RequiresApi(Build.VERSION_CODES.O)
object H5600HealthDecoder {
    private const val BULK_PREFIX: Byte = 0x05
    private const val CHECKSUM_BYTES = 2
    private const val CHUNK_BYTES = 512
    private const val HEADER_SIZE = 20
    private const val FRAME_HEADER_SIZE = 5
    private const val RECORD_SIZE = 4
    private const val SLOT_MINUTES = 5L
    const val HR_SLOT_MINUTES = 2L

    /** The reliability values a heart rate record can carry (byte 1); anything else, 254 among them, is none. */
    val HR_RELIABILITY_STEPS = setOf(0, 25, 50, 75, 100)

    /**
     * Whole kcal per hour from the hours' summed slot values (kcal x 128; null: no slot). The fractions are kept across
     * hours: each hour is the rounded running total at its end minus the one at its start, so the hours add up to the
     * slots' total rounded once. Cutting every slot to whole kcal read about 5 % low against the watch's daily total.
     */
    internal fun kcalOfHours(raw: Array<Long?>): Array<Int?> {
        var sum = 0L
        var shown = 0L
        return Array(raw.size) { h ->
            raw[h]?.let { r ->
                sum += r
                val end = (sum + ENERGY_SCALE / 2) / ENERGY_SCALE
                (end - shown).toInt().also { shown = end }
            }
        }
    }

    /** The largest valid 5-minute slot value (steps, or kcal x 128); above it the watch marks "no data". */
    private const val MAX_SLOT_VALUE = 65_500
    private const val ENERGY_SCALE = 128
    private const val MAX_DAY_STEPS = 100_000
    private const val MIN_BPM = 30
    private const val MAX_BPM = 220
    private const val HEART_RATE_OFFSET_MAX = 88
    private const val HEART_RATE_OFFSET_MIN = 90
    private const val HEART_RATE_OFFSET_RESTING = 92
    private const val MIN_SLOTS_FOR_FULL_DAY = 24
    private const val TAG_STEPS = 0x50
    private const val TAG_ENERGY = 0x51
    private const val TAG_HEART_RATE = 0x52
    private const val TAG_CURRENT_STATS = 0x65
    private const val TAG_SLEEP_STAGES = 0x53
    private const val TAG_STAIRS = 0x57
    private const val TAG_BREATHING = 0x58
    private const val TAG_SPO2 = 0x59
    private const val TAG_NIGHT = 0x5A
    private const val TAG_CARDIO = 0x5B
    private const val TAG_CLOSED_DAYS = 0x63

    // Activity times in group 0x62 of the current-stats frame: each is hour, minute, second bytes, in the order
    // running, walking, cycling (as the watch classifies them), sitting, other, an unnamed value, total active time.
    private const val ACTIVITY_GROUP_OFFSET = 15
    private const val ACTIVITY_VALUES = 7

    /** One closed-day record of section 0x63. */
    const val CLOSED_DAY_BYTES = 109

    // Group tags and offsets inside a closed-day record: date (BCD) and zone, then the groups 0x5D (u32 energy, kcal
    // x 128), 0x5C (u32 steps, u32 step goal, u16 goal percent), 0x60, 0x62 (activity times, one pad byte after),
    // 0x61, 0x5E (heart rate) and 0x64.
    private const val CLOSED_ENERGY_TAG = 0x5D
    private const val CLOSED_ENERGY_AT = 4
    private const val CLOSED_STEPS_TAG = 0x5C
    private const val CLOSED_STEPS_AT = 9
    private const val CLOSED_ACTIVITY_AT = 25
    private const val CLOSED_HEART_RATE_TAG = 0x5E
    private const val CLOSED_HEART_RATE_AT = 99
    private const val WATCH_CONDITION_LIFELOG_BYTE = 9
    private val HEADER_MAGIC = byteArrayOf(0x00, 0x0F, 0x00, 0x00, 0x00)
    private val FRAME_ORDER = intArrayOf(0x65, 0x50, 0x51, 0x52, 0x53, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x5B, 0x5C, 0x63, 0x72)

    /**
     * Decodes a transfer.
     *
     * @param notifications CONVOY notifications received during the transfer, as received.
     * @param announcedLengths frame type to announced body length, from the DRSP announcements.
     * @param zone the watch's local time zone; slot and hour labels use it.
     * @param stepGoal the watch's step target, if already read from the setup replies.
     * @param watchCondition the last watch-condition (0x28) status message, if available.
     * @return the decoded data, or null when the stream does not start with a LifeLog header.
     */
    fun decode(
        notifications: List<ByteArray>,
        announcedLengths: Map<Int, Int>,
        zone: ZoneId,
        stepGoal: Int? = null,
        watchCondition: ByteArray? = null,
    ): StepCounterData? {
        val stream = lifeLogStream(notifications, announcedLengths)
        if (stream.size < HEADER_SIZE || !stream.copyOfRange(0, HEADER_MAGIC.size).contentEquals(HEADER_MAGIC)) {
            return null
        }

        val buffer = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN)
        val utcTime =
            OffsetDateTime.of(
                LocalDateTime.of(
                    2000 + unsigned(stream, 5),
                    unsigned(stream, 6),
                    unsigned(stream, 7),
                    unsigned(stream, 8),
                    unsigned(stream, 9),
                ),
                ZoneOffset.UTC,
            )
        val localTime = utcTime.atZoneSameInstant(zone).toLocalDateTime()

        val steps = buffer.getShort(14).toInt() and 0xFFFF
        val stepsReadable = stream[16] == 0.toByte() && stream[17] == 0.toByte() && steps <= MAX_DAY_STEPS
        val energyRaw = buffer.getShort(18).toInt() and 0xFFFF

        val spans = locateFrames(stream, announcedLengths)
        val warnings = mutableListOf("header step total is not verified against the app on every day")
        if (!stepsReadable) warnings += "header step total not reported: header layout not recognised"
        checksumFailure(notifications, announcedLengths)?.let { warnings += it }

        val stepRecords = frameRecords(stream, spans, TAG_STEPS)
        val energyRecords = frameRecords(stream, spans, TAG_ENERGY)
        val hourly = arrayOfNulls<Int>(HOURS)
        val intervals = mutableListOf<ActivityPeriod>()

        fun slotTime(index: Int): LocalDateTime = utcTime.minusMinutes(SLOT_MINUTES * index).atZoneSameInstant(zone).toLocalDateTime()

        // Only the slots of the read's own day go into its hours: yesterday's 23:00 slot is not today's hour 23. The
        // slots of earlier days (the first read after midnight) go into [H5600HealthData.earlierHours] by their date.
        val earlierSteps = sortedMapOf<LocalDate, Array<Int?>>()
        val earlierRaw = sortedMapOf<LocalDate, Array<Long?>>()
        // Steps and energy are separate sections: a read that brought only one of them still has its slots.
        addStepSlots(stepRecords, ::slotTime, localTime.toLocalDate(), hourly, earlierSteps, intervals)
        val hourlyRaw = arrayOfNulls<Long>(HOURS)
        addEnergySlots(energyRecords, ::slotTime, localTime.toLocalDate(), hourlyRaw, earlierRaw)
        val hourlyKcal = kcalOfHours(hourlyRaw)
        val earlierKcal = earlierRaw.mapValues { (_, raw) -> kcalOfHours(raw) }
        val earlierHours =
            (earlierSteps.keys + earlierRaw.keys).toSortedSet().flatMap { date ->
                (0 until HOURS).mapNotNull { h ->
                    val steps = earlierSteps[date]?.get(h)
                    val kcal = earlierKcal[date]?.get(h)
                    if (steps == null && kcal == null) null else DatedHour(date, h, steps = steps, kcal = kcal)
                }
            }
        if (stepRecords.size < MIN_SLOTS_FOR_FULL_DAY) warnings += "only recent slots were transferred; hourly values are partial"

        val currentStats = frameBody(stream, spans, TAG_CURRENT_STATS)
        val heartRate =
            currentStats?.let {
                HeartRateSummary(
                    maxBpm = validBpm(it, HEART_RATE_OFFSET_MAX),
                    minBpm = validBpm(it, HEART_RATE_OFFSET_MIN),
                    restingBpm = validBpm(it, HEART_RATE_OFFSET_RESTING),
                )
            }

        val activity = currentStats?.let { activityOf(it, ACTIVITY_GROUP_OFFSET) }
        if (activity != null && !activity.partsMatchTotal) {
            warnings += "watch active time (${activity.activeSeconds} s) differs from its running, walking, cycling, " +
                "sitting and other parts"
        }
        val closed = closedDays(frameBody(stream, spans, TAG_CLOSED_DAYS))

        val watchFlags = watchCondition?.takeIf { it.size > WATCH_CONDITION_LIFELOG_BYTE }

        val health =
            H5600HealthData(
                energyKcal = energyRaw,
                heartRate = heartRate,
                activity = activity,
                recentHeartRate = recentHeartRate(stream, spans),
                sleep =
                    H5600SleepDecoder.decode(
                        frameBody(stream, spans, TAG_SLEEP_STAGES),
                        frameBody(stream, spans, TAG_NIGHT),
                        zone,
                    ),
                body =
                    H5600BodyDecoder.decode(
                        spo2 = frameBody(stream, spans, TAG_SPO2),
                        breathing = frameBody(stream, spans, TAG_BREATHING),
                        cardio = frameBody(stream, spans, TAG_CARDIO),
                        stairs = frameBody(stream, spans, TAG_STAIRS),
                    ).copy(cardioNow = H5600CurrentValues.cardio(currentStats, localTime.toLocalDate())),
                heartRateSlots = heartRateSlots(stream, spans, utcTime, zone),
                dailySummary =
                    closed.lastOrNull()?.let { d ->
                        d.steps?.let { DailySummary(it.toLong(), (d.energyKcal ?: 0).toLong(), null) }
                    },
                closedDays = closed,
                hourlyKcal = hourlyKcal.toList(),
                earlierHours = earlierHours,
                stepGoal = stepGoal,
                lifeLogPending = watchFlags?.let { it[WATCH_CONDITION_LIFELOG_BYTE].toInt() != 0 },
                // Waiting workouts are frame byte 7 (1 or 2), see [WorkoutReadTrigger]; byte 8 is set while a workout runs.
                activityLogPending = watchFlags?.let { WorkoutReadTrigger.waiting(WorkoutReadTrigger.flagOf(it)) },
            )

        return StepCounterData(
            timestamp = localTime,
            dayOfWeek = localTime.dayOfWeek.value,
            month = localTime.monthValue,
            dayOfMonth = localTime.dayOfMonth,
            hourlySteps = hourly.toList(),
            dailyHistory = emptyList(),
            currentDaySteps = if (stepsReadable) steps else null,
            hourlyByHour = hourly.toList(),
            hourlyIntervals = intervals,
            raw = stream,
            warnings = warnings,
            h5600 = health,
        )
    }

    /**
     * Concatenates the bulk payloads, drops their prefix and the chunk checksums, and XORs with 0xFF.
     *
     * Block lengths come from [announcedLengths], which must keep the order of the announcements
     * (a [LinkedHashMap], as the transfer collects them): the header is [HEADER_SIZE] bytes unless
     * announced under index 0, then one block per other entry. Whatever follows the announced blocks
     * (a transfer that stopped early) is read as one more block of unknown length.
     */
    fun lifeLogStream(
        notifications: List<ByteArray>,
        announcedLengths: Map<Int, Int>,
    ): ByteArray {
        val raw = bulkPayload(notifications)
        val out = java.io.ByteArrayOutputStream()
        for (chunk in chunks(raw.size, announcedLengths)) out.write(raw, chunk.first, chunk.last - chunk.first + 1)
        return out.toByteArray().map { (it.toInt() xor 0xFF).toByte() }.toByteArray()
    }

    /**
     * Why the chunks of a LifeLog transfer cannot be trusted, or null when every chunk's checksum matches. The checksum is
     * CRC-16/KERMIT, low byte first, over the chunk's bytes as received (before the inversion), as in the workout
     * transfer. Chunks are counted from 1 in arrival order (chunk 1 is the header). Only the chunks of the header and the
     * announced blocks are checked: not a chunk whose checksum bytes did not arrive (a cut stream), nor bytes beyond the
     * announced blocks.
     */
    fun checksumFailure(
        notifications: List<ByteArray>,
        announcedLengths: Map<Int, Int>,
    ): String? {
        val raw = bulkPayload(notifications)
        chunks(raw.size, announcedLengths, beyondAnnounced = false).forEachIndexed { index, chunk ->
            val at = chunk.last + 1
            if (at + CHECKSUM_BYTES > raw.size) return null
            val stored = (raw[at].toInt() and 0xFF) or ((raw[at + 1].toInt() and 0xFF) shl 8)
            if (WorkoutCodec.crc16Kermit(raw, chunk.first, at) != stored) {
                return "LifeLog chunk ${index + 1} checksum mismatch"
            }
        }
        return null
    }

    /**
     * One line per attempt: the sections the watch announced, in its order with their lengths, those it did not confirm,
     * and how the attempt ended: "LifeLog announced: 00/20 50/64; not confirmed: 50; stalled". Pure.
     */
    fun announcedLine(
        announced: Map<Int, Int>,
        confirmed: Set<Int>,
        ending: String,
    ): String {
        val list = announced.entries.joinToString(" ") { (tag, length) -> "%02X/%d".format(tag, length) }.ifEmpty { "none" }
        val open = announced.keys.filter { it !in confirmed }
        val openPart = if (open.isEmpty()) "" else "; not confirmed: " + open.joinToString(" ") { "%02X".format(it) }
        return "LifeLog announced: $list$openPart; $ending"
    }

    /** The bulk notifications' payloads (prefix dropped), in arrival order. */
    private fun bulkPayload(notifications: List<ByteArray>): ByteArray {
        val payload = java.io.ByteArrayOutputStream()
        for (notification in notifications) {
            if (notification.size > 1 && notification[0] == BULK_PREFIX) {
                payload.write(notification, 1, notification.size - 1)
            }
        }
        return payload.toByteArray()
    }

    /**
     * The data bytes of each chunk in a payload of [size] bytes (each chunk is followed by its 2 checksum bytes), as
     * [lifeLogStream] reads the blocks. Empty chunks are left out; [beyondAnnounced] false: also the bytes after the
     * announced blocks.
     */
    private fun chunks(
        size: Int,
        announcedLengths: Map<Int, Int>,
        beyondAnnounced: Boolean = true,
    ): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var pos = 0
        val blockLengths = listOf(announcedLengths[0] ?: HEADER_SIZE) + announcedLengths.filterKeys { it != 0 }.values
        for (length in blockLengths) {
            var remaining = length
            while (remaining > 0 && pos < size) {
                val take = minOf(CHUNK_BYTES, remaining, size - pos)
                out += pos until pos + take
                pos += take + CHECKSUM_BYTES
                remaining -= take
            }
        }
        while (beyondAnnounced && pos < size) {
            val left = size - pos
            val take = if (left > CHUNK_BYTES + CHECKSUM_BYTES) CHUNK_BYTES else maxOf(0, left - CHECKSUM_BYTES)
            if (take > 0) out += pos until pos + take
            pos += take + CHECKSUM_BYTES
        }
        return out
    }

    private fun locateFrames(
        stream: ByteArray,
        announcedLengths: Map<Int, Int>,
    ): Map<Int, IntRange> {
        val starts = linkedMapOf<Int, Int>()
        var searchFrom = HEADER_SIZE
        for (tag in FRAME_ORDER) {
            val length = announcedLengths[tag] ?: continue
            val needle =
                ByteBuffer.allocate(FRAME_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                    .put(tag.toByte()).putInt(length).array()
            val start = indexOf(stream, needle, searchFrom)
            if (start >= 0) {
                starts[tag] = start
                searchFrom = start + FRAME_HEADER_SIZE
            }
        }
        val ordered = starts.entries.sortedBy { it.value }
        return ordered.mapIndexed { i, (tag, start) ->
            val end = if (i + 1 < ordered.size) ordered[i + 1].value else stream.size
            tag to (start until end)
        }.toMap()
    }

    private fun frameBody(
        stream: ByteArray,
        spans: Map<Int, IntRange>,
        tag: Int,
    ): ByteArray? {
        val span = spans[tag] ?: return null
        val from = span.first + FRAME_HEADER_SIZE
        val to = span.last + 1
        return if (from <= to) stream.copyOfRange(from, to) else null
    }

    private fun frameRecords(
        stream: ByteArray,
        spans: Map<Int, IntRange>,
        tag: Int,
    ): List<Pair<Int, Int>> {
        val body = frameBody(stream, spans, tag) ?: return emptyList()
        return (0 until body.size - RECORD_SIZE + 1 step RECORD_SIZE).map { offset ->
            val buffer = ByteBuffer.wrap(body, offset, RECORD_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            (buffer.getShort().toInt() and 0xFFFF) to (buffer.getShort().toInt() and 0xFFFF)
        }
    }

    /** Adds the step slots to [hourly] (the read's own [readDay]) or to [earlier] by date, and each slot to [intervals]. */
    private fun addStepSlots(
        records: List<Pair<Int, Int>>,
        slotTime: (Int) -> LocalDateTime,
        readDay: LocalDate,
        hourly: Array<Int?>,
        earlier: MutableMap<LocalDate, Array<Int?>>,
        intervals: MutableList<ActivityPeriod>,
    ) {
        records.forEachIndexed { index, (slotSteps, _) ->
            if (slotSteps > MAX_SLOT_VALUE) return@forEachIndexed
            val t = slotTime(index)
            val hours = if (t.toLocalDate() == readDay) hourly else earlier.getOrPut(t.toLocalDate()) { arrayOfNulls(HOURS) }
            hours[t.hour] = (hours[t.hour] ?: 0) + slotSteps
            intervals += ActivityPeriod(index = index, steps = slotSteps, intensity = IntArray(0))
        }
    }

    /** Adds the raw energy slots to [hourlyRaw] (the read's own [readDay]) or to [earlier] by date. */
    private fun addEnergySlots(
        records: List<Pair<Int, Int>>,
        slotTime: (Int) -> LocalDateTime,
        readDay: LocalDate,
        hourlyRaw: Array<Long?>,
        earlier: MutableMap<LocalDate, Array<Long?>>,
    ) {
        records.forEachIndexed { index, (raw, _) ->
            if (raw > MAX_SLOT_VALUE) return@forEachIndexed
            val t = slotTime(index)
            val hours = if (t.toLocalDate() == readDay) hourlyRaw else earlier.getOrPut(t.toLocalDate()) { arrayOfNulls(HOURS) }
            hours[t.hour] = (hours[t.hour] ?: 0L) + raw
        }
    }

    private fun recentHeartRate(
        stream: ByteArray,
        spans: Map<Int, IntRange>,
    ): HeartRateSamples? {
        val body = frameBody(stream, spans, TAG_HEART_RATE) ?: return null
        val values =
            (0 until body.size step RECORD_SIZE)
                .map { body[it].toInt() and 0xFF }
                .filter { it in MIN_BPM..MAX_BPM }
        val min = values.minOrNull() ?: return null
        val max = values.maxOrNull() ?: return null
        return HeartRateSamples(
            count = values.size,
            minBpm = min,
            maxBpm = max,
            averageBpm = values.sum() / values.size,
        )
    }

    /**
     * Section 0x52 as one value per [HR_SLOT_MINUTES]: newest record first, record i starts i slots before the header time
     * rounded down to the slot. The 2 minutes are proven on real reads: each carried half
     * as many heart rate records as minutes of the one-minute section 0x56 of the same read. Oldest first, valid bpm only.
     */
    private fun heartRateSlots(
        stream: ByteArray,
        spans: Map<Int, IntRange>,
        utcTime: OffsetDateTime,
        zone: ZoneId,
    ): List<org.avmedia.gshockapi.model.HeartRateSlot> {
        val body = frameBody(stream, spans, TAG_HEART_RATE) ?: return emptyList()
        val first = utcTime.minusMinutes((utcTime.minute % HR_SLOT_MINUTES).toLong())
        return (0 until body.size / RECORD_SIZE).mapNotNull { i ->
            val bpm = body[i * RECORD_SIZE].toInt() and 0xFF
            if (bpm !in MIN_BPM..MAX_BPM) return@mapNotNull null
            // Byte 1: the watch's reliability of the value, in steps of 25; 254 is "no data".
            val reliability = (body[i * RECORD_SIZE + 1].toInt() and 0xFF).takeIf { it in HR_RELIABILITY_STEPS }
            val time = first.minusMinutes(HR_SLOT_MINUTES * i).atZoneSameInstant(zone).toLocalDateTime()
            org.avmedia.gshockapi.model.HeartRateSlot(time, bpm, reliability)
        }.reversed()
    }

    /**
     * The seven h:m:s values after the 0x62 tag at [groupAt]: running, walking, cycling, sitting, other, still and
     * total. Null when the body is too short, the tag is not there or a value is a "no data" mark.
     */
    private fun activityOf(
        body: ByteArray,
        groupAt: Int,
    ): ActivitySeconds? {
        val first = groupAt + 1
        if (body.size < first + ACTIVITY_VALUES * 3 || unsigned(body, groupAt) != ACTIVITY_TAG) return null
        val v = (0 until ACTIVITY_VALUES).map { hmsAt(body, first + it * 3) ?: return null }
        return ActivitySeconds(
            runSeconds = v[0],
            walkSeconds = v[1],
            cycleSeconds = v[2],
            sittingSeconds = v[3],
            otherSeconds = v[4],
            stillSeconds = v[5],
            activeSeconds = v[6],
        )
    }

    /**
     * Section 0x63: one [CLOSED_DAY_BYTES] record per day the watch has closed, oldest first. A record whose date is no
     * date is left out; a group whose tag is not in its place comes out as null.
     */
    fun closedDays(body: ByteArray?): List<ClosedDay> {
        if (body == null) return emptyList()
        return (0 until body.size / CLOSED_DAY_BYTES).mapNotNull { i ->
            closedDay(body.copyOfRange(i * CLOSED_DAY_BYTES, (i + 1) * CLOSED_DAY_BYTES))
        }.sortedBy { it.date }
    }

    private fun closedDay(r: ByteArray): ClosedDay? {
        val date = Bcd.date(r, 0) ?: return null
        val b = ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN)

        fun u32(at: Int) = (b.getInt(at).toLong() and 0xFFFFFFFFL).takeIf { it < 0xFFFFFFFEL }

        fun u16(at: Int) = (b.getShort(at).toInt() and 0xFFFF).takeIf { it < 0xFFFE }

        fun tag(
            at: Int,
            tag: Int,
        ) = unsigned(r, at) == tag
        val energy = if (tag(CLOSED_ENERGY_AT, CLOSED_ENERGY_TAG)) u32(CLOSED_ENERGY_AT + 1)?.let { (it / ENERGY_SCALE).toInt() } else null
        val steps = tag(CLOSED_STEPS_AT, CLOSED_STEPS_TAG)
        val hr = CLOSED_HEART_RATE_AT
        return ClosedDay(
            date = date,
            zoneQuarterHours = r[3].toInt().takeIf { it != -1 && it != -2 },
            energyKcal = energy,
            steps = if (steps) u32(CLOSED_STEPS_AT + 1)?.toInt()?.takeIf { it <= MAX_DAY_STEPS } else null,
            stepGoal = if (steps) u32(CLOSED_STEPS_AT + 5)?.toInt() else null,
            goalPercent = if (steps) u16(CLOSED_STEPS_AT + 9) else null,
            activity = activityOf(r, CLOSED_ACTIVITY_AT),
            heartRate =
                if (tag(hr, CLOSED_HEART_RATE_TAG)) {
                    HeartRateSummary(maxBpm = validBpm(r, hr + 1), minBpm = validBpm(r, hr + 3), restingBpm = validBpm(r, hr + 5))
                } else {
                    null
                },
        )
    }

    /** Hour, minute and second bytes as seconds; null for a "no data" mark (a minute or second of 60 or more). */
    private fun hmsAt(
        body: ByteArray,
        offset: Int,
    ): Int? {
        val h = body[offset].toInt() and 0xFF
        val m = body[offset + 1].toInt() and 0xFF
        val s = body[offset + 2].toInt() and 0xFF
        return if (m < 60 && s < 60) h * 3600 + m * 60 + s else null
    }

    private fun validBpm(
        body: ByteArray,
        offset: Int,
    ): Int? {
        if (body.size < offset + 2) return null
        val value = ByteBuffer.wrap(body, offset, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        return value.takeIf { it in MIN_BPM..MAX_BPM }
    }

    private fun unsigned(
        bytes: ByteArray,
        index: Int,
    ): Int = bytes[index].toInt() and 0xFF

    private fun indexOf(
        haystack: ByteArray,
        needle: ByteArray,
        from: Int,
    ): Int {
        for (start in from..haystack.size - needle.size) {
            if (needle.indices.all { haystack[start + it] == needle[it] }) return start
        }
        return -1
    }

    private const val HOURS = 24
    private const val ACTIVITY_TAG = 0x62
}
