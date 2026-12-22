package org.avmedia.gshockGoogleSync.plugins

import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import org.avmedia.gshockapi.model.StepCounterData
import org.avmedia.smartsync.plugin.api.HistoryRange
import org.avmedia.smartsync.plugin.api.HourRecord
import org.avmedia.smartsync.plugin.api.WatchId

/**
 * The hourly steps of a watch that only counts steps (the ABL-100), as the plugins ask for them. It holds the last read of
 * each watch in memory: the plugins ask right after they are told of it. Independent of the DW-H5600 module.
 */
internal object StepCounterHistory {
    private val byWatch = ConcurrentHashMap<WatchId, List<HourRecord>>()

    /** Keeps the hours of [data]; returns their day, or null when the read has no hours. */
    fun store(watch: WatchId, data: StepCounterData): LocalDate? {
        val date = data.timestamp?.toLocalDate() ?: LocalDate.now()
        val hours = data.hourlyByHour.mapIndexedNotNull { hour, steps ->
            steps?.let { HourRecord(date.atTime(hour, 0), steps = it) }
        }
        if (hours.isEmpty()) return null
        byWatch[watch] = hours
        return date
    }

    /** The hours of [watch] within [range]; null for a watch that has no read here. */
    fun hours(watch: WatchId, range: HistoryRange): List<HourRecord>? =
        byWatch[watch]?.filter { range.contains(it.start) }
}
