package org.avmedia.gshockapi.casio

import kotlinx.coroutines.launch
import org.avmedia.gshockapi.utils.Utils
import kotlin.time.Duration.Companion.milliseconds

/**
 * The cheap, proven part of the per-connection setup the DW-H5600 family expects:
 * read `0x11` and write it back with byte index 4 bit 2 cleared; on a reconnect of the always-connect kind (9 or 10)
 * also read `0x3B` and write it back unchanged, then read `0x3A` and write it back with bytes index 7 and 8 set to
 * `DC 05`. The "settings data for this kind of connection" step is not traced and is left out.
 * The end of the setup on kinds 0, 1, 9 and 10 (9 and 10 read `0x26` first), as the watch's own app: read `0x28`, then
 * the time step: write `0x25` (leap seconds), the time (read `0x1D`, write the DST values, write `0x09`), then read
 * `0x28` again. The watch's own ask for the time (`39 02`) runs the same time step.
 *
 * Driven by the frames the watch sends; one run per connection ([reset] at the start of a connection).
 * Never answers a frame it did not ask for. One per link ([ConnectionContext]): its writes go through that link's
 * [ConnectionKeepAlive.writer]; its hooks are no-ops until the link's owner sets them.
 */
class ConnectionSetup internal constructor(private val keepAlive: ConnectionKeepAlive) {
    companion object {
        /** Codes whose answers the setup (or the button info read) reacts to: a settings read of them must not swallow the answer. */
        val WATCHED_CODES: Set<Int> = setOf(CODE_KIND, CODE_BLE, CODE_3A, CODE_3B, CODE_NAME, CODE_CONDITION, CODE_TIME_MANAGER)

        const val SETUP_WAIT_MS = 20_000L

        /** How long the setup waits for the link's first `0x28` ([ConnectionSetup.firstConditionWaitMs]). */
        const val FIRST_CONDITION_WAIT_MS = 1_500L

        /** How long a setup held for a known busy watch waits for its `0x28` answer before it reads it once more ([ConnectionSetup.heldRereadMs]). */
        const val HELD_REREAD_MS = 5_000L

        /**
         * How long one step of the setup waits for the watch's answer before the setup ends on that link
         * ([ConnectionSetup.stepTimeoutMs]). Well above a read's 10 s and the `39 03` to `39 02` wait (about 13 s seen).
         */
        const val STEP_TIMEOUT_MS = 60_000L

        /** A held setup ([heldKind]) and the `0x28` [c]: true clear (it starts), false still set, null not an `0x28`. Pure. */
        internal fun heldSetupAfter(c: List<Int>): Boolean? {
            if (c.firstOrNull() != CODE_CONDITION) return null
            val b8 = c.getOrNull(org.avmedia.gshockapi.io.WatchCondition.CHANGE_POSITION) ?: return null
            return b8 and org.avmedia.gshockapi.io.WatchCondition.NO_CHANGE == 0
        }


        /** The single-watch link's [isAutomaticConnect], for the current apps. New code asks its link's setup. */
        @Deprecated("Single-watch: ask the link's own setup (link.connection.setup)")
        fun isAutomaticConnect(): Boolean = WatchLink.connection.setup.isAutomaticConnect()

        /** The single-watch link's [watchSetupDone], for the current apps. New code asks its link's setup. */
        @Deprecated("Single-watch: ask the link's own setup (link.connection.setup)")
        val watchSetupDone: Boolean get() = WatchLink.connection.setup.watchSetupDone

        /**
         * The value written back after reading [code]: `0x11` with bit 2 of value index 4 cleared, `0x3A` with value index 7 and 8 set
         * to `DC 05`, every other value as read. Used by the connection setup and by the LifeLog setup, so both write the same bytes.
         */
        fun writeBackValue(code: Int, reply: ByteArray): ByteArray {
            val b = reply.copyOf()
            if (code == CODE_BLE && b.size >= 6) b[5] = (b[5].toInt() and 0x04.inv()).toByte()
            if (code == CODE_3A && b.size >= 10) {
                b[8] = 0xDC.toByte()
                b[9] = 0x05
            }
            return b
        }

        private const val CODE_KIND = 0x10
        private const val CODE_BLE = 0x11
        private const val CODE_3A = 0x3A
        private const val CODE_3B = 0x3B
        private const val CODE_NAME = 0x23
        private const val CODE_CONDITION = 0x28
        private const val CODE_TIME_MANAGER = 0x39
        private const val CODE_DEVICE_INFO = 0x26

        /** The leap seconds the watch's own app writes before the time: 18 s now, 18 s at the next change, from 2017-01-01. */
        val LEAP_SECONDS: ByteArray = byteArrayOf(0x25, 0x18, 0x18, 0x17, 0x20, 0x01, 0x01)
        private val ALWAYS_CONNECT_KINDS = setOf(9, 10)

        /** 13: the watch connected itself after sleep, 14: after a link loss. The setup on these kinds: no 0x11, 0x3A, 0x3B; the 0x39 exchange. */
        private val SELF_CONNECT_KINDS = setOf(13, 14)
    }

    /** ENDED: the step watchdog ([stepTimeoutMs]) ended a setup that did not finish; no workout offer follows it. */
    private enum class Step { IDLE, WAIT_KIND, WAIT_FIRST_28, WAIT_11, WAIT_3B, WAIT_3A, WAIT_23, WAIT_39, DONE, ENDED }

    private var selfConnect = false
    private var condition: List<Int> = emptyList()

    /** Counts the setup's moves (a new step, a `39` value): the step watchdog ([stepTimeoutMs]) sees whether it moved. */
    @Volatile private var moves = 0

    @Volatile private var step = Step.IDLE
        set(value) {
            field = value
            moves++
        }
    private var reconnectKind = false
    private var workoutsOffered = false

    /** Called once per connection with the first `0x28` answer after the setup; the workout download starts from it. */
    @Volatile var afterSetup: (List<Int>) -> Unit = {}

    /** Set by the transfer code: while a LifeLog transfer runs the setup does not start. */
    @Volatile var busy: () -> Boolean = { false }

    /** The end of the setup, run on every connection (kind 14 included): the time and the DST values. */
    @Volatile var timeWriter: (then: () -> Unit) -> Unit = { it() }

    /** Whether the end of a setup without the `0x39` exchange writes the time ([org.avmedia.gshockapi.casio.TimeAtSetup.decide] with this link's key). */
    @Volatile var timeAtSetup: (kind: Int?) -> Boolean = { true }

    /** Whether the time goes when the watch asks itself (`39 02`): [org.avmedia.gshockapi.casio.TimeAtSetup.watchAsks] with this link's key. */
    @Volatile var timeWhenAsked: (live: Boolean) -> Boolean = { true }

    /**
     * Whether the watch was busy when its link came (in a measurement or exercise screen, or busy with reason 4, as the
     * link's owner last knew it): the setup's writes then wait until an `0x28` with b8 bit 04 clear comes ([heldKind]).
     */
    @Volatile var watchBusy: () -> Boolean = { false }

    /**
     * The verdict on an `0x28` [frame] (code byte first) for a held setup: whether the watch is still busy. The link's
     * owner gives its own ([org.avmedia.gshockapi.io.WatchQuiet.busyAfter]), so a bit it let go (its safety net) starts
     * the setup; without one the bit itself.
     */
    @Volatile var busyAfter: (frame: ByteArray) -> Boolean = { org.avmedia.gshockapi.io.WatchCondition.noChange(it) == true }

    /** Guards the held setup ([heldKind], [step] while held) between the link's frames, the timers and the hold's end. */
    private val lock = Any()

    /** The timer of the first `0x28` wait and the one of the re-read of a known busy watch; cancelled by an answer and by [reset]. */
    private var firstTimer: kotlinx.coroutines.Job? = null
    private var rereadTimer: kotlinx.coroutines.Job? = null

    /** The `0x28` answers a held setup got on this link (the re-read goes only when none came). */
    private var heldAnswers = 0

    /** How long a setup held for a known busy watch waits for its `0x28` answer before it reads it once more. A test seam. */
    @Volatile var heldRereadMs: Long = HELD_REREAD_MS

    /** The `0x10` answer whose setup waits for a clear `0x28` ([watchBusy], or the first `0x28` of the link); run by [on28]. */
    @Volatile private var heldKind: String? = null

    /**
     * How long the setup waits for the link's first `0x28` before it starts anyway (a watch that does not answer it then).
     * A test seam.
     */
    @Volatile var firstConditionWaitMs: Long = FIRST_CONDITION_WAIT_MS

    /**
     * How long one step may wait for its answer ([STEP_TIMEOUT_MS]). A read that timed out or was refused, or an answer
     * too short for its step, left the setup at that step for the whole link: no time write, and every settings read
     * and transfer waited 20 s for it first. A test seam.
     */
    @Volatile var stepTimeoutMs: Long = STEP_TIMEOUT_MS

    private var stepTimer: kotlinx.coroutines.Job? = null

    private val timers = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    /** Run at every [reset]: what else the link's owner forgets with the setup (the single-watch button answer). */
    @Volatile var onReset: () -> Unit = {}

    /** The `0x10` answer held back because a transfer was active; run by [onTransferEnded]. */
    @Volatile private var deferredKind: String? = null

    /** The link dropped (the watch reconnects by itself, no `connect()`): the next `0x10` answer starts a new setup. */
    fun onLinkLost() = reset()

    /** Counts the links: [reset] starts a new one, so a wait that sees another number knows its link is gone. */
    @Volatile var linkNumber = 0
        private set

    /**
     * Runs [block] only while the link is still number [number], and holds the next link's start off until it returned
     * ([reset] waits for it): what [block] takes belongs to that link, never to one that came after it. False: another
     * link, or none, by now; [block] did not run. Keep [block] short, it runs under the setup's lock.
     */
    internal fun ifOnLink(number: Int, block: () -> Unit): Boolean = synchronized(lock) {
        if (linkNumber != number) return@synchronized false
        block()
        true
    }

    /** The frames the watch sent on this link (any characteristic): an init that got no `0x10` still knows it answered. */
    @Volatile var framesThisLink = 0
        private set

    fun onFrame() { framesThisLink++ }

    /** How [awaitWatchSetupResult] ended. */
    enum class SetupWait { READY, TIMED_OUT, LINK_GONE }

    /**
     * A LifeLog or workout transfer ended: run the setup that was deferred while it was active.
     * Chosen over running the setup first: the transfer already holds the exchange lock when the `0x10` answer arrives.
     */
    fun onTransferEnded(): Unit = synchronized(lock) {
        if (busy()) return
        val data = deferredKind
        if (data != null) {
            // The deferred setup reads `0x39` itself: a value held from before it is not answered twice.
            deferredKind = null
            deferredTime = null
            ConnectionKeepAlive.log("transfer ended: deferred setup starts")
            onKind(data)
            return
        }
        val time = deferredTime ?: return
        deferredTime = null
        ConnectionKeepAlive.log("transfer ended: the held 39 value is answered")
        on39(time, live = false)
    }

    /**
     * The last `39` value the watch sent while a transfer was active; answered by [onTransferEnded]. Only the last one
     * is kept: each value replaces the one before in the exchange. Before, it was dropped and the watch never got its time.
     */
    @Volatile private var deferredTime: String? = null

    /** The kind of the last `0x10` answer of this link, noted before anything is deferred or skipped. */
    @Volatile var lastKind: Int? = null

    /** True when the watch connected itself (kind 13 or 14): nobody pressed a button. */
    fun isAutomaticConnect(): Boolean = lastKind in SELF_CONNECT_KINDS

    /** True while the setup's own steps wait for the watch's answers (it started and is not done). */
    fun isRunning(): Boolean = when (step) {
        Step.WAIT_FIRST_28, Step.WAIT_11, Step.WAIT_3B, Step.WAIT_3A, Step.WAIT_23, Step.WAIT_39 -> true
        else -> false
    }

    /**
     * True once the setup of this link has ended: done, done after a deferral (a transfer) or a hold (a busy watch), or
     * ended by its step watchdog. False before the kind is known, while it waits, while deferred or held: "not running"
     * is true then too, so it is no sign that the setup is over.
     */
    fun isEnded(): Boolean = step == Step.DONE || step == Step.ENDED

    /**
     * Waits (at most [timeoutMs]) until the setup is not running, so a LifeLog transfer or a settings read does not queue its own
     * requests in front of the setup's and take the answers it waits for (then the setup gets none of its answers).
     * Returns true when the setup is idle, false when it still ran at the timeout (the caller goes on and the log says so).
     */
    suspend fun awaitIdle(timeoutMs: Long = SETUP_WAIT_MS, pollMs: Long = 100): Boolean {
        if (!isRunning()) return true
        val link = linkNumber
        ConnectionKeepAlive.log("waiting for the connection setup ($step) before starting")
        val done = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            // The link ended: its setup will not run on, the wait is over.
            while (isRunning() && linkNumber == link) kotlinx.coroutines.delay(pollMs)
            true
        } ?: false
        if (!done) ConnectionKeepAlive.log("connection setup still at $step after ${timeoutMs / 1000} s, going on")
        return done
    }

    /** How long a LifeLog read waits for `47 01` before it leaves this link alone; a test seam. */
    @Volatile var watchSetupWaitMs: Long = SETUP_WAIT_MS

    /** True once the watch sent `47 01` on this link: its setup is done and a LifeLog read needs no setup replay. */
    @Volatile var watchSetupDone = false
        private set

    /**
     * Before a LifeLog or workout transfer, on every kind of connection: our setup idle and the watch's `47 01` in. True when
     * both are so within [timeoutMs]; false: the transfer is left out on this link (a transfer started without `47 01` on a
     * first connection after pairing got no answer and the watch dropped the link). Waiting holds nothing: settings reads go on.
     */
    suspend fun awaitWatchSetup(timeoutMs: Long = watchSetupWaitMs): Boolean = awaitWatchSetupResult(timeoutMs) == SetupWait.READY

    /** [awaitWatchSetup], saying why it ended: [SetupWait.LINK_GONE] at once when the link ends meanwhile. */
    suspend fun awaitWatchSetupResult(timeoutMs: Long = watchSetupWaitMs): SetupWait {
        val link = linkNumber
        awaitIdle()
        if (linkNumber != link) return SetupWait.LINK_GONE
        if (watchSetupDone) return SetupWait.READY
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs.milliseconds) {
            while (!watchSetupDone && linkNumber == link) kotlinx.coroutines.delay(100.milliseconds)
            if (watchSetupDone && linkNumber == link) SetupWait.READY else SetupWait.LINK_GONE
        } ?: SetupWait.TIMED_OUT
    }

    /** `47 01` came (called by this link's [ConnectionKeepAlive.onSetup]). */
    fun onWatchSetupDone() {
        watchSetupDone = true
        val link = linkNumber
        runCatching { onSetupOver(link) }
    }

    /**
     * Run with the link number ([linkNumber]) when the setup of that link is over: `47 01` came, the setup is done on a
     * kind the watch sends no `47 01` on (a link the phone made: kinds 0, 1, 9 and 10), or the step watchdog ended it.
     * The link's hold of the short interval for the setup ends here ([org.avmedia.gshockapi.link.WatchLink.onGattReady]).
     */
    @Volatile var onSetupOver: (link: Int) -> Unit = {}

    fun reset() = synchronized(lock) {
        firstTimer?.cancel()
        rereadTimer?.cancel()
        stepTimer?.cancel()
        firstTimer = null
        rereadTimer = null
        stepTimer = null
        heldAnswers = 0
        linkNumber++
        framesThisLink = 0
        watchSetupDone = false
        lastKind = null
        runCatching { onReset() }
        deferredKind = null
        deferredTime = null
        heldKind = null
        step = Step.WAIT_KIND
        reconnectKind = false
        workoutsOffered = false
        selfConnect = false
        condition = emptyList()
    }

    private fun bytes(data: String): List<Int> = runCatching { Utils.toIntArray(data) }.getOrDefault(emptyList())

    /** The `0x10` answer: byte index 7 after the code is the kind of connection. Starts the run. */
    fun onKind(data: String): Unit = synchronized(lock) {
        bytes(data).getOrNull(8)?.let { lastKind = it }
        if (step != Step.WAIT_KIND) {
            ConnectionKeepAlive.log("Connection kind answer: setup skipped, already $step")
            return
        }
        if (busy()) {
            deferredKind = data
            ConnectionKeepAlive.log("Connection kind answer: setup deferred, a transfer is active")
            return
        }
        val b = bytes(data)
        val kind = b.getOrNull(8) ?: return
        heldKind = data
        val link = linkNumber
        if (runCatching { watchBusy() }.getOrDefault(false)) {
            // No 0x11, 0x23 or other write into a busy watch: only its 0x28 is read, the setup runs once it is clear.
            // Asking may have ended the hold (the app's safety net) and started the setup already ([onHoldEnded]).
            if (heldKind == null) return
            ConnectionKeepAlive.log("Connection kind $kind: the watch was busy (0x28 b8 bit 04 or reason 4) when its link ended; setup writes wait, only 0x28 is read")
            keepAlive.writer.request(CODE_CONDITION)
            val answers = heldAnswers
            // A lost answer would leave the setup waiting for the next check of the app (minutes): read it once more.
            rereadTimer?.cancel()
            rereadTimer = timers.launch {
                kotlinx.coroutines.delay(heldRereadMs)
                synchronized(lock) {
                    if (linkNumber != link || heldKind == null || step != Step.WAIT_KIND || heldAnswers != answers) return@launch
                    ConnectionKeepAlive.log("no 0x28 answer in $heldRereadMs ms while the setup is held: 0x28 read once more")
                    keepAlive.writer.request(CODE_CONDITION)
                }
            }
            return
        }
        // Asking may have ended the hold (the app's safety net) and started the setup already ([onHoldEnded]).
        if (heldKind == null) return
        // Not known busy: the link's first 0x28 still comes before any write, so a watch that went into a measurement
        // screen meanwhile gets none ([on28]). Without an answer in time the setup starts as before.
        step = Step.WAIT_FIRST_28
        ConnectionKeepAlive.log("Connection kind $kind: 0x28 read first, the setup starts from its answer")
        keepAlive.writer.request(CODE_CONDITION)
        firstTimer?.cancel()
        firstTimer = timers.launch {
            kotlinx.coroutines.delay(firstConditionWaitMs)
            synchronized(lock) {
                if (linkNumber != link || step != Step.WAIT_FIRST_28) return@launch
                val held = heldKind ?: return@launch
                startHeld(held, "no 0x28 answer in ${firstConditionWaitMs} ms: the connection setup starts")
            }
        }
    }

    /**
     * The held setup [held] may start ([why] for the log): it starts now, or, while a transfer is active ([busy]), it
     * waits for the transfer's end as a deferred one ([onTransferEnded]). Called with [lock] held.
     */
    private fun startHeld(held: String, why: String) {
        heldKind = null
        if (runCatching { busy() }.getOrDefault(false)) {
            deferredKind = held
            step = Step.WAIT_KIND
            ConnectionKeepAlive.log("$why; a transfer is active: it starts when the transfer ends")
            return
        }
        ConnectionKeepAlive.log(why)
        bytes(held).getOrNull(8)?.let { startSetup(it) }
    }

    /**
     * The link's owner ended its hold of this watch (a clear `0x28`, or its safety net let a bit go that stays set): a
     * setup held for it starts now ([startHeld]). Nothing when no setup is held or the watch is still held.
     */
    fun onHoldEnded() = synchronized(lock) {
        val held = heldKind ?: return@synchronized
        if (runCatching { watchBusy() }.getOrDefault(false)) return@synchronized
        firstTimer?.cancel()
        rereadTimer?.cancel()
        startHeld(held, "the watch's hold ended: the held connection setup starts")
    }

    /**
     * Ends the setup of this link when a step got no answer for [stepTimeoutMs] (it does not move): the rest of the
     * setup is left out on this link (no write-back, no workout offer) and reads no longer wait for it; only the time
     * step runs, when the app allows it ([timeAtSetup]). Started with the setup.
     */
    private fun watchSteps() {
        stepTimer?.cancel()
        val link = linkNumber
        stepTimer = timers.launch {
            while (true) {
                val seen = moves
                kotlinx.coroutines.delay(stepTimeoutMs)
                synchronized(lock) {
                    if (linkNumber != link || !isRunning() || step == Step.WAIT_FIRST_28) return@launch
                    if (moves == seen) {
                        val at = step
                        // Not DONE: a half-set-up link gets no workout offer ([afterSetup]).
                        step = Step.ENDED
                        ConnectionKeepAlive.log("connection setup ended at $at: no answer in ${stepTimeoutMs / 1000} s; the rest of the setup is left out on this link")
                        runCatching { onSetupOver(link) }
                        // The time still goes, as at the end of a setup, when the app allows it now (its night rule).
                        if (runCatching { timeAtSetup(lastKind) }.getOrDefault(true)) {
                            timeStep()
                            ConnectionKeepAlive.log("time and DST write started after the ended setup")
                        } else ConnectionKeepAlive.log("time not written after the ended setup (kind ${lastKind ?: "?"})")
                        return@launch
                    }
                }
            }
        }
    }

    /** The setup of a link of [kind], from its first step. */
    private fun startSetup(kind: Int) {
        watchSteps()
        reconnectKind = kind in ALWAYS_CONNECT_KINDS
        selfConnect = kind in SELF_CONNECT_KINDS
        // A self-connecting kind writes no 0x11 (it holds the link-end flag), no 0x3A, no 0x3B.
        ConnectionKeepAlive.log("Connection kind $kind: setup starts" + if (selfConnect) ", 0x11, 0x3A and 0x3B are not written" else "")
        if (selfConnect) {
            nextName()
            return
        }
        step = Step.WAIT_11
        keepAlive.writer.request(CODE_BLE)
    }

    fun onBle(data: String): Unit = synchronized(lock) {
        if (step != Step.WAIT_11) return
        val b = bytes(data)
        if (b.size < 6 || b[0] != CODE_BLE) return
        keepAlive.writer.writeAllFeatures(writeBackValue(CODE_BLE, b.map { it.toByte() }.toByteArray()))
        ConnectionKeepAlive.log("0x11 written with bit 2 of byte 4 cleared")
        if (reconnectKind) {
            step = Step.WAIT_3B
            keepAlive.writer.request(CODE_3B)
        } else {
            nextName()
        }
    }

    /** Every kind: read the watch name and write it back, on every connection. */
    private fun nextName() {
        step = Step.WAIT_23
        keepAlive.writer.request(CODE_NAME)
    }

    fun on23(data: String): Unit = synchronized(lock) {
        if (step != Step.WAIT_23) return
        val b = bytes(data)
        if (b.firstOrNull() != CODE_NAME) return
        keepAlive.writer.writeAllFeatures(b.map { it.toByte() }.toByteArray())
        ConnectionKeepAlive.log("0x23 name written back")
        if (selfConnect) {
            step = Step.WAIT_39
            for (code in listOf(0x26, CODE_CONDITION, 0x20, CODE_CONDITION, CODE_TIME_MANAGER)) {
                keepAlive.writer.request(code)
            }
            ConnectionKeepAlive.log("read 0x26, 0x28, 0x20, 0x28, 0x39; waiting for the 0x39 value")
            return
        }
        step = Step.DONE
        // A link the phone made gets no 47 01: its setup is over here (the time write holds the link on its own).
        val link = linkNumber
        runCatching { onSetupOver(link) }
        if (reconnectKind) {
            keepAlive.writer.request(CODE_DEVICE_INFO)
            ConnectionKeepAlive.log("0x26 requested")
        }
        keepAlive.writer.request(CODE_CONDITION)
        ConnectionKeepAlive.log("0x28 watch condition requested")
        if (runCatching { timeAtSetup(lastKind) }.getOrDefault(true)) {
            timeStep()
            ConnectionKeepAlive.log("time and DST write started")
        } else ConnectionKeepAlive.log("time not written at the setup (kind ${lastKind ?: "?"})")
    }

    /**
     * The time step of the watch's own app, at the end of the setup and on `39 02`: the leap seconds (`0x25`), the time
     * (read `0x1D`, write the DST values, write `0x09`), then `0x28` once the time write ended.
     */
    private fun timeStep() {
        keepAlive.writer.writeAllFeatures(LEAP_SECONDS.copyOf())
        ConnectionKeepAlive.log("0x25 leap seconds written: " + LEAP_SECONDS.joinToString(" ") { "%02X".format(it) })
        timeWriter {
            keepAlive.writer.request(CODE_CONDITION)
            ConnectionKeepAlive.log("0x28 watch condition requested after the time write")
        }
    }

    fun on3b(data: String): Unit = synchronized(lock) {
        if (step != Step.WAIT_3B) return
        val b = bytes(data)
        if (b.firstOrNull() != CODE_3B) return
        keepAlive.writer.writeAllFeatures(b.map { it.toByte() }.toByteArray())
        ConnectionKeepAlive.log("0x3B written back unchanged")
        step = Step.WAIT_3A
        keepAlive.writer.request(CODE_3A)
    }

    fun on3a(data: String): Unit = synchronized(lock) {
        if (step != Step.WAIT_3A) return
        val b = bytes(data)
        if (b.size < 10 || b[0] != CODE_3A) return
        keepAlive.writer.writeAllFeatures(writeBackValue(CODE_3A, b.map { it.toByte() }.toByteArray()))
        ConnectionKeepAlive.log("0x3A written with bytes 7 and 8 set to DC 05")
        nextName()
    }

    /** The `0x28` answer: kept for the `0x39` decision; "index 7" counts after the code, like `0x10` and `0x11`. */
    fun on28(data: String) {
        if (heldKind != null && onHeld28(bytes(data))) return
        if (step == Step.DONE && !workoutsOffered) {
            val c = bytes(data)
            if (c.firstOrNull() == CODE_CONDITION) {
                workoutsOffered = true
                afterSetup(c)
            }
        }
        if (!selfConnect) return
        condition = bytes(data)
        ConnectionKeepAlive.log("0x28 received: " + condition.take(12).joinToString(" ") { "%02X".format(it) })
    }

    /**
     * The `0x28` [c] while a setup is held: the link owner's verdict ([busyAfter]) and its hold ([watchBusy]) decide, not
     * the bit alone, so a bit its safety net let go does not hold the setup. True when [c] was taken as the held setup's answer.
     */
    private fun onHeld28(c: List<Int>): Boolean = synchronized(lock) {
        if (heldKind == null) return false
        val bit = heldSetupAfter(c) ?: return true
        val first = step == Step.WAIT_FIRST_28
        heldAnswers++
        firstTimer?.cancel()
        rereadTimer?.cancel()
        val frame = ByteArray(c.size) { c[it].toByte() }
        val still = runCatching { busyAfter(frame) }.getOrDefault(!bit) || runCatching { watchBusy() }.getOrDefault(false)
        // The verdict may have ended the hold and started the setup already ([onHoldEnded]).
        val held = heldKind ?: return true
        if (still) {
            // Held, not running: reads wait for a running setup, and only 0x28 is read while the watch is busy.
            step = Step.WAIT_KIND
            ConnectionKeepAlive.log(if (first) "0x28 b8 bit 04 set at the link: the connection setup waits for it to clear" else "0x28 b8 bit 04 still set: the connection setup still waits")
        } else {
            val why = if (bit) "0x28 b8 bit 04 clear" else "0x28 b8 bit 04 set but let go by the app (safety net)"
            startHeld(held, if (first) "$why: the connection setup starts" else "$why: the held connection setup starts")
        }
        return true
    }

    /** Whether the setup of this link waits for a clear `0x28` ([watchBusy]). */
    fun isHeld(): Boolean = heldKind != null

    private fun timeChangeAllowed(): Boolean {
        // b8 bit 0x04: the watch asks not to be changed now ([org.avmedia.gshockapi.io.WatchCondition.NO_CHANGE]).
        val v = condition.getOrNull(org.avmedia.gshockapi.io.WatchCondition.CHANGE_POSITION) ?: return true.also { ConnectionKeepAlive.log("0x28 unknown: time change taken as allowed") }
        return v and org.avmedia.gshockapi.io.WatchCondition.NO_CHANGE == 0
    }

    private fun timeUpdate() {
        timeStep()
        ConnectionKeepAlive.log("time update: time and DST write started")
    }

    /** The watch's `39` value (read at setup, and whenever it notifies again). Kinds 13 and 14 only. */
    fun on39(data: String) = on39(data, live = step == Step.DONE)

    private fun on39(data: String, live: Boolean) {
        if (!selfConnect) return
        val value = bytes(data).getOrNull(1) ?: return
        if (busy()) {
            deferredTime = data
            // An answer all the same: the step watchdog does not end the setup while it waits for the transfer.
            moves++
            ConnectionKeepAlive.log("39 %02X received during a transfer: answered when it ends".format(value))
            return
        }
        ConnectionKeepAlive.log("39 %02X received".format(value))
        moves++
        when (value) {
            0 -> if (timeChangeAllowed()) answer(3) else answer(5)
            2 -> {
                if (runCatching { timeWhenAsked(live) }.getOrDefault(true)) timeUpdate()
                else ConnectionKeepAlive.log("39 02: time not written (held by the app)")
                step = Step.DONE
            }
            4 -> answer(4) // time zone, DST and home city are taken as equal: nothing to do
            5 -> ConnectionKeepAlive.log("39 05: the watch aborted (ignored)")
            else -> ConnectionKeepAlive.log("39 %02X: not handled".format(value))
        }
    }

    private fun answer(value: Int) {
        keepAlive.writer.writeAllFeatures(byteArrayOf(CODE_TIME_MANAGER.toByte(), value.toByte()))
        ConnectionKeepAlive.log("39 %02X written".format(value))
        if (value != 3) {
            step = Step.DONE
            if (!workoutsOffered && condition.isNotEmpty()) {
                workoutsOffered = true
                afterSetup(condition)
            }
        }
    }
}
