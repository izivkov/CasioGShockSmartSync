package org.avmedia.gshockGoogleSync.h5600

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.avmedia.gshockGoogleSync.h5600.history.HistoryDb
import org.avmedia.gshockGoogleSync.h5600.history.LastReadStore
import org.avmedia.gshockGoogleSync.h5600.history.StoredHealth
import org.avmedia.gshockapi.model.ExerciseProfile
import org.avmedia.gshockapi.model.StepCounterData

/**
 * What the Health screen shows for a DW-H5600, in one place. The screen's ViewModel serves every watch that counts steps, and
 * asks this only when the registry says the watch is an H5600: the DW-H5600 is never read from the screen, because its LifeLog
 * comes in the background.
 */
object H5600Health {
    /**
     * The DW-H5600 does not use the ABL-100 exercise profile. These average values stand in until the watch's own profile is
     * decoded. The step goal comes from the watch, not from this profile.
     */
    val averageProfile = ExerciseProfile(stepGoal = 8000, height = 170, weight = 70)

    /** What this connection has delivered (the LifeLog the background read stored), or null. */
    fun sessionData(): StepCounterData? = H5600Session.data

    /** The last stored day, or null when nothing is stored or reading it failed (the failure is logged). Runs off the main thread. */
    suspend fun storedDay(context: Context): StepCounterData? = withContext(Dispatchers.IO) {
        runCatching {
            val dao = HistoryDb.get(context).dao()
            StoredHealth.stepData(dao.allDays(), LastReadStore.load(context), hrOfDay = { dao.hrSlotsOf(it) }) { dao.hoursOf(it) }
        }.onFailure {
            H5600Logging.log.warn(it, "Health: reading the stored history failed")
            H5600Logging.log.failure(H5600LogArea.HEALTH, "Reading the stored history failed", it)
        }.getOrNull()
    }
}
