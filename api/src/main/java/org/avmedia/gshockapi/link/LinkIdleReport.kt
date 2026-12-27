package org.avmedia.gshockapi.link

import java.util.Locale
import org.avmedia.gshockapi.io.LinkIdleShape

/**
 * The idle shape experiment of one link ([org.avmedia.gshockapi.io.TransferEndLink]): each idle shape asked, the watch's
 * next interval report after it, and each switch to the short interval. One summary line when the link ends, so links
 * with the default and with a set shape compare at a glance. A fake clock in the tests.
 */
class LinkIdleReport(private val giveUpMs: Long = LinkSwitchTimer.GIVE_UP_MS) {
    private data class Ask(val what: String, val shape: LinkIdleShape, val source: String, val atMs: Long, var report: String? = null)

    private val asks = mutableListOf<Ask>()
    private val switches = mutableListOf<LinkSwitchTimer.Switch>()
    private var pending: Ask? = null

    /** [shape] asked after the [what] at [nowMs]; [source] "default" or "set". */
    @Synchronized
    fun asked(what: String, shape: LinkIdleShape, source: String, nowMs: Long) {
        val ask = Ask(what, shape, source, nowMs)
        asks += ask
        pending = ask
    }

    private var fallbackUsed = false

    /** True once per link: the fallback ask on the watch's idle report may go out. */
    @Synchronized
    fun takeFallback(): Boolean = !fallbackUsed.also { fallbackUsed = true }

    /** True when a shape was asked at or after [sinceMs] on this link. */
    @Synchronized
    fun askedSince(sinceMs: Long): Boolean = asks.any { it.atMs >= sinceMs }

    /** A report of the link at [nowMs]: the line for the first report after an ask, else null. */
    @Synchronized
    fun reported(nowMs: Long, intervalMs: Double, latency: Int, timeoutUnits: Int): String? {
        val ask = pending ?: return null
        pending = null
        if (nowMs - ask.atMs > giveUpMs) return null
        val report = String.format(Locale.US, "%.0f ms, latency %d, timeout %.1f s", intervalMs, latency, timeoutUnits / 100.0).replace(".0 s", " s")
        ask.report = report
        return String.format(Locale.US, "Link: the watch's next report after the idle shape ask (%s, %.1f s later): %s", ask.what, (nowMs - ask.atMs) / 1000.0, report)
    }

    /** A switch to the short interval ended ([LinkSwitchTimer]). */
    @Synchronized
    fun switched(switch: LinkSwitchTimer.Switch) {
        switches += switch
    }

    /**
     * The link ended: one line ("Link summary: 2 switches to the short interval (12.9 s from 390 ms latency 4, ...);
     * idle shape asked 1 time: after the LifeLog read 300 ms, latency 0, timeout 15 s (set), reported 300 ms, ..."),
     * and the counts start again for the next link. Null when nothing happened on the link.
     */
    @Synchronized
    fun ended(): String? {
        if (asks.isEmpty() && switches.isEmpty()) {
            fallbackUsed = false
            return null
        }
        val sw = if (switches.isEmpty()) "no switch to the short interval" else {
            val times = switches.joinToString(", ") { s ->
                val from = s.fromMs?.let { String.format(Locale.US, " from %.0f ms", it) + (s.fromLatency?.let { l -> " latency $l" } ?: "") } ?: ""
                String.format(Locale.US, "%.1f s", s.tookMs / 1000.0) + from
            }
            "${switches.size} switch${if (switches.size == 1) "" else "es"} to the short interval ($times)"
        }
        val ask = if (asks.isEmpty()) "no idle shape asked" else
            "idle shape asked ${asks.size} time${if (asks.size == 1) "" else "s"}: " + asks.joinToString("; ") {
                "after the ${it.what} ${it.shape.text()} (${it.source}), reported ${it.report ?: "nothing"}"
            }
        asks.clear()
        switches.clear()
        pending = null
        fallbackUsed = false
        return "Link summary: $sw; $ask"
    }
}
