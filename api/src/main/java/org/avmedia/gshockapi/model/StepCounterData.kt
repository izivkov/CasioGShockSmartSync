package org.avmedia.gshockapi.model

import androidx.annotation.Keep
import java.time.LocalDateTime

/**
 * Represents a single hourly activity record from the lifelog.
 */
@Keep
data class ActivityPeriod(
    val index: Int,
    val steps: Int?,
    val intensity: IntArray,
    val distanceMeters: Int? = null,
)

/**
 * ABL-100WE life-log record.
 *
 * `hourlySteps` contains the accumulated steps per interval.
 * `dailyHistory` contains the 14 daily step slots.
 * `dailyDistances` contains the matching daily distance slots.
 * `null` represents the watch's unavailable sentinel rather than a genuine zero-step period.
 */
@Keep
data class StepCounterData(
    val timestamp: LocalDateTime? = null,
    val dayOfWeek: Int? = null,
    val month: Int? = null,
    val dayOfMonth: Int? = null,
    val hourlySteps: List<Int?>,
    val dailyHistory: List<Int?>,
    val dailyDistances: List<Int?> = emptyList(),
    val currentDaySteps: Int?,
    val distanceMeters: Int? = null,
    val pendingDistanceMeters: Int? = null,
    val totalDistanceMeters: Int? = null,
    val bcdTotalSteps: Int? = null,
    // Detailed ABL-100 lifelog data
    val hourlyIntensities: List<IntArray> = emptyList(),
    val pendingIntensity: IntArray = intArrayOf(),
    val committedDistances: List<Int> = emptyList(),
    // Friendly representations
    val hourlyIntervals: List<ActivityPeriod> = emptyList(),
    val hourlyByHour: List<Int?> = emptyList(),
    val raw: ByteArray? = null,
    val warnings: List<String> = emptyList(),
    // DW-H5600 health data (energy, heart rate, goal). Null for ABL-100 and other watches.
    val h5600: H5600HealthData? = null,
    /** The DW-H5600 LifeLog read stopped before the watch's END: only the blocks it confirmed, the rest is still on the watch. */
    val stoppedEarly: Boolean = false,
    /**
     * The read was left for the watch's next link, and why ([NEXT_LINK_BUSY], [NEXT_LINK_DROPPED], [NEXT_LINK_NO_SETUP]): an expected case,
     * not a failure. Null for every other read.
     */
    val atNextLink: String? = null,
    /** The name of the read its confirmed blocks were kept under ([org.avmedia.gshockapi.io.LifeLogKeeper]); null: not kept. */
    val keptAs: String? = null,
) {
    companion object {
        /**
         * The watch is in a measurement or exercise screen (its `0x28` has b8 bit 04 set): the read ended before START,
         * it runs when the watch frees ([org.avmedia.gshockapi.io.WatchQuiet]).
         */
        const val NEXT_LINK_MEASURING = org.avmedia.gshockapi.io.WatchQuiet.BUSY

        /** The watch answered busy (reason 4) from the first poll. */
        const val NEXT_LINK_BUSY = "the watch is busy"

        /** The link ended while the read waited for the watch's setup. */
        const val NEXT_LINK_DROPPED = "the link dropped"

        /**
         * The watch sent no `47 01` on this link in time: a link the phone made (kinds 0 and 10) gets none, the watch
         * ends it within minutes and comes back by itself (kind 13 or 14) with its full setup.
         */
        const val NEXT_LINK_NO_SETUP = "the watch's setup did not end on this link"

        fun unavailable() =
            StepCounterData(
                timestamp = null,
                dayOfWeek = 0,
                month = 0,
                dayOfMonth = 0,
                hourlySteps = emptyList(),
                dailyHistory = emptyList(),
                dailyDistances = emptyList(),
                currentDaySteps = null,
                distanceMeters = null,
                pendingDistanceMeters = null,
                totalDistanceMeters = null,
                bcdTotalSteps = null,
                raw = null,
                warnings = listOf("step counter unavailable"),
            )
    }
}
