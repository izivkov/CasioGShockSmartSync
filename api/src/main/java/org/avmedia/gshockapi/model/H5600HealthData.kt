package org.avmedia.gshockapi.model

import androidx.annotation.Keep

/**
 * Health data from a DW-H5600 LifeLog transfer, beyond the fields every step counter has.
 *
 * Attached to [StepCounterData.h5600]. It is null for the ABL-100 and other watches.
 *
 * Only values with a known source are populated. Energy is the header energy in kcal (verified against field logs).
 */
@Keep
data class H5600HealthData(
    /** Energy of the day so far from the transfer header, in kcal. */
    val energyKcal: Int? = null,
    /** Always false: the header energy is kcal. Kept for older readers of this model. */
    @Deprecated("The header energy is verified as kcal")
    val energyIsProvisional: Boolean = false,
    /** Daily heart-rate values the watch stores for the day. */
    val heartRate: HeartRateSummary? = null,
    /** Heart-rate samples from the last few minutes covered by the transfer. */
    val recentHeartRate: HeartRateSamples? = null,
    /** Daily activity time from the current-stats frame, in seconds. Null when not read. */
    val activity: ActivitySeconds? = null,
    /** Daily step target set on the watch. */
    val stepGoal: Int? = null,
    /** True when the watch reports LifeLog data not yet transferred (0x28 b9 bit 0x01); null when unknown. */
    val lifeLogPending: Boolean? = null,
    /** True when the watch reports workout (ActivityLog) data pending (0x28 b7 is 1 or 2); null when unknown. */
    val activityLogPending: Boolean? = null,
    /** Sleep and Nightly Recharge from sections 0x53 and 0x5A; null on a transfer without them. */
    val sleep: SleepData? = null,
    /** Blood oxygen, breathing exercises, cardio status and stairs; null on a transfer without them. */
    val body: BodyReadings? = null,
    /** The newest closed day of [closedDays] in the older shape; null without one. */
    @Deprecated("Use closedDays")
    val dailySummary: DailySummary? = null,
    /** Totals of the days the watch has closed (section 0x63), oldest first; empty on a transfer without them. */
    val closedDays: List<ClosedDay> = emptyList(),
    /**
     * Energy per hour of the read's day from the 5-minute energy slots (section 0x51), kcal, 24 entries; null where no
     * slot of that hour was transferred.
     */
    val hourlyKcal: List<Int?> = emptyList(),
    /**
     * The hours of days before the read's day that its 5-minute slots reach into (the first read after midnight brings
     * the evening's last slots), oldest first: steps and kcal of this read's slots only, like [hourlyKcal].
     */
    val earlierHours: List<DatedHour> = emptyList(),
    /**
     * Heart rate per 2-minute slot from section 0x52, oldest first, watch local time; only slots with a valid value. A read
     * carries only the slots since the last read; the app lays them over the stored day.
     */
    val heartRateSlots: List<HeartRateSlot> = emptyList(),
    /** The times the watch gave its step reminder on the read's day (watch local time), in order. */
    val stepReminders: List<java.time.LocalTime> = emptyList(),
)

/** One hour of a day before the read's own: the sum of the read's step slots and their energy in kcal (null: no slot). */
@Keep
data class DatedHour(
    val date: java.time.LocalDate,
    val hour: Int,
    val steps: Int?,
    val kcal: Int?,
)

/**
 * One heart rate value of section 0x52: the start of its 2-minute slot (watch local time), the bpm, and the watch's
 * reliability of it (byte 1 of the record: 0, 25, 50, 75 or 100; null when the record says none, 254, or another value).
 * The spikes after the watch is put on come with 0 or 25.
 */
@Keep
data class HeartRateSlot(
    val time: java.time.LocalDateTime,
    val bpm: Int,
    val reliability: Int? = null,
)

/** The newest closed day in the older shape: steps and energy in kcal. [restingCalories] has no source and stays null. */
@Keep
data class DailySummary(
    val steps: Long,
    val calories: Long,
    val restingCalories: Int?,
)

/**
 * One day the watch has closed (section 0x63, one record per day): its final totals. [date] is the watch's local date;
 * a field is null when the watch marks it "no data".
 */
@Keep
data class ClosedDay(
    val date: java.time.LocalDate,
    /** Time zone byte of the record in quarter hours. */
    val zoneQuarterHours: Int?,
    val energyKcal: Int?,
    val steps: Int?,
    val stepGoal: Int?,
    /** Steps as a percentage of the goal, as the watch computed it. */
    val goalPercent: Int?,
    val activity: ActivitySeconds?,
    val heartRate: HeartRateSummary?,
    /** The times the watch gave its step reminder that day (watch local time), in order. */
    val stepReminders: List<java.time.LocalTime> = emptyList(),
)

/** Daily heart-rate values in beats per minute. A field is null when the watch has no valid value. */
@Keep
data class HeartRateSummary(
    val maxBpm: Int?,
    val minBpm: Int?,
    val restingBpm: Int?,
)

/** Summary of heart-rate samples recorded for the last few minutes of the transfer. */
@Keep
data class HeartRateSamples(
    val count: Int,
    val minBpm: Int,
    val maxBpm: Int,
    val averageBpm: Int,
)

/**
 * Activity time for the day, as the watch classifies it, in seconds.
 * Running, walking, cycling and other add up to [activeSeconds] (verified against field logs).
 * [sittingSeconds] is the fourth value of the group; these watches always send 0 for it, and it is not part of
 * active time.
 * [stillSeconds] is the sixth value: time the watch spent still, about 60 seconds for each minute the per-minute
 * records mark as still. It is no activity category.
 */
@Keep
data class ActivitySeconds(
    val runSeconds: Int,
    val walkSeconds: Int,
    val cycleSeconds: Int,
    val sittingSeconds: Int,
    val otherSeconds: Int,
    val stillSeconds: Int,
    val activeSeconds: Int,
) {
    @Deprecated("Renamed", ReplaceWith("sittingSeconds"))
    val zeroSeconds: Int get() = sittingSeconds

    @Deprecated("Renamed: it is time the watch spent still", ReplaceWith("stillSeconds"))
    val unnamedSeconds: Int get() = stillSeconds

    /** True when the parts add up to the total, as they do on every verified read. */
    val partsMatchTotal: Boolean
        get() = runSeconds + walkSeconds + cycleSeconds + otherSeconds == activeSeconds
}
