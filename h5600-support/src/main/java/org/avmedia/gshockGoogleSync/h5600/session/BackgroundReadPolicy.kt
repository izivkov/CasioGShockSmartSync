package org.avmedia.gshockGoogleSync.h5600.session

/** Where the time of the last watch connection is kept, so that the quiet period survives the app process. */
interface ActivityStore {
    var lastMs: Long
}

/**
 * When a background read of a watch's health data may start: only for a DW-H5600 whose switch in the watch list is off and
 * when no watch is connected or connecting. The first LifeLog read may bypass [quietMs]; later reads require a quiet period.
 * Nothing for ten minutes means the app is not in use, so the read cannot get in the way of the person. Pure.
 */
class BackgroundReadPolicy(
    private val store: ActivityStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val quietMs: Long = QUIET_MS,
) {
    /** A connection of any watch started, ended, or was tried. */
    fun touch() {
        store.lastMs = clock()
    }

    fun mayStart(
        isH5600Family: Boolean,
        switchOn: Boolean,
        sessionActive: Boolean,
        busy: Boolean,
        initialReadPending: Boolean = false,
    ): Boolean {
        if (!isH5600Family || switchOn || sessionActive || busy) return false
        if (initialReadPending) return true
        val quietFor = clock() - store.lastMs
        // A negative time is a clock that was set back: do not wait for it.
        return quietFor >= quietMs || quietFor < 0
    }

    companion object {
        const val QUIET_MS = 10 * 60_000L
    }
}
