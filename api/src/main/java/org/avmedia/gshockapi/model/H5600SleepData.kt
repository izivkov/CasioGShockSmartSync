package org.avmedia.gshockapi.model

import androidx.annotation.Keep
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Sleep and night values from the LifeLog sections 0x53 (stage timeline) and 0x5A (nightly record).
 *
 * Everything the watch marks "no data" is null. The watch keeps the times in UTC; here they are the wall clock of
 * the zone the decoder was given (the phone's). Stage times count from their night's start; a night is dated by the
 * local date of its end. See [org.avmedia.gshockapi.io.H5600SleepDecoder].
 */
@Keep
data class SleepData(
    /** The newest night that has any value, or null. */
    val night: SleepNight?,
    /** All nights of the transfer, oldest first. */
    val nights: List<SleepNight>,
    /** Stage changes of the newest timeline record, oldest first. */
    val stages: List<SleepStage>,
    /** Start of the newest timeline record: its night's start. */
    val stagesStart: LocalDateTime?,
    /** The stage changes of every timeline record of the transfer by the date of its night, oldest first each. */
    val stagesByNight: Map<java.time.LocalDate, List<SleepStage>> = emptyMap(),
)

@Keep
data class SleepNight(
    val date: LocalDate,
    /**
     * Time zone byte of the record in quarter hours (UTC-4 is -16). Not used: local times come from the
     * phone's zone.
     */
    val zoneQuarterHours: Int?,
    val sleepScore: Int?,
    /** Night recovery status, 1 (very poor), 2 (poor), 3 (compromised), 4 (OK), 5 (good), 6 (very good). */
    val rechargeStatus: Int?,
    /** Where the night stands within its status, 0 to 100. */
    val rechargeLevel: Int?,
    val fellAsleep: LocalDateTime?,
    val wokeUp: LocalDateTime?,
    val totalSleepMinutes: Int?,
    val deepMinutes: Int?,
    val lightMinutes: Int?,
    val remMinutes: Int?,
    /** Awakenings during the night (each wake of 2 minutes or more), minutes. */
    val awakeMinutes: Int?,
    val heartRateNight: Int?,
    val heartRateBaseline: Int?,
    val heartRateVariability: Int?,
    val breathingRate: Float?,
    val breathingBaseline: Float?,
    /** How the nervous system recovered against the usual, 1 (much below usual) to 5 (much above usual). */
    val ansFeedback: Int? = null,
    /** The nervous system's recovery of the night on a scale of about -10 to +10. */
    val ansCharge: Float? = null,
    /** Average time between two beats in the night and its usual value, milliseconds. */
    val beatIntervalMs: Int? = null,
    val beatIntervalBaselineMs: Int? = null,
    /** Usual value of [heartRateVariability], milliseconds. */
    val heartRateVariabilityBaseline: Int? = null,
    /** How the sleep went against the usual, 1 (much below usual) to 5 (much above usual). */
    val sleepFeedback: Int? = null,
    /** Codes of the day's advice the watch picked for sleep, exercise and energy (1-based); null for none. */
    val tipSleep: Int? = null,
    val tipExercise: Int? = null,
    val tipVitality: Int? = null,
    /**
     * Minutes from [fellAsleep] to [wokeUp], counted on the watch's UTC times: right on a clock-change night, where the
     * two local times are an hour off from the time that passed. Null when either time is missing.
     */
    val inBedMinutes: Int? = null,
) {
    /** True when the record holds nothing but "no data". */
    val isEmpty: Boolean
        get() = sleepScore == null && rechargeStatus == null && rechargeLevel == null && fellAsleep == null &&
            wokeUp == null && totalSleepMinutes == null && deepMinutes == null && lightMinutes == null &&
            remMinutes == null && heartRateNight == null && breathingRate == null && ansCharge == null &&
            heartRateVariability == null && beatIntervalMs == null
}

/**
 * One change of sleep stage: from [time] on the sleeper is in [stage] ("awake", "rem", "light", "deep"). A wake of 2
 * minutes or more counts as an awakening, a shorter one as an interruption.
 */
@Keep
data class SleepStage(
    val time: LocalDateTime,
    val stage: String,
)

/** Other LifeLog sections that come as plain record lists. All fields null when the watch has no value. */
@Keep
data class BodyReadings(
    val spo2: List<Spo2Reading> = emptyList(),
    val breathingSessions: List<BreathingSession> = emptyList(),
    val cardio: CardioStatus? = null,
    val stairs: List<StairsRecord> = emptyList(),
    /** Cardio load of today from the current values (0x65, group 0x5B), dated with the read; null when the watch has none. */
    val cardioNow: CardioStatus? = null,
)

@Keep
data class Spo2Reading(val time: LocalDateTime, val percent: Int)

/**
 * One breathing exercise: its start (phone's clock), its total time and the time spent in each of the watch's three
 * zones ("optimal", "very good", "good"), seconds. A time the watch did not fill is null.
 */
@Keep
data class BreathingSession(
    val time: LocalDateTime,
    val totalSeconds: Int? = null,
    val optimalSeconds: Int? = null,
    val veryGoodSeconds: Int? = null,
    val goodSeconds: Int? = null,
)

/** Newest valid cardio status record. */
@Keep
data class CardioStatus(
    val date: LocalDate,
    val loadRatio: Float?,
    val feedback: Int?,
    val strain: Int?,
    val tolerance: Int?,
)

/**
 * One stairs record. The two counts are read as floors up and floors down
 * by the order of the day values. Likely, not confirmed.
 */
@Keep
data class StairsRecord(val time: LocalDateTime, val up: Int, val down: Int)
