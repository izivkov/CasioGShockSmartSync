package org.avmedia.gshockGoogleSync.h5600.history

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.avmedia.gshockapi.model.StepCounterData
import org.avmedia.gshockGoogleSync.h5600.H5600LogArea
import org.avmedia.gshockGoogleSync.h5600.H5600Logging

/** Keeps the history of the decoded transfers in [HistoryDb]. A failure is logged, never thrown into the watch session. */
object HistoryStore {
    /** [data] laid over the stored hours and heart rate slots of its day ([TodayHours], [DayHeartRate]); blocking, call off the main thread. */
    fun mergeDay(context: Context, data: StepCounterData): StepCounterData {
        val day = data.timestamp?.toLocalDate() ?: return data
        val dao = HistoryDb.get(context).dao()
        return DayHeartRate.merge(TodayHours.merge(data, dao.hoursOf(day.toString())), dao.hrSlotsOf(day.toString()))
    }

    /** Stores each LifeLog transfer before its completion is announced to plugins. */
    suspend fun record(context: Context, data: StepCounterData) {
        LastReadStore.save(context, data)
        try {
            withContext(Dispatchers.IO) {
                HistoryDb.get(context).dao().upsert(HistoryMapper.map(data))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            H5600Logging.log.warn(error, "Saving the health history failed")
            H5600Logging.log.failure(H5600LogArea.HEALTH, "Saving the health history failed", error)
        }
    }
}
