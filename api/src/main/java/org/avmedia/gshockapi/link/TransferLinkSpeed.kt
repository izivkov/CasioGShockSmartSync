package org.avmedia.gshockapi.link

import org.avmedia.gshockapi.casio.ConnectionKeepAlive

/**
 * The short connection interval for a transfer on one link. The phone asks for its high priority when a read starts
 * and again when its transfer starts, after any wait for the link: the watch's own short request comes later (0.1.210
 * without the ask: LifeLog reads of 31 to 34 s, 24 s with it). Nothing is taken back: after the close sequence the watch
 * returns to its long interval (390 ms) by itself within 0.5 s, so the power-saving ask of up to 0.1.208 stays gone.
 */
class TransferLinkSpeed internal constructor(
    private val gatt: () -> LinkGatt,
    private val log: (String) -> Unit = { ConnectionKeepAlive.log(it) },
) {
    /** Asks for the short interval now, also when the link reports it already (the watch may go back by itself any time). */
    fun ask(what: String): Boolean {
        val now = gatt().connectionIntervalMs()
        val latency = gatt().connectionLatency()
        val ok = gatt().requestConnectionSpeed(fast = true)
        val state = text(now) + if (latency == null) "" else ", latency $latency"
        log(if (ok) "Link: short interval asked for the $what (now $state)" else "Link: the short interval could not be asked for the $what (now $state)")
        return ok
    }

    /** One line with the interval and latency the phone last reported, e.g. "Link at the LifeLog read: 390 ms, latency 4". */
    fun note(what: String) {
        val now = gatt().connectionIntervalMs()
        val latency = gatt().connectionLatency()
        log("Link at the $what: " + text(now) + if (latency == null) "" else ", latency $latency")
    }

    private fun text(ms: Double?): String = if (ms == null) "interval unknown" else "%.0f ms".format(java.util.Locale.ROOT, ms)

    companion object {
        /** At or below this the link counts as short: the watch's own short interval is 30 ms, the phone's "balanced" up to 50 ms. */
        const val SHORT_MS = 50.0
    }
}
