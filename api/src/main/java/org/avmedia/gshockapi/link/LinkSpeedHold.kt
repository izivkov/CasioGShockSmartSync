package org.avmedia.gshockapi.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.avmedia.gshockapi.casio.ConnectionKeepAlive

/**
 * The short connection interval while work runs on one link (a time sync, settings reads and writes, a health read),
 * counted: the first holder asks the phone for its high priority, the last one lets go and, [graceMs] later with no new
 * holder, the link is let back. Back asks nothing: a power-saving ask (120 ms, latency 7 on Samsung) makes the next
 * short ask wait about 6 s, and the watch goes back to its own interval by itself. Never high while idle.
 *
 * Each held stretch is one sync: its reads, the reads that needed no request of their own (another reader's answer) and
 * its writes are counted, and at its end one line goes to the log and to [SyncReport.burstSink].
 */
class LinkSpeedHold internal constructor(
    private val gatt: () -> LinkGatt,
    private val scope: CoroutineScope,
    private val watch: () -> String = { "" },
    private val graceMs: Long = GRACE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { ConnectionKeepAlive.log(it) },
    /** Hears each stretch as it ends, with the names of all the work held in it (the link's idle shape ask). */
    private val onLetGo: (Burst, Set<String>) -> Unit = { _, _ -> },
) {
    /** One held stretch, as it ended. [durationMs]: from the first hold to the last release (the grace left out). */
    data class Burst(
        val watch: String,
        val what: String,
        val startedMs: Long,
        val durationMs: Long,
        val reads: Int,
        val saved: Int,
        val writes: Int,
        val intervalMs: Double?,
        /** Reads whose request went out but got no answer (the link ended under them, a refusal, no answer in time). */
        val failed: Int = 0,
    ) {
        /** "settings read: 9 reads (4 more answered without a request), 1 writes in 1.3 s; link 15 ms"; "0 reads (1 failed)" */
        fun summary(): String {
            val saving = listOfNotNull("$failed failed".takeIf { failed > 0 }, "$saved more answered without a request".takeIf { saved > 0 })
                .takeIf { it.isNotEmpty() }?.joinToString(", ", " (", ")").orEmpty()
            val link = if (intervalMs == null) "interval unknown" else String.format(java.util.Locale.US, "%.0f ms", intervalMs)
            return String.format(java.util.Locale.US, "%s: %d reads%s, %d writes in %.1f s; link %s", what, reads, saving, writes, durationMs / 1000.0, link)
        }

        fun text(): String = "Link sync ($what): " + summary().removePrefix("$what: ")
    }

    private var holders = 0
    private var releaser: Job? = null
    private var high = false
    private var askedAt = 0L

    /** The stretch that runs: counts, start, last release, what started it. */
    private var what = ""
    private var startedMs = 0L
    private var lastReleaseMs = 0L
    private var reads = 0
    private var saved = 0
    private var writes = 0
    private var failed = 0
    private val works = mutableSetOf<String>()

    /** The log's own split of a stretch ([CONNECTION_SETUP]): the part after the setup, its start and the counts at it. */
    private var logWhat: String? = null
    private var logStartedMs = 0L
    private var logBase = IntArray(4)

    /** Counts the held stretches: an answer kept during one is good for the rest of it ([sameStretch]). */
    @Volatile var stretch: Long = 0L
        private set

    /** The last stretch that ended, null before the first. */
    @Volatile var last: Burst? = null
        private set

    /** True while a holder runs or the grace after the last one has not passed. */
    val held: Boolean get() = synchronized(this) { high }

    /** True while the stretch numbered [n] still runs. */
    fun sameStretch(n: Long): Boolean = synchronized(this) { high && stretch == n }

    /** Runs [block] holding the short interval; [what] names the work in the log. */
    suspend fun <T> hold(what: String, block: suspend () -> T): T {
        acquire(what)
        try {
            return block()
        } finally {
            release()
        }
    }

    fun acquire(what: String) {
        val ask: Boolean
        var setupPart: Burst? = null
        synchronized(this) {
            // Other work in the grace after the connection setup's own hold: the setup's line ends here, so it counts only
            // its own steps (field emu477: page reads that came after it made "connection setup: 4 reads in 22.9 s").
            // Logging only: the stretch goes on as one (its answers, its number, its end and idle shape), and the link
            // stays short with no new ask; the rest of it is logged as its own line at its end.
            if (high && holders == 0 && logWhat == null && this.what == CONNECTION_SETUP && what != CONNECTION_SETUP) {
                setupPart = Burst(watch(), this.what, startedMs, (lastReleaseMs - startedMs).coerceAtLeast(0L), reads, saved, writes, gatt().connectionIntervalMs(), failed)
                logWhat = what
                logStartedMs = clock()
                logBase = intArrayOf(reads, saved, writes, failed)
            }
            holders++
            if (!high) works.clear()
            works += what
            releaser?.cancel()
            releaser = null
            if (!high) {
                high = true
                stretch++
                this.what = what
                startedMs = clock()
                reads = 0; saved = 0; writes = 0; failed = 0
                logWhat = null
                ask = true
            } else {
                // The watch may have gone back by itself meanwhile (it does about 6 s after a connection): asked again, not
                // more often than every [REASK_MS].
                val now = gatt().connectionIntervalMs()
                ask = now != null && now > TransferLinkSpeed.SHORT_MS && clock() - askedAt >= REASK_MS
            }
            if (ask) askedAt = clock()
        }
        setupPart?.let { report(it) }
        if (ask) {
            val now = gatt().connectionIntervalMs()
            val ok = gatt().requestConnectionSpeed(fast = true)
            log((if (ok) "Link: short interval asked for the $what" else "Link: the short interval could not be asked for the $what") + " (now ${text(now)})")
        }
    }

    fun release() {
        synchronized(this) {
            if (holders == 0) return
            holders--
            lastReleaseMs = clock()
            if (holders > 0) return
            releaser = scope.launch {
                delay(graceMs)
                letGo()
            }
        }
    }

    /** One settings read sent during the stretch. */
    fun onRead() = synchronized(this) { if (high) reads++ }

    /** One settings read answered without a request of its own (it joined the same request, or a fresh answer). */
    fun onSaved() = synchronized(this) { if (high) saved++ }

    /** A read counted by [onRead] that got no answer (the link ended under it, a refusal, no answer in time): failed, not a read. */
    fun onReadFailed() = synchronized(this) { if (high && reads > 0) { reads--; failed++ } }

    /** One write during the stretch. */
    fun onWrite() = synchronized(this) { if (high) writes++ }

    /**
     * A new link (its GATT is ready): a stretch of the last link ends here, logged but with no idle shape ask, and the
     * next [acquire] starts this link's own stretch. Work of the last link that still runs (a read or a time sync that
     * waited across the drop and goes on on this link) keeps its hold: it is carried into the new stretch and its
     * release counts there. Field 0.1.487: such reads held the last link's stretch, the new link's setup joined it and
     * the line said "connection setup: 0 reads in 73.0 s".
     */
    fun newLink() {
        var ended: Burst? = null
        synchronized(this) {
            releaser?.cancel()
            releaser = null
            if (high) {
                high = false
                val end = if (holders == 0 && lastReleaseMs >= startedMs) lastReleaseMs else clock()
                val burst = Burst(watch(), what, startedMs, (end - startedMs).coerceAtLeast(0L), reads, saved, writes, gatt().connectionIntervalMs(), failed)
                last = burst
                ended = logWhat?.let { w ->
                    Burst(burst.watch, w, logStartedMs, (end - logStartedMs).coerceAtLeast(0L), reads - logBase[0], saved - logBase[1],
                        writes - logBase[2], burst.intervalMs, failed - logBase[3])
                } ?: burst
                logWhat = null
            }
        }
        ended?.let {
            log("Link: the ${it.what} of the last link ends with it, at the new link")
            report(it)
        }
    }

    private fun letGo() {
        val burst: Burst
        val logged: Burst
        val worked: Set<String>
        synchronized(this) {
            if (holders > 0 || !high) return
            high = false
            releaser = null
            burst = Burst(watch(), what, startedMs, (lastReleaseMs - startedMs).coerceAtLeast(0L), reads, saved, writes, gatt().connectionIntervalMs(), failed)
            last = burst
            logged = logWhat?.let { w ->
                Burst(burst.watch, w, logStartedMs, (lastReleaseMs - logStartedMs).coerceAtLeast(0L), reads - logBase[0], saved - logBase[1],
                    writes - logBase[2], burst.intervalMs, failed - logBase[3])
            } ?: burst
            logWhat = null
            worked = works.toSet()
        }
        // No power-saving ask: on Samsung it gives 120 ms, latency 7, and the next short ask from there waits about 6 s
        // (6 events the watch is sure to hear) where the watch's own fast rhythm answers it in 0.2 s. The watch goes
        // back to its own interval by itself.
        log("Link: the watch keeps its own interval after the $what (now ${text(burst.intervalMs)}), nothing asked")
        report(logged)
        runCatching { onLetGo(burst, worked) }.onFailure { log("Link: the end of the $what could not be handled: ${it.message}") }
    }

    /** One stretch's line: the app words it in its own log when it hears it; the library's log has it otherwise. */
    private fun report(burst: Burst) {
        if (org.avmedia.gshockapi.log.SyncReport.burstSink == null) log(burst.text())
        org.avmedia.gshockapi.log.SyncReport.burst(burst)
    }

    private fun text(ms: Double?): String {
        if (ms == null) return "interval unknown"
        val latency = gatt().connectionLatency()
        return String.format(java.util.Locale.US, "%.0f ms", ms) + if (latency == null) "" else ", latency $latency"
    }

    companion object {
        /** How long the link stays short after the last holder, so back-to-back work does not flap it. */
        const val GRACE_MS = 2_000L

        /** The shortest time between two asks for the short interval within one stretch. */
        const val REASK_MS = 3_000L

        /** The name the connection setup holds the link under: its line counts only its own part of the stretch. */
        const val CONNECTION_SETUP = "connection setup"

        /** The name a LifeLog read holds the link under: its own end asks the idle shape. */
        const val LIFELOG_READ = "LifeLog read"
    }
}
