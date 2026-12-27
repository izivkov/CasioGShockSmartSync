package org.avmedia.gshockapi.link

import java.util.Locale

/**
 * How long the link took from a short-interval ask, made while it was long, to the first report of a short interval:
 * the wait the idle shape sets (about 6 x (latency + 1) x interval). Asks while one waits do not restart it. One per
 * connection; a fake clock in the tests.
 */
class LinkSwitchTimer(private val giveUpMs: Long = GIVE_UP_MS) {
    private var askedAt: Long? = null
    private var fromMs: Double? = null
    private var fromLatency: Int? = null

    /** One switch: how long it took and the idle link it started from. */
    data class Switch(val tookMs: Long, val fromMs: Double?, val fromLatency: Int?)

    /** The last switch [reported] ended, null before the first. */
    @Volatile var last: Switch? = null
        private set

    /** A short-interval ask at [nowMs], the link then at [intervalMs] with [latency] (null while not reported). */
    @Synchronized
    fun asked(nowMs: Long, intervalMs: Double?, latency: Int?) {
        val pending = askedAt
        if (pending != null && nowMs - pending <= giveUpMs) return
        askedAt = null
        if (intervalMs == null || intervalMs <= TransferLinkSpeed.SHORT_MS) return
        askedAt = nowMs
        fromMs = intervalMs
        fromLatency = latency
    }

    /** A report of [intervalMs] at [nowMs]: the line when it ends a wait, else null. */
    @Synchronized
    fun reported(nowMs: Long, intervalMs: Double): String? {
        val pending = askedAt ?: return null
        if (nowMs - pending > giveUpMs) {
            askedAt = null
            return null
        }
        if (intervalMs > TransferLinkSpeed.SHORT_MS) return null
        askedAt = null
        last = Switch(nowMs - pending, fromMs, fromLatency)
        val idle = fromMs?.let { String.format(Locale.US, "%.0f ms", it) } ?: "unknown"
        val latency = fromLatency?.let { ", latency $it" } ?: ""
        return String.format(Locale.US, "Link: switch to the short interval took %.1f s (idle was %s%s)", (nowMs - pending) / 1000.0, idle, latency)
    }

    /** The link dropped: no wait runs on. */
    @Synchronized
    fun reset() {
        askedAt = null
    }

    companion object {
        /** A wait longer than this is not a switch (the watch refused, or the link went another way). */
        const val GIVE_UP_MS = 60_000L
    }
}
