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
 *   2-byte checksum (CRC-16/KERMIT over the chunk as received, low byte first; see [checksumFailure]). A chunk spans
 *   several notifications, so a checksum is not at the end of a notification. Prefix and checksums are removed (see
 *   [lifeLogStream]), then every byte is XOR'd with 0xFF.
 * - The stream begins with a 20-byte header: magic `00 0F 00 00 00`, then the UTC time
 *   (year-2000, month, day, hour, minute), the payload length, the day's steps (u32 at 14, not
 *   reported above [MAX_DAY_STEPS]) and the energy of the day so far (u16 at 18, kcal).
 * - Frames follow. Each frame is a type byte, a 4-byte LE length and a body. A frame is found by
 *   searching for its exact header, which uses the length announced for it.
 * - 5-minute step and energy slots (frames 0x50 and 0x51) are 4-byte records: u16 value, u16 flag.
 *   The newest slot is first; slot i is 5*i minutes before the header time. A step slot holds steps, an energy slot
 *   kcal times 128. A value above [MAX_SLOT_VALUE] is a "no data" mark.
 * - Current stats (0x65) are tagged groups: 0x62 at body offset 15 holds seven h:m:s activity times (see
 *   [ActivitySeconds]), 0x5E at 87 the daily max, min and resting heart rate as u16 LE (offsets 88, 90 and 92).
 *   Heart-rate samples (0x52) are 4-byte records whose first byte is bpm.
 * - Closed days (0x63) are records of [CLOSED_DAY_BYTES] each, decoded by [closedDays].
 * - Group 0x61 (in 0x65 and in each closed day) holds 24 (hour, minute) BCD pairs: the times of the day's step reminders.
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
    private const val STAGES_MAX_HOURS = 24L
    private const val TAG_STAIRS = 0x57
    private const val TAG_BREATHING = 0x58
    private const val TAG_SPO2 = 0x59
    private const val TAG_NIGHT = 0x5A
    private const val TAG_CARDIO = 0x5B
    private const val TAG_CLOSED_DAYS = 0x63

    // Activity times in group 0x62 of the current-stats frame: each is hour, minute, second bytes, in the order
    // running, walking, cycling (as the watch classifies them), sitting (always 0), other, time still, total active time.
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
    private const val CLOSED_REMINDERS_TAG = 0x61
    private const val CLOSED_REMINDERS_AT = 48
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
        return decodeStream(lifeLogStream(notifications, announcedLengths), announcedLengths, zone, stepGoal, watchCondition)
    }

    /**
     * [decode] for blocks the watch does not send again: a section that cannot be decoded is left out (logged), the
     * others are kept.
     */
    fun decodeEach(
        notifications: List<ByteArray>,
        announcedLengths: Map<Int, Int>,
        zone: ZoneId,
        stepGoal: Int? = null,
        watchCondition: ByteArray? = null,
    ): StepCounterData? {
        val stream = lifeLogStream(notifications, announcedLengths)
        return eachSection(announcedLengths.keys) { without -> decodeStream(stream, announcedLengths, zone, stepGoal, watchCondition, without) }
    }

    /** [decode] with every section of [tags]; when that throws, with those that do not make it throw. */
    internal fun <T> eachSection(
        tags: Set<Int>,
        decode: (without: Set<Int>) -> T,
    ): T {
        runCatching { return decode(emptySet()) }
        val bad = tags.toMutableSet()
        for (tag in tags) if (runCatching { decode(bad - tag) }.isSuccess) bad -= tag
        org.avmedia.gshockapi.log.LibraryLog.log(
            org.avmedia.gshockapi.log.LibraryLog.Source.Health,
            "LifeLog: sections left out, they cannot be decoded: ${bad.joinToString(" ") { "%02X".format(it) }}",
        )
        return decode(bad)
    }

    /**
     * A read [data] put together with others of the same watch that stopped early (their [StepCounterData.raw]):
     * [earlier] ones, oldest first, and [later] ones, when [data] is stored after them. A block whose confirm did not
     * reach the watch is sent again: its step and energy slots already in another read (the same time and value) are left
     * out, so they count once. The stages of a night ([TAG_SLEEP_STAGES]) that came in an earlier read than its times
     * ([TAG_NIGHT]) are laid on it ([stagesBefore]). [data] itself when there is nothing to do.
     */
    fun joined(
        data: StepCounterData,
        earlier: List<ByteArray>,
        zone: ZoneId = ZoneId.systemDefault(),
        later: List<ByteArray> = emptyList(),
    ): StepCounterData {
        val stream = data.raw ?: return data
        fun read(all: List<ByteArray>) = all.mapNotNull { s -> framesOf(s)?.let { s to it } }
        val before = read(earlier)
        val others = before + read(later)
        val frames = framesOf(stream) ?: return data
        if (others.isEmpty()) return data
        fun slots(tag: Int) = others.flatMap { (s, f) -> slotsByTime(s, f, tag) }.toSet()
        val stages = stagesBefore(stream, frames, before)
        val again = runCatching {
            decodeStream(stream, frames, zone, had = mapOf(TAG_STEPS to slots(TAG_STEPS), TAG_ENERGY to slots(TAG_ENERGY)), stages = stages)
        }.getOrNull() ?: return data
        val health = again.h5600!!
        return data.copy(
            hourlySteps = again.hourlySteps, hourlyByHour = again.hourlyByHour, hourlyIntervals = again.hourlyIntervals,
            h5600 = data.h5600?.copy(
                hourlyKcal = health.hourlyKcal, earlierHours = health.earlierHours,
                sleep = if (stages == null) data.h5600.sleep else health.sleep,
            ),
        )
    }

    /**
     * The stages for the nights of [stream], which has none itself: those of the newest read [before] it that brought sleep
     * at all, when it had no nights of its own to go with them, is at most [STAGES_MAX_HOURS] older and they fit the
     * nights ([H5600SleepDecoder.fits]). Null: none, a night without its stages is better than with another night's.
     */
    private fun stagesBefore(
        stream: ByteArray,
        frames: Map<Int, Int>,
        before: List<Pair<ByteArray, Map<Int, Int>>>,
    ): ByteArray? {
        if (TAG_NIGHT !in frames || TAG_SLEEP_STAGES in frames) return null
        val (old, had) = before.lastOrNull { (_, f) -> TAG_SLEEP_STAGES in f || TAG_NIGHT in f } ?: return null
        if (TAG_NIGHT in had) return null
        val apart = java.time.Duration.between(utcOf(old) ?: return null, utcOf(stream) ?: return null).abs()
        if (apart > java.time.Duration.ofHours(STAGES_MAX_HOURS)) return null
        val nights = frameBody(stream, locateFrames(stream, frames), TAG_NIGHT) ?: return null
        return frameBody(old, locateFrames(old, had), TAG_SLEEP_STAGES)?.takeIf { H5600SleepDecoder.fits(it, nights) }
    }

    /** The frames of a decoded [stream] by type, with their lengths as announced (each frame starts with both); null when they do not fill it. */
    private fun framesOf(stream: ByteArray): Map<Int, Int>? {
        val out = LinkedHashMap<Int, Int>()
        var pos = HEADER_SIZE
        while (pos < stream.size) {
            if (pos + FRAME_HEADER_SIZE > stream.size) return null
            val length = ByteBuffer.wrap(stream, pos + 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (length < FRAME_HEADER_SIZE || length > stream.size - pos) return null
            out[unsigned(stream, pos)] = length
            pos += length
        }
        return out.takeIf { pos == stream.size }
    }

    /** The 5-minute slot number (since the epoch) and value of each record of the slot frame [tag]. */
    private fun slotsByTime(
        stream: ByteArray,
        frames: Map<Int, Int>,
        tag: Int,
    ): List<Pair<Long, Int>> {
        val newest = (utcOf(stream) ?: return emptyList()).toEpochSecond() / (SLOT_MINUTES * 60)
        return frameRecords(stream, locateFrames(stream, frames), tag).mapIndexed { i, (value, _) -> newest - i to value }
    }

    /** The header's moment; null when it is no date. */
    private fun utcOf(stream: ByteArray): OffsetDateTime? =
        runCatching {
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
        }.getOrNull()

    /**
     * [decode] from the decoded [stream]. [without]: sections taken as not there. [had]: slots of a section ([slotsByTime])
     * another read brought, left out. [stages]: the stage timelines of the nights when this stream has none.
     */
    private fun decodeStream(
        stream: ByteArray,
        announcedLengths: Map<Int, Int>,
        zone: ZoneId,
        stepGoal: Int? = null,
        watchCondition: ByteArray? = null,
        without: Set<Int> = emptySet(),
        had: Map<Int, Set<Pair<Long, Int>>> = emptyMap(),
        stages: ByteArray? = null,
    ): StepCounterData? {
        if (stream.size < HEADER_SIZE || !stream.copyOfRange(0, HEADER_MAGIC.size).contentEquals(HEADER_MAGIC)) {
            return null
        }

        val buffer = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN)
        // A header whose moment is no date (a damaged stream) is no LifeLog header either: null, never a throw.
        val utcTime = utcOf(stream) ?: return null
        val localTime = utcTime.atZoneSameInstant(zone).toLocalDateTime()

        // Bytes 14 to 17: the day's steps, u32 little-endian (a u16 with zero high bytes was read before; same value below 65536).
        val steps = buffer.getInt(14).toLong() and 0xFFFF_FFFFL
        val stepsReadable = steps <= MAX_DAY_STEPS
        val energyRaw = buffer.getShort(18).toInt() and 0xFFFF

        val spans = locateFrames(stream, announcedLengths) - without
        val newestSlot = utcTime.toEpochSecond() / (SLOT_MINUTES * 60)
        fun had(tag: Int, index: Int, value: Int) = (newestSlot - index to value) in had[tag].orEmpty()
        val warnings = mutableListOf("header step total is not verified against the app on every day")
        if (!stepsReadable) warnings += "header step total not reported: header layout not recognised"

        val stepRecords = frameRecords(stream, spans, TAG_STEPS)
        val energyRecords = frameRecords(stream, spans, TAG_ENERGY)
        val hourly = arrayOfNulls<Int>(HOURS)
        val intervals = mutableListOf<ActivityPeriod>()

        fun slotTime(index: Int): LocalDateTime = utcTime.minusMinutes(SLOT_MINUTES * index).atZoneSameInstant(zone).toLocalDateTime()
        // Only the slots of the read's own day go into its hours: yesterday's 23:00 slot is not today's hour 23. The
        // slots of earlier days (the first read after midnight) go into [H5600HealthData.earlierHours] by their date.
        val earlierSteps = sortedMapOf<java.time.LocalDate, Array<Int?>>()
        val earlierRaw = sortedMapOf<java.time.LocalDate, Array<Long?>>()
        // Steps and energy are separate sections: a read that brought only one of them still has its slots.
        stepRecords.forEachIndexed { index, (slotSteps, _) ->
            if (slotSteps > MAX_SLOT_VALUE || had(TAG_STEPS, index, slotSteps)) return@forEachIndexed
            val t = slotTime(index)
            val hours = if (t.toLocalDate() == localTime.toLocalDate()) hourly else earlierSteps.getOrPut(t.toLocalDate()) { arrayOfNulls(HOURS) }
            hours[t.hour] = (hours[t.hour] ?: 0) + slotSteps
            intervals += ActivityPeriod(index = index, steps = slotSteps, intensity = IntArray(0))
        }
        val hourlyRaw = arrayOfNulls<Long>(HOURS)
        energyRecords.forEachIndexed { index, (raw, _) ->
            if (raw > MAX_SLOT_VALUE || had(TAG_ENERGY, index, raw)) return@forEachIndexed
            val t = slotTime(index)
            val hours = if (t.toLocalDate() == localTime.toLocalDate()) hourlyRaw else earlierRaw.getOrPut(t.toLocalDate()) { arrayOfNulls(HOURS) }
            hours[t.hour] = (hours[t.hour] ?: 0L) + raw
        }
        val hourlyKcal = kcalOfHours(hourlyRaw)
        val earlierKcal = earlierRaw.mapValues { (_, raw) -> kcalOfHours(raw) }
        val earlierHours = (earlierSteps.keys + earlierRaw.keys).toSortedSet().flatMap { date ->
            (0 until HOURS).mapNotNull { h ->
                val s = earlierSteps[date]?.get(h)
                val k = earlierKcal[date]?.get(h)
                if (s == null && k == null) null else DatedHour(date, h, steps = s, kcal = k)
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

        val health =
            H5600HealthData(
                energyKcal = energyRaw,
                heartRate = heartRate,
                activity = activity,
                recentHeartRate = recentHeartRate(stream, spans),
                sleep =
                    H5600SleepDecoder.decode(
                        frameBody(stream, spans, TAG_SLEEP_STAGES) ?: stages,
                        frameBody(stream, spans, TAG_NIGHT),
                        zone,
                    ),
                body =
                    H5600BodyDecoder.decode(
                        spo2 = frameBody(stream, spans, TAG_SPO2),
                        breathing = frameBody(stream, spans, TAG_BREATHING),
                        cardio = frameBody(stream, spans, TAG_CARDIO),
                        stairs = frameBody(stream, spans, TAG_STAIRS),
                        zone = zone,
                    ).copy(cardioNow = H5600CurrentValues.cardio(currentStats, localTime.toLocalDate())),
                heartRateSlots = heartRateSlots(stream, spans, utcTime, zone),
                stepReminders = H5600CurrentValues.stepReminders(currentStats),
                dailySummary = closed.lastOrNull()?.let { d ->
                    d.steps?.let { DailySummary(it.toLong(), (d.energyKcal ?: 0).toLong(), null) }
                },
                closedDays = closed,
                hourlyKcal = hourlyKcal.toList(),
                earlierHours = earlierHours,
                stepGoal = stepGoal,
                lifeLogPending = WatchCondition.lifeLogWaiting(watchCondition),
                activityLogPending = WatchCondition.activityWaiting(watchCondition),
            )

        return StepCounterData(
            timestamp = localTime,
            dayOfWeek = localTime.dayOfWeek.value,
            month = localTime.monthValue,
            dayOfMonth = localTime.dayOfMonth,
            hourlySteps = hourly.toList(),
            dailyHistory = emptyList(),
            currentDaySteps = if (stepsReadable) steps.toInt() else null,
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
     * Why the chunks of a LifeLog transfer cannot be used, or null when every chunk's checksum matches. The checksum is
     * CRC-16/KERMIT, low byte first, over the chunk's bytes as received (before the inversion), as in the workout
     * transfer. Chunks are counted from 1 in arrival order (chunk 1 is the header). Only the chunks of the header and the
     * announced blocks are checked: not a chunk whose checksum bytes did not arrive (a cut stream, decoded as before), nor
     * bytes beyond the announced blocks. Pure.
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
     * [lifeLogStream] describes the blocks. Empty chunks are left out; [beyondAnnounced] false: also the bytes after the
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

    /** The tags of the sections found in a decoded LifeLog [stream] ([StepCounterData.raw]), lowest first. */
    fun sectionTags(
        stream: ByteArray,
        announcedLengths: Map<Int, Int>,
    ): List<Int> = locateFrames(stream, announcedLengths).keys.sorted()

    /**
     * The one log line of a LifeLog read: the sections received, bytes 7, 8 and 9 of the watch condition (0x28) answer
     * ([WatchCondition]; "--" when the answer is missing or too short) and the dates of the nights that came in, as in
     * "LifeLog sections: 50 51 52 56 65 72; 0x28 b7=00 b8=04 b9=00". Pure.
     */
    fun sectionsLine(
        tags: List<Int>,
        watchCondition: ByteArray?,
        nights: List<java.time.LocalDate> = emptyList(),
    ): String {
        val sections = tags.joinToString(" ") { "%02X".format(it) }.ifEmpty { "none" }
        val nightPart = if (nights.isEmpty()) "" else "; nights ${nights.sorted().joinToString(" ")}"
        return "LifeLog sections: $sections; 0x28 ${WatchCondition.bytesLine(watchCondition)}$nightPart"
    }

    /**
     * The one line of the sections the watch announced in a LifeLog attempt, in the order it announced them, each with
     * its length, those it did not confirm and how the attempt ended, as in
     * "LifeLog announced: 50/1200 51/88 53/400; not confirmed: 53; stalled". A stall before a section shows as its
     * absence. Pure.
     */
    fun announcedLine(
        announced: Map<Int, Int>,
        confirmed: Set<Int>,
        outcome: String,
    ): String {
        val list = announced.entries.joinToString(" ") { (tag, length) -> "%02X/%d".format(tag, length) }.ifEmpty { "none" }
        val open = announced.keys.filter { it !in confirmed }
        val openPart = if (open.isEmpty()) "" else "; not confirmed: " + open.joinToString(" ") { "%02X".format(it) }
        return "LifeLog announced: $list$openPart; $outcome"
    }

    internal fun locateFrames(
        stream: ByteArray,
        announcedLengths: Map<Int, Int>,
    ): Map<Int, IntRange> {
        val starts = linkedMapOf<Int, Int>()
        var searchFrom = HEADER_SIZE
        // The stream holds the frames in the order they were announced: search them in that order, so a section in
        // another place than FRAME_ORDER expects (or one it does not list) is still found and does not end up
        // inside the frame before it. A frame not found after the previous one is searched from the start.
        val order = (announcedLengths.keys.filter { it != 0 } + FRAME_ORDER.toList()).distinct()
        for (tag in order) {
            val length = announcedLengths[tag] ?: continue
            val needle =
                ByteBuffer.allocate(FRAME_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                    .put(tag.toByte()).putInt(length).array()
            val start = indexOf(stream, needle, searchFrom).takeIf { it >= 0 } ?: indexOf(stream, needle, HEADER_SIZE)
            if (start >= 0 && start !in starts.values) {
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
            stepGoal = if (steps) u32(CLOSED_STEPS_AT + 5)?.toInt()?.takeIf { it in StepGoalCodec.MIN_STEPS..StepGoalCodec.MAX_STEPS } else null,
            goalPercent = if (steps) u16(CLOSED_STEPS_AT + 9) else null,
            activity = activityOf(r, CLOSED_ACTIVITY_AT),
            heartRate = if (tag(hr, CLOSED_HEART_RATE_TAG)) {
                HeartRateSummary(maxBpm = validBpm(r, hr + 1), minBpm = validBpm(r, hr + 3), restingBpm = validBpm(r, hr + 5))
            } else null,
            stepReminders = if (tag(CLOSED_REMINDERS_AT, CLOSED_REMINDERS_TAG)) H5600CurrentValues.reminderTimes(r, CLOSED_REMINDERS_AT + 1) else emptyList(),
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
