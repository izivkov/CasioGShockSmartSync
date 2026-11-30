package org.avmedia.gshockGoogleSync.session

/** Where the time of the last watch connection is kept, so that the quiet period survives the app process. */
interface ActivityStore {
    var lastMs: Long
}

/**
 * When a background read of a watch's health data may start: only for a DW-H5600 whose switch in the watch list is off, when
 * no watch is connected or connecting, and when no watch has connected, or tried to, for [quietMs]. Nothing for ten minutes
 * means the app is not in use, so the read cannot get in the way of the person. A read is itself a connection, so the next
 * one is due [quietMs] after it ended, however long the watch keeps advertising. Pure.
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

    fun mayStart(isH5600Family: Boolean, switchOn: Boolean, sessionActive: Boolean, busy: Boolean): Boolean {
        if (!isH5600Family || switchOn || sessionActive || busy) return false
        val quietFor = clock() - store.lastMs
        // A negative time is a clock that was set back: do not wait for it.
        return quietFor >= quietMs || quietFor < 0
    }

    companion object {
        const val QUIET_MS = 10 * 60_000L
    }
}
