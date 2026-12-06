package org.avmedia.gshockGoogleSync.h5600.history

import android.content.Context
import org.avmedia.gshockapi.model.WorkoutSession
import org.avmedia.gshockGoogleSync.h5600.H5600LogArea
import org.avmedia.gshockGoogleSync.h5600.H5600Logging

/**
 * Keeps downloaded workouts in [HistoryDb]; the Home Assistant sensors read the newest stored one ([newest]).
 * The watch is told "fetched" only when [save] returned true, so a failed save is read again next time.
 */
object WorkoutStore {
    /** The newest stored workout (also one read in an earlier app session); null when none is stored or the database fails. */
    suspend fun newest(context: Context): WorkoutRow? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { HistoryDb.get(context).dao().newestWorkout() }
            .onFailure { H5600Logging.log.warn(it, "Reading the newest workout failed") }.getOrNull()
    }

    /** Called after each workout stored for the first time (starts the Home Assistant push); a repeat does not call it. */
    @Volatile var onDownloaded: (() -> Unit)? = null

    /** Stores [session]; true when it is in the database (also when it was there already). */
    suspend fun save(context: Context, session: WorkoutSession): Boolean {
        val isNew = try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { HistoryDb.get(context).dao().upsert(WorkoutMapper.map(session)) }
        } catch (t: Throwable) {
            H5600Logging.log.warn(t, "Saving the workout failed")
            H5600Logging.log.failure(H5600LogArea.WORKOUTS, "Saving the workout failed", t)
            return false
        }
        if (isNew) runCatching { onDownloaded?.invoke() }
        return true
    }
}
