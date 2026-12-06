package org.avmedia.gshockGoogleSync.h5600

/** The parts of the app log the H5600 code writes to. */
enum class H5600LogArea { HEALTH, WORKOUTS }

/** Where the H5600 code reports problems. The app installs its own ([H5600Logging.log]); the module needs no logging library. */
interface H5600Log {
    /** A problem for the developer's log (the exception with its stack trace). */
    fun warn(error: Throwable, message: String)

    /** A failure line for the person's app log: [message] and the exception class only. */
    fun failure(area: H5600LogArea, message: String, error: Throwable? = null)
}

object H5600Logging {
    private val silent = object : H5600Log {
        override fun warn(error: Throwable, message: String) = Unit
        override fun failure(area: H5600LogArea, message: String, error: Throwable?) = Unit
    }

    /** Set by the app when it starts. Until then, and in tests that do not set it, nothing is logged. */
    @Volatile
    var log: H5600Log = silent
}
