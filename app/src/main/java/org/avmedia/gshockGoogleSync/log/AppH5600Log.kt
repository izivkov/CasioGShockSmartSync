package org.avmedia.gshockGoogleSync.log

import org.avmedia.gshockGoogleSync.h5600.H5600Log
import org.avmedia.gshockGoogleSync.h5600.H5600LogArea
import timber.log.Timber

/** The H5600 module's log in the app: the developer log through Timber, the person's log through [AppLog]. */
object AppH5600Log : H5600Log {
    override fun warn(error: Throwable, message: String) {
        Timber.w(error, message)
    }

    override fun failure(area: H5600LogArea, message: String, error: Throwable?) {
        AppLog.failure(
            when (area) {
                H5600LogArea.HEALTH -> LogSource.Health
                H5600LogArea.WORKOUTS -> LogSource.Workouts
            },
            message,
            error,
        )
    }
}
