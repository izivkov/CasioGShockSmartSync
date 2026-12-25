package org.avmedia.gshockapi.ble

/**
 * What the end of one manager's connection means. A connection that was up ends as a drop of the link: reported
 * ("Disconnect"), never the end of an attempt to connect again (its end can reach the manager after that attempt was
 * asked). A connection that never came up ends its attempt ([ATTEMPT_ENDED]), unless the app let it go already: then
 * its waiter has ended and a new attempt may run, which its late end must not end, and it was never a link to report.
 */
internal class ConnectionEnds {
    data class End(
        val reportsDrop: Boolean,
        val endsAttempt: Boolean,
    )

    @Volatile private var released = false

    @Volatile private var up = false

    /** A new connection starts on this manager. */
    fun connecting() {
        up = false
    }

    /** Its connection is up. */
    fun ready() {
        up = true
    }

    /** The app let go of this manager. */
    fun released() {
        released = true
    }

    /** The connection ended: what it reports. The next connection starts with [connecting]. */
    fun disconnected(): End {
        val wasUp = up
        up = false
        return End(reportsDrop = wasUp || !released, endsAttempt = !wasUp && !released)
    }

    /** A connection that failed to come up ends its attempt unless the app let it go. */
    fun failedEndsAttempt(): Boolean = !released

    companion object {
        /** The event of a watch whose attempt to connect ended before it was up (payload: the device). */
        const val ATTEMPT_ENDED = "ConnectionAttemptEnded"
    }
}
