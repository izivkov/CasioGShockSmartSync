package org.avmedia.gshockGoogleSync.history

import org.avmedia.gshockGoogleSync.log.AppLog
import org.avmedia.gshockGoogleSync.log.LogSource
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.avmedia.gshockapi.model.StepCounterData
import timber.log.Timber
import org.avmedia.gshockGoogleSync.h5600.history.DayHeartRate
import org.avmedia.gshockGoogleSync.h5600.history.HistoryMapper
import org.avmedia.gshockGoogleSync.h5600.history.TodayHours
import org.avmedia.gshockGoogleSync.h5600.history.HistoryDb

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
            Timber.w(error, "Saving the health history failed")
            AppLog.failure(LogSource.Health, "Saving the health history failed", error)
        }
    }
}
