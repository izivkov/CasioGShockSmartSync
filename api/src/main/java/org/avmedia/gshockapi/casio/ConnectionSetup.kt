package org.avmedia.gshockapi.casio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
 * Never answers a frame it did not ask for.
 */
object ConnectionSetup {
    private enum class Step { IDLE, WAIT_KIND, WAIT_11, WAIT_3B, WAIT_3A, WAIT_23, WAIT_39, DONE }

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
    private var selfConnect = false
    private var condition: List<Int> = emptyList()

    @Volatile private var step = Step.IDLE
    private var reconnectKind = false
    private var workoutsOffered = false

    /** Called once per connection with the first `0x28` answer after the setup; the workout download starts from it. */
    @Volatile var afterSetup: (List<Int>) -> Unit = { org.avmedia.gshockapi.io.H5600WorkoutIO.onSetupDone(it) }

    /** Set by the transfer code: while a LifeLog transfer runs the setup does not start. */
    @Volatile var busy: () -> Boolean = { org.avmedia.gshockapi.io.H5600HealthIO.isActive || org.avmedia.gshockapi.io.H5600WorkoutIO.isActive }

    /**
     * The end of the setup, run on every connection (kind 14 included): the time and the DST values.
     * The default hands them to the library's own time setter. [then] runs once the write ended (written or failed):
     * the setup's `0x28` read after the time.
     */
    @Volatile var timeWriter: (then: () -> Unit) -> Unit = { then ->
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching { org.avmedia.gshockapi.io.TimeIO.set() }
                    .onFailure { ConnectionKeepAlive.log("time write failed: ${it.message}") }
            } finally {
                runCatching { then() }
            }
        }
    }

    /** The `0x10` answer held back because a transfer was active; run by [onTransferEnded]. */
    @Volatile private var deferredKind: String? = null

    /** Counts the link drops, so a wait for `47 01` knows that its link is gone. */
    @Volatile private var linkLosses = 0

    /** The link dropped (the watch reconnects by itself, no `connect()`): the next `0x10` answer starts a new setup. */
    fun onLinkLost() {
        linkLosses++
        reset()
    }

    /**
     * A LifeLog or workout transfer ended: run the setup that was deferred while it was active.
     * Chosen over running the setup first: the transfer already holds the exchange lock when the `0x10` answer arrives.
     */
    fun onTransferEnded() {
        val data = deferredKind ?: return
        if (busy()) return
        deferredKind = null
        ConnectionKeepAlive.log("transfer ended: deferred setup starts")
        onKind(data)
    }

    /** The kind of the last `0x10` answer of this link, noted before anything is deferred or skipped. */
    @Volatile var lastKind: Int? = null

    /** True when the watch connected itself (kind 13 or 14): nobody pressed a button. */
    fun isAutomaticConnect(): Boolean = lastKind in SELF_CONNECT_KINDS

    /** True while the setup's own steps wait for the watch's answers (it started and is not done). */
    fun isRunning(): Boolean =
        when (step) {
            Step.WAIT_11, Step.WAIT_3B, Step.WAIT_3A, Step.WAIT_23, Step.WAIT_39 -> true
            else -> false
        }

    /**
     * Waits (at most [timeoutMs]) until the setup is not running, so a LifeLog transfer or a settings read does not queue its own
     * requests in front of the setup's and take the answers it waits for (then the setup gets none of its answers).
     * Returns true when the setup is idle, false when it still ran at the timeout (the caller goes on and the log says so).
     */
    suspend fun awaitIdle(
        timeoutMs: Long = SETUP_WAIT_MS,
        pollMs: Long = 100,
    ): Boolean {
        if (!isRunning()) return true
        ConnectionKeepAlive.log("waiting for the connection setup ($step) before starting")
        val done =
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                while (isRunning()) kotlinx.coroutines.delay(pollMs)
                true
            } ?: false
        if (!done) ConnectionKeepAlive.log("connection setup still at $step after ${timeoutMs / 1000} s, going on")
        return done
    }

    /** Codes whose answers the setup (or the button info read) reacts to: a settings read of them must not swallow the answer. */
    val WATCHED_CODES: Set<Int> = setOf(CODE_KIND, CODE_BLE, CODE_3A, CODE_3B, CODE_NAME, CODE_CONDITION, CODE_TIME_MANAGER)

    const val SETUP_WAIT_MS = 20_000L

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
    suspend fun awaitWatchSetup(timeoutMs: Long = watchSetupWaitMs): Boolean = awaitWatchSetupResult(timeoutMs) == SetupWait.DONE

    /** How a wait for the watch's setup ended. */
    enum class SetupWait { DONE, LINK_GONE, TIMED_OUT }

    /** [awaitWatchSetup], and why it ended: a link that drops while the wait runs ends it at once ([SetupWait.LINK_GONE]). */
    suspend fun awaitWatchSetupResult(timeoutMs: Long = watchSetupWaitMs): SetupWait {
        val losses = linkLosses
        awaitIdle()
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs.milliseconds) {
            var result: SetupWait? = null
            while (result == null) {
                result =
                    when {
                        linkLosses != losses -> SetupWait.LINK_GONE
                        watchSetupDone -> SetupWait.DONE
                        else -> null
                    }
                if (result == null) kotlinx.coroutines.delay(100.milliseconds)
            }
            result
        } ?: SetupWait.TIMED_OUT
    }

    /** `47 01` came (called by [ConnectionKeepAlive.onSetup]). */
    fun onWatchSetupDone() {
        watchSetupDone = true
    }

    fun reset() {
        watchSetupDone = false
        lastKind = null
        org.avmedia.gshockapi.io.ButtonPressedIO.forgetAnswer()
        deferredKind = null
        step = Step.WAIT_KIND
        reconnectKind = false
        workoutsOffered = false
        selfConnect = false
        condition = emptyList()
    }

    private fun bytes(data: String): List<Int> = runCatching { Utils.toIntArray(data) }.getOrDefault(emptyList())

    /** The `0x10` answer: byte index 7 after the code is the kind of connection. Starts the run. */
    fun onKind(data: String) {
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
        reconnectKind = kind in ALWAYS_CONNECT_KINDS
        selfConnect = kind in SELF_CONNECT_KINDS
        ConnectionKeepAlive.log("Connection kind $kind: setup starts")
        if (selfConnect) {
            // No 0x11 (it holds the link-end flag), no 0x3A, no 0x3B.
            ConnectionKeepAlive.log("kind $kind: 0x11, 0x3A and 0x3B are not written")
            nextName()
            return
        }
        step = Step.WAIT_11
        ConnectionKeepAlive.writer.request(CODE_BLE)
    }

    /**
     * The value written back after reading [code]: `0x11` with bit 2 of value index 4 cleared, `0x3A` with value index 7 and 8 set
     * to `DC 05`, every other value as read. Used by the connection setup and by the LifeLog setup, so both write the same bytes.
     */
    fun writeBackValue(
        code: Int,
        reply: ByteArray,
    ): ByteArray {
        val b = reply.copyOf()
        if (code == CODE_BLE && b.size >= 6) b[5] = (b[5].toInt() and 0x04.inv()).toByte()
        if (code == CODE_3A && b.size >= 10) {
            b[8] = 0xDC.toByte()
            b[9] = 0x05
        }
        return b
    }

    fun onBle(data: String) {
        if (step != Step.WAIT_11) return
        val b = bytes(data)
        if (b.size < 6 || b[0] != CODE_BLE) return
        ConnectionKeepAlive.writer.writeAllFeatures(writeBackValue(CODE_BLE, b.map { it.toByte() }.toByteArray()))
        ConnectionKeepAlive.log("0x11 written with bit 2 of byte 4 cleared")
        if (reconnectKind) {
            step = Step.WAIT_3B
            ConnectionKeepAlive.writer.request(CODE_3B)
        } else {
            nextName()
        }
    }

    /** Every kind: read the watch name and write it back, on every connection. */
    private fun nextName() {
        step = Step.WAIT_23
        ConnectionKeepAlive.writer.request(CODE_NAME)
    }

    fun on23(data: String) {
        if (step != Step.WAIT_23) return
        val b = bytes(data)
        if (b.firstOrNull() != CODE_NAME) return
        ConnectionKeepAlive.writer.writeAllFeatures(b.map { it.toByte() }.toByteArray())
        ConnectionKeepAlive.log("0x23 name written back")
        if (selfConnect) {
            step = Step.WAIT_39
            for (code in listOf(0x26, CODE_CONDITION, 0x20, CODE_CONDITION, CODE_TIME_MANAGER)) {
                ConnectionKeepAlive.writer.request(code)
            }
            ConnectionKeepAlive.log("read 0x26, 0x28, 0x20, 0x28, 0x39; waiting for the 0x39 value")
            return
        }
        step = Step.DONE
        if (reconnectKind) {
            ConnectionKeepAlive.writer.request(CODE_DEVICE_INFO)
            ConnectionKeepAlive.log("0x26 requested")
        }
        ConnectionKeepAlive.writer.request(CODE_CONDITION)
        ConnectionKeepAlive.log("0x28 watch condition requested")
        timeStep()
        ConnectionKeepAlive.log("time and DST write started")
    }

    /**
     * The time step of the watch's own app, at the end of the setup and on `39 02`: the leap seconds (`0x25`), the time
     * (read `0x1D`, write the DST values, write `0x09`), then `0x28` once the time write ended.
     */
    private fun timeStep() {
        ConnectionKeepAlive.writer.writeAllFeatures(LEAP_SECONDS.copyOf())
        ConnectionKeepAlive.log("0x25 leap seconds written: " + LEAP_SECONDS.joinToString(" ") { "%02X".format(it) })
        timeWriter {
            ConnectionKeepAlive.writer.request(CODE_CONDITION)
            ConnectionKeepAlive.log("0x28 watch condition requested after the time write")
        }
    }

    fun on3b(data: String) {
        if (step != Step.WAIT_3B) return
        val b = bytes(data)
        if (b.firstOrNull() != CODE_3B) return
        ConnectionKeepAlive.writer.writeAllFeatures(b.map { it.toByte() }.toByteArray())
        ConnectionKeepAlive.log("0x3B written back unchanged")
        step = Step.WAIT_3A
        ConnectionKeepAlive.writer.request(CODE_3A)
    }

    fun on3a(data: String) {
        if (step != Step.WAIT_3A) return
        val b = bytes(data)
        if (b.size < 10 || b[0] != CODE_3A) return
        ConnectionKeepAlive.writer.writeAllFeatures(writeBackValue(CODE_3A, b.map { it.toByte() }.toByteArray()))
        ConnectionKeepAlive.log("0x3A written with bytes 7 and 8 set to DC 05")
        nextName()
    }

    /** The `0x28` answer: kept for the `0x39` decision; "index 7" counts after the code, like `0x10` and `0x11`. */
    fun on28(data: String) {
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

    private fun timeChangeAllowed(): Boolean {
        val v = condition.getOrNull(8) ?: return true.also { ConnectionKeepAlive.log("0x28 unknown: time change taken as allowed") }
        return v and 0x04 == 0
    }

    private fun timeUpdate() {
        timeStep()
        ConnectionKeepAlive.log("time update: time and DST write started")
    }

    /** The watch's `39` value (read at setup, and whenever it notifies again). Kinds 13 and 14 only. */
    fun on39(data: String) {
        if (!selfConnect || busy()) return
        val value = bytes(data).getOrNull(1) ?: return
        ConnectionKeepAlive.log("39 %02X received".format(value))
        when (value) {
            0 -> if (timeChangeAllowed()) answer(3) else answer(5)
            2 -> timeUpdate().also { step = Step.DONE }
            4 -> answer(4) // time zone, DST and home city are taken as equal: nothing to do
            5 -> ConnectionKeepAlive.log("39 05: the watch aborted (ignored)")
            else -> ConnectionKeepAlive.log("39 %02X: not handled".format(value))
        }
    }

    private fun answer(value: Int) {
        ConnectionKeepAlive.writer.writeAllFeatures(byteArrayOf(CODE_TIME_MANAGER.toByte(), value.toByte()))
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
