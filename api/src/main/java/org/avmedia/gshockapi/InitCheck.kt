package org.avmedia.gshockapi

import org.avmedia.gshockapi.io.IO

/** What [GShockAPI.init] does with the answer to its button read. */
object InitCheck {
    /** Said once when the link of an init ended or was replaced before the init was done. */
    internal const val LINK_ENDED = "The link ended before its init was done: the init ends, the next link gets its own"

    /**
     * How long init waits for the 0x10 answer: the queue's normal timeout. On a reconnect the connection setup and the
     * queue may hold the exchange for several seconds first, so 3 s was too short and raised a false Error.
     */
    const val BUTTON_TIMEOUT_MS = org.avmedia.gshockapi.casio.CommandTable.REQUEST_TIMEOUT_MS

    /** A watch that sent frames on this link but no kind answer yet gets this much longer before the link is released. */
    const val SLOW_EXTRA_MS = 10_000L

    /**
     * [complete]: init carries on and reports success. [error]: shown as a blocking Error event. [log]: one line in the App log.
     * [linkEnded]: the link the init began on is gone (a newer one may be up): nothing is released, no event is sent.
     */
    data class Decision(val complete: Boolean, val error: String? = null, val log: String? = null, val linkEnded: Boolean = false)

    /** The init's link is gone ([Decision.linkEnded]). */
    internal fun linkEnded() = Decision(false, log = LINK_ENDED, linkEnded = true)

    /**
     * What follows an init that ended with [decision]; true when it carried on. [release] lets go of the link the init
     * began on and nothing else: false when that link is gone by then. [emit] sends an event of the init's watch.
     */
    internal fun finish(decision: Decision, release: () -> Boolean, emit: (event: String, payload: Any?) -> Unit): Boolean {
        if (decision.linkEnded) return false
        if (!decision.complete && decision.error == null) {
            // A silent link: release it quietly; the watch advertises again and the next attempt starts.
            if (runCatching { release() }.getOrDefault(true)) emit("ConnectionFailed", null)
            else org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(LINK_ENDED)
            return false
        }
        if (decision.error != null) {
            emit("Error", decision.error)
            return false
        }
        emit("ButtonPressedInfoReceived", null)
        emit("WatchInitializationCompleted", null)
        return true
    }

    /**
     * No answer (or an unreadable one) after the watch connected itself ([automatic]: nobody pressed a button) is not an
     * error: init completes and one line goes to the App log. Only a connection the user started and that really failed
     * is shown as a blocking Error.
     */
    /**
     * [kindKnown] false: no kind answer came on this link at all, so nobody knows a button was pressed (the
     * watch can stay silent on many links in a row). Init ends without an error; the caller releases the link.
     */
    fun decide(button: IO.WatchButton?, automatic: Boolean, kindKnown: Boolean = true, framesSeen: Int = 0): Decision {
        if (button == null && !kindKnown) {
            return Decision(
                false,
                log = if (framesSeen > 0) "The watch answered slowly on this link ($framesSeen frames, no kind answer, no button info); released, no popup"
                else "The watch answered nothing on this link (no kind answer, no button info); released, no popup",
            )
        }
        val problem =
            when (button) {
                null -> "Timed out waiting for button info from the watch"
                IO.WatchButton.INVALID -> "Received invalid button info from the watch"
                else -> return Decision(true)
            }
        return if (automatic) {
            Decision(true, log = "$problem (automatic reconnect, carrying on)")
        } else {
            Decision(false, error = problem)
        }
    }
}
