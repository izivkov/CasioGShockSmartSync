package org.avmedia.gshockapi.io

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.link.FailReason
import org.avmedia.gshockapi.link.JobOutcome
import org.avmedia.gshockapi.link.JobScope
import org.avmedia.gshockapi.model.StepCounterData
import org.avmedia.gshockapi.utils.Utils
import timber.log.Timber
import java.time.ZoneId
import kotlin.time.Duration.Companion.milliseconds

/**
 * Imperative shell for the DW-H5600 LifeLog transfer of one watch: one per link ([LinkTransfers]), so a read, its
 * outbox and a drop on one watch never touch another.
 *
 * Runs one transfer at a time on its [link], as one background job. Notifications arrive through [onDrsp], [onConvoy]
 * and [onStatus], which [org.avmedia.gshockapi.protocols.H5600Protocol] registers. The sequencing lives in
 * [H5600LifeLogSync]; the writes it asks for go into the attempt's outbox and the job sends them, in order, from its
 * own turn on the link. After each batch (the answer to one message of the watch) the job gives way to a more urgent
 * job (a tap, a notification, a command) and goes on after it. The result goes to [H5600HealthDecoder].
 *
 * Every log line starts with "H5600:" so the transfer can be followed with
 * `adb logcat | grep H5600`.
 */
@RequiresApi(Build.VERSION_CODES.O)
class H5600LifeLogReader internal constructor(private val link: WatchLink, private val workouts: H5600WorkoutReader) {
    companion object {
        private val SETUP_REPLY_TIMEOUT_MS = org.avmedia.gshockapi.casio.LongProcess.LIFELOG.answerMs!!
        private const val OVERALL_TIMEOUT_MS = 180_000L
        private const val STEP_GOAL_COMMAND = 0x43
        private const val WATCH_CONDITION_COMMAND = 0x28
        private const val ANNOUNCEMENT_COMMAND = 0x00
        private const val ANNOUNCEMENT_BYTES = 6
        private const val BULK_LOG_EVERY = 50
        private const val HEX_PREVIEW_BYTES = 16
        private const val POLL_REPLY_TIMEOUT_MS = 1_000L

        /** The wait for a poll's answer once the link is short; a busy answer still waits [POLL_REPLY_TIMEOUT_MS] before the next poll. */
        private const val SHORT_LINK_POLL_MS = 300L

        /** A busy answer with reason 7 (in preparation): the next poll waits this long. */
        private const val PREPARING_RETRY_MS = 2_000L
        private const val REASON_PREPARING: Byte = 0x07

        /** While the outbox is empty the job looks this often whether a more urgent job waits. */
        private const val IDLE_TURN_MS = 200L

        /** A yield that took this long ran another job on the link. */
        private const val GAVE_WAY_MS = 50L

        /** What a read on a set-up link asks before START: the step goal and the watch condition, both used by the decoder. */
        internal val QUICK_SETUP_COMMANDS: List<Int> = listOf(STEP_GOAL_COMMAND, WATCH_CONDITION_COMMAND)
        private const val MAX_TRANSFER_ATTEMPTS = 3

        /** The whole read as one job: three attempts with their setup, a workout read before START and the stream. */
        internal const val JOB_DEADLINE_MS = 20 * 60 * 1000L

        private const val BULK_PREFIX_BYTE: Byte = 0x05
        private const val KIND_4: Byte = 0x04
        private const val KIND_7: Byte = 0x07
        private const val KIND_ABORT: Byte = 0x03

        fun channelOf(hex: String): H5600Channel = H5600LifeLogSync.channelOf(h5600Bytes(hex))
    }

    /** How long an attempt waits for the watch to report ready after START (observed: 6 to 50 s). */
    @Volatile internal var readyWaitMs = 60_000L

    /**
     * Once the watch is ready: no frame from it for this long ends the attempt (before, a stream that stopped held the
     * link for the attempt's whole 180 s). Longer than the watch's own pauses between blocks (a few seconds), because a
     * block that is not confirmed stays on the watch and is read again; the blocks confirmed so far are kept.
     */
    @Volatile internal var stallMs = 20_000L

    /** How long each step of the close sequence waits for the watch's kind-4 reply before the fallback. */
    @Volatile internal var closeReplyMs = 5_000L

    /** After the watch's own convoy `07`: no next block within this long sends the block ack once more. */
    @Volatile internal var ackResendMs = 3_000L

    /** The pause before a further attempt starts (right after a failed one the watch passed the handshake but sent no data). */
    @Volatile internal var retryPauseMs = 1_500L

    /** How a transfer ends ([H5600LifeLogSync.ENDING]; a test seam). */
    @Volatile internal var ending: LifeLogEnding = H5600LifeLogSync.ENDING

    private class Transfer(
        val sync: H5600LifeLogSync,
        val zone: ZoneId,
    ) {
        val notifications = mutableListOf<ByteArray>()
        val announcements = mutableMapOf<Int, Int>()
        val setupReplies = Channel<ByteArray>(Channel.UNLIMITED)
        val convoyReplies = Channel<ByteArray>(Channel.UNLIMITED)

        /** The watch's convoy kind-4 frames: the replies of the close sequence. Closed when the link drops. */
        val kind4Replies = Channel<ByteArray>(Channel.UNLIMITED)

        /** How many index announcements and ENDs came: a block ack is sent again only when none came since the watch's `07`. */
        @Volatile var nextBlockFrames = 0

        /**
         * The [nextBlockFrames] count whose block ack was armed to be sent again: once per block. The watch answers that ack
         * with a `07` of its own, which arms nothing more.
         */
        var ackResentFor = -1

        /** The timer of the block ack sent again; cancelled when the attempt ends. */
        var ackResend: kotlinx.coroutines.Job? = null

        /** The writes the watch's messages ask for, sent by the job in this order; null: the attempt ended. */
        val outbox = Channel<H5600Write?>(Channel.UNLIMITED)
        val finished = CompletableDeferred<Unit>()
        var watchCondition: ByteArray? = null
        var bulkCount = 0
        var silent = false

        /** The watch refused the read in a poll answer (1: battery low, 2: too cold): no further attempt. */
        @Volatile var refusedReason: Int? = null

        /** When the watch's last frame came, or when another job gave the link back (the watch waits for us meanwhile). */
        @Volatile var lastActivityMs = System.currentTimeMillis()

        /** The job is at a block boundary and may have given the link to another job: no stall is counted meanwhile. */
        @Volatile var yielding = false

        /** No frame for the stall limit: the attempt ended. */
        @Volatile var stalled = false

        /** The attempt's time limit ([OVERALL_TIMEOUT_MS]) ran out. */
        @Volatile var timedOut = false

        /**
         * Why the block that just ended was not confirmed to the watch: a chunk checksum did not match. The attempt ended
         * at that block end, without its echo and block ack.
         */
        @Volatile var damagedBlock: String? = null

        /** The blocks the watch confirmed (`07 2E id`), and how many notifications had come when the last one was. */
        val confirmed = mutableSetOf<Int>()
        var confirmedNotifications = 0

        /** The link dropped during this attempt. */
        @Volatile var lost = false

        /** When the watch's message came that each waiting write answers, for the phone's share of the data phase. */
        val askedAt = java.util.IdentityHashMap<H5600Write, Long>()

        /** Where this attempt's time went; set when the attempt starts, read and written under the reader's lock. */
        var phases: LifeLogPhases? = null
    }

    /** Runs after every decoded read with its `0x28` answer: starts the workout download (its own job, after this one). */
    @Volatile
    var afterRead: (ByteArray?) -> Unit = { workouts.afterRead(it) }

    /**
     * The workout read [H5600WorkoutReader.beforeLifeLog] runs before START when `0x28` flags workouts, inside the LifeLog job;
     * a test seam. Always read, like a button press, without the back-off: a Health read is how workouts are read, and
     * with one waiting the watch does not answer the LifeLog START.
     */
    @Volatile
    var workoutsFirst: suspend (JobScope) -> Unit = { workouts.downloadHeld(userAsked = true, job = it) }

    private val lock = Any()
    private var active: Transfer? = null

    /** The not-ready poll answers of the running read, each reason logged once. */
    private var notReady = NotReadyAnswers()

    /** The workouts were read (or tried) before START in this Health read. */
    @Volatile private var workoutsTried = false

    private val _status = MutableStateFlow<String?>(null)

    /** What the transfer is doing when it is not simply running, for example a restart. */
    val status: StateFlow<String?> = _status

    /** Why the last transfer produced no data, for the UI. Null when the last transfer worked. */
    @Volatile
    var lastError: String? = null
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val isActive: Boolean
        get() = synchronized(lock) { active != null }

    fun onDrsp(hex: String) = onNotification(H5600Channel.DRSP, hex)

    fun onConvoy(hex: String) = onNotification(H5600Channel.CONVOY, hex)

    fun onStatus(hex: String) = onNotification(H5600Channel.STATUS, hex)

    private var requestRunning = false

    /** When the running request started, for the read time in the app log. */
    @Volatile private var requestStartedMs = 0L

    /** The request's first attempt has started (a later one does not count the wait for the link again). */
    @Volatile private var firstAttemptDone = false

    /** Whether this link's watch has the LifeLog (its own model, not the single-watch one); a test seam. */
    @Volatile
    internal var stepCounterSupported: () -> Boolean = { link.watchInfo.info.hasStepCounter }

    /**
     * The link dropped: a running read ends now. Before, it ran on into the next link, sent its setup there and took the
     * init's 0x10 answer.
     */
    fun onLinkLost() {
        val transfer =
            synchronized(lock) {
                if (requestRunning) linkLostDuringRequest = true
                active
            } ?: return
        transfer.lost = true
        transfer.setupReplies.close()
        transfer.kind4Replies.close()
        finish(transfer)
    }

    /** The attempt ended (END, silence, a drop): the job stops sending after the writes already in the outbox. */
    private fun finish(transfer: Transfer) {
        transfer.finished.complete(Unit)
        transfer.outbox.trySend(null)
    }

    /** The protocol driver of one attempt; a peek read ends like every read. */
    @Suppress("UNUSED_PARAMETER")
    internal fun syncFor(peek: Boolean): H5600LifeLogSync = H5600LifeLogSync(ending)

    /** True while a setup request is waiting for its reply. Only then does the transfer take status notifications. */
    @Volatile
    private var setupWaiting = false

    fun isAwaitingSetupReply(): Boolean = setupWaiting

    private class AttemptOutcome(val data: StepCounterData, val restart: Boolean, val lost: Boolean = false, val damaged: String? = null)

    /** Set when the link drops while a request runs: no further attempt starts on the next link. */
    @Volatile
    private var linkLostDuringRequest = false

    /**
     * Runs the LifeLog transfer. If the watch stops answering an attempt, that attempt is restarted from
     * the setup, up to [MAX_TRANSFER_ATTEMPTS] times, and [status] says so.
     */
    suspend fun request(peek: Boolean = true): StepCounterData {
        if (!stepCounterSupported()) {
            Timber.i("H5600: step counter not supported on model ${link.watchInfo.model}")
            return StepCounterData.unavailable()
        }
        if (!claimRequest()) {
            Timber.w("H5600: request ignored, a transfer is already running")
            return StepCounterData.unavailable()
        }
        lastError = null
        synchronized(lock) { notReady = NotReadyAnswers() }
        workoutsTried = false
        firstAttemptDone = false
        requestStartedMs = System.currentTimeMillis()
        try {
            if (!watchSetupReady()) return StepCounterData.unavailable()
            // The short connection interval for the read; see [TransferLinkSpeed].
            link.speed.ask("LifeLog read")
            // One job on the link, after the quiet that follows a command or a transfer (no START in the middle of a time
            // exchange); one transfer at a time. The short interval is asked again when the transfer really starts.
            return when (val out = link.transfer("LifeLog read", JOB_DEADLINE_MS, quiet = true) { link.speed.ask("LifeLog transfer"); runAttempts(peek, this) }.await()) {
                is JobOutcome.Done -> out.value
                is JobOutcome.Failed -> {
                    lastError =
                        if (out.reason == FailReason.DISCONNECTED) "The watch disconnected during the LifeLog read. It is read again at the next connection."
                        else "The LifeLog read ended: ${out.detail}"
                    org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog read ended: ${out.detail}")
                    StepCounterData.unavailable()
                }
            }
        } finally {
            _status.value = null
            synchronized(lock) { requestRunning = false }
        }
    }

    /** The link runs on a short interval now (the watch's 30 ms, the phone's 15 ms); false while the phone reported none. */
    private fun linkShort(): Boolean = (link.gatt.connectionIntervalMs() ?: Double.MAX_VALUE) <= org.avmedia.gshockapi.link.TransferLinkSpeed.SHORT_MS

    /** The first attempt of a request counts its wait for the link (the quiet after another job, a job before it). */
    private fun firstAttemptAskedMs(attemptStartedMs: Long): Long =
        if (firstAttemptDone) attemptStartedMs else requestStartedMs.also { firstAttemptDone = true }

    /** True when no request was running: this one runs now. */
    private fun claimRequest(): Boolean =
        synchronized(lock) {
            if (requestRunning) {
                false
            } else {
                requestRunning = true
                linkLostDuringRequest = false
                true
            }
        }

    /**
     * The connection setup runs first and the watch's own setup ends with `47 01`: before that no transfer and no setup
     * reads of ours (they took the setup's answers). Without `47 01` the read is left out on this link (false).
     */
    private suspend fun watchSetupReady(): Boolean {
        if (!link.connection.setup.watchSetupDone) {
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog read waits for 47 01 (the watch's setup)")
        }
        if (link.connection.setup.awaitWatchSetup()) return true
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
            "LifeLog read left out: no 47 01 in ${link.connection.setup.watchSetupWaitMs / 1000} s on this link",
        )
        lastError = "The watch has not finished its setup on this connection. The LifeLog is read at the next connection."
        return false
    }

    /** Up to [MAX_TRANSFER_ATTEMPTS] attempts; a dropped link ends them at once. */
    private suspend fun runAttempts(peek: Boolean, job: JobScope): StepCounterData {
        // Set while every attempt so far ended at a damaged block before any block was confirmed.
        var damagedEveryTry: String? = null
        for (attempt in 1..MAX_TRANSFER_ATTEMPTS) {
            _status.value =
                if (attempt == 1) {
                    null
                } else {
                    "LifeLog data failed, trying again (attempt $attempt of $MAX_TRANSFER_ATTEMPTS)"
                }
            // What waited for the end of the last attempt (the answer to a `39` of the watch, a text) goes out first.
            if (attempt > 1) {
                delay(retryPauseMs.milliseconds)
                job.yieldPoint()
            }
            val outcome =
                if (linkLostDuringRequest)AttemptOutcome(StepCounterData.unavailable(), restart = false, lost = true)
                else runAttempt(ZoneId.systemDefault(), peek, job, last = attempt == MAX_TRANSFER_ATTEMPTS)
            if (outcome.lost || linkLostDuringRequest) {
                lastError = "The watch disconnected during the LifeLog read. It is read again at the next connection."
                org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog read stopped: the link dropped (attempt $attempt)")
                return StepCounterData.unavailable()
            }
            if (!outcome.restart) return outcome.data
            val why = outcome.damaged ?: "the watch did not answer"
            damagedEveryTry = outcome.damaged?.takeIf { attempt == 1 || damagedEveryTry != null }
            Timber.w("H5600: %s; attempt $attempt of $MAX_TRANSFER_ATTEMPTS failed", why)
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog attempt $attempt of $MAX_TRANSFER_ATTEMPTS failed: $why")
        }
        damagedEveryTry?.let { reason ->
            lastError = "The LifeLog read failed: $reason on each of $MAX_TRANSFER_ATTEMPTS tries. Nothing of it was kept."
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog read failed: $reason on each of $MAX_TRANSFER_ATTEMPTS tries")
            return StepCounterData.unavailable()
        }
        lastError =
            "LifeLog data could not be read after $MAX_TRANSFER_ATTEMPTS tries. Open the Health screen to try again."
        Timber.e("H5600: giving up after $MAX_TRANSFER_ATTEMPTS attempts")
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog read failed after $MAX_TRANSFER_ATTEMPTS tries")
        return StepCounterData.unavailable()
    }

    /**
     * One attempt: setup, START, polls, then the data. restart = true when the watch stopped answering. [last]: no attempt
     * follows this one.
     */
    private suspend fun runAttempt(zone: ZoneId, peek: Boolean, job: JobScope, last: Boolean): AttemptOutcome {
        val transfer = Transfer(syncFor(peek), zone)
        val attemptStartedMs = System.currentTimeMillis()
        // The wait for the link belongs to the first attempt only.
        val first = !firstAttemptDone
        val waited = if (first) job.waited else null
        val phases = LifeLogPhases(firstAttemptAskedMs(attemptStartedMs), attemptStartedMs, waited?.jobsFirst ?: 0, waited?.quietMs ?: 0L)
        val linkBefore = link.gatt.connectionIntervalMs()
        val latencyBefore = link.gatt.connectionLatency()
        var outcome = "ended"
        synchronized(lock) {
            transfer.phases = phases
            active = transfer
        }
        try {
            Timber.i("H5600: LifeLog attempt start (peek=$peek, zone=$zone)")
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog read starts (peek=$peek, ending ${transfer.sync.ending})")
            val stepGoal = runSetup(transfer, job)
            if (transfer.lost) return AttemptOutcome(StepCounterData.unavailable(), restart = false, lost = true)
            Timber.i("H5600: setup finished, step goal=$stepGoal")
            // One workout read per Health read: a restarted LifeLog attempt does not start it again.
            val workoutsRead = if (workoutsTried) {
                org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog: the workouts were tried in this Health read, not again")
                true
            } else {
                workouts.beforeLifeLog(transfer.watchCondition) { workoutsFirst(job) }.also { workoutsTried = it }
            }
            if (transfer.lost) return AttemptOutcome(StepCounterData.unavailable(), restart = false, lost = true)

            // The official app and the Python script write START before the first poll. The watch
            // acknowledges it on DRSP once it is ready. Without this write the first poll gets no reply.
            synchronized(lock) { phases.setupDone(System.currentTimeMillis()) }
            send(job, H5600Write(H5600Channel.DRSP, H5600LifeLogSync.START))

            for (write in synchronized(lock) { transfer.sync.start() }) {
                synchronized(lock) { phases.pollSent() }
                send(job, write)
            }

            // Re-polls while the watch is silent, and gives up on this attempt after a few silent polls.
            val watchdog = scope.launch {
                keepPolling(transfer)
                watchStall(transfer)
            }
            val completed =
                try {
                    withTimeoutOrNull(OVERALL_TIMEOUT_MS.milliseconds) { sendFromOutbox(transfer, job) } != null
                } finally {
                    watchdog.cancel()
                }
            if (!completed) {
                // The attempt is over: its timers stop (before, a block ack sent again ran on after the read had ended).
                transfer.timedOut = true
                synchronized(lock) { finish(transfer) }
            }
            outcome = when {
                transfer.lost -> "link lost"
                transfer.refusedReason != null -> "refused"
                transfer.silent -> "not ready"
                transfer.damagedBlock != null -> "damaged block"
                transfer.stalled -> "stalled"
                !completed -> "timed out"
                else -> "done"
            }
            // END gets the ending of this read (ECHO: the echo went out already; CLOSE: the close sequence). An attempt
            // without END: see [H5600LifeLogSync.failedAttemptEnd] (after the close sequence or the abort the next attempt
            // on the same link passed the handshake but the watch announced no data).
            if (!transfer.lost && outcome == "done") endTransfer(transfer, job)
            if (transfer.lost) return AttemptOutcome(StepCounterData.unavailable(), restart = false, lost = true)
            val failed =
                when {
                    transfer.refusedReason != null -> refused(transfer.refusedReason!!)
                    transfer.silent -> AttemptOutcome(StepCounterData.unavailable(), restart = true)
                    // Timed out: like a stall, only the confirmed blocks are kept; the rest stays on the watch.
                    transfer.damagedBlock != null || transfer.stalled || transfer.timedOut -> afterStall(transfer, stepGoal)
                    else -> null
                }
            if (outcome != "done") {
                val retryFollows = failed?.restart == true && !last
                when (H5600LifeLogSync.failedAttemptEnd(transfer.sync.ending, retryFollows)) {
                    FailedAttemptEnd.NOTHING ->
                        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
                            if (retryFollows) "LifeLog end: $outcome, no abort (another attempt follows)"
                            else "LifeLog end: $outcome, no abort (ending ${transfer.sync.ending})",
                        )
                    FailedAttemptEnd.ABORT_AND_CLOSE -> abortTransfer(transfer, job, outcome)
                }
            }
            if (transfer.lost) return AttemptOutcome(StepCounterData.unavailable(), restart = false, lost = true)
            if (failed != null) return failed
            if (!completed) {
                lastError = "The sync did not finish. Open the Health screen to try again."
            }

            val snapshot = synchronized(lock) { transfer.notifications.toList() to transfer.announcements.toMap() }
            Timber.i(
                "H5600: transfer ${if (completed) "finished" else "TIMED OUT"}: " +
                        "${snapshot.first.size} CONVOY notifications, announcements=${snapshot.second}",
            )

            if (checksumFailed(snapshot.first, snapshot.second)) return AttemptOutcome(StepCounterData.unavailable(), restart = false)
            val decoded =
                H5600HealthDecoder.decode(
                    notifications = snapshot.first,
                    announcedLengths = snapshot.second,
                    zone = transfer.zone,
                    stepGoal = stepGoal,
                    watchCondition = transfer.watchCondition,
                )
            if (decoded == null) {
                val stream = H5600HealthDecoder.lifeLogStream(snapshot.first, snapshot.second)
                Timber.w("H5600: no LifeLog header in ${stream.size} stream bytes; first bytes ${hex(stream, 20)}")
                org.avmedia.gshockapi.log.LibraryLog.log(org.avmedia.gshockapi.log.LibraryLog.Source.Health, "LifeLog read: no LifeLog header in ${stream.size} stream bytes; first bytes ${hex(stream, 20)}")
                return AttemptOutcome(StepCounterData.unavailable(), restart = false)
            }
            Timber.i(
                "H5600: decoded steps=${decoded.currentDaySteps} goal=$stepGoal " +
                        "hours=${decoded.hourlyByHour.withIndex().filter { (it.value ?: 0) > 0 }.map { it.index }} " +
                        "warnings=${decoded.warnings.size}",
            )
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
                "LifeLog read done: steps ${decoded.currentDaySteps} in %.1f s".format((System.currentTimeMillis() - requestStartedMs) / 1000.0),
            )
            // Which sections came and the watch condition's pending bytes: shows whether a missing night follows a set flag.
            runCatching {
                val tags = decoded.raw?.let { H5600HealthDecoder.sectionTags(it, snapshot.second) }.orEmpty()
                val nights = decoded.h5600?.sleep?.nights.orEmpty().filter { !it.isEmpty }.map { it.date }
                val line = H5600HealthDecoder.sectionsLine(tags, transfer.watchCondition, nights)
                Timber.i("H5600: %s", line)
                org.avmedia.gshockapi.log.LibraryLog.log(org.avmedia.gshockapi.log.LibraryLog.Source.Health, line)
            }.onFailure { Timber.w(it, "H5600: the sections line failed") }
            // Workouts read before START are not read a second time after the LifeLog.
            WatchDataTap.lifeLog(link.watchInfo.name, link.key, snapshot.first, snapshot.second, transfer.watchCondition, decoded)
            if (!workoutsRead) runCatching { afterRead(transfer.watchCondition) }.onFailure { Timber.w(it, "H5600: the step after the read failed") }
            return AttemptOutcome(decoded, restart = false)
        } finally {
            setupWaiting = false
            val line = synchronized(lock) {
                active = null
                // Nothing of this attempt runs on after it.
                transfer.finished.complete(Unit)
                transfer.ackResend?.cancel()
                if (transfer.lost) outcome = "link lost"
                phases.line(System.currentTimeMillis(), outcome, linkBefore, link.gatt.connectionIntervalMs(), latencyBefore = latencyBefore, latencyAfter = link.gatt.connectionLatency())
            }
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(line)
            link.connection.setup.onTransferEnded()
            transfer.setupReplies.close()
            transfer.outbox.close()
            Timber.i("H5600: attempt end")
        }
    }

    /**
     * The watch sent END. [LifeLogEnding.ECHO]: the echo went out from the outbox already. [LifeLogEnding.CLOSE]: no echo,
     * the close sequence; when the watch does not answer it, END is echoed as before (the fallback).
     */
    private suspend fun endTransfer(transfer: Transfer, job: JobScope) {
        if (transfer.sync.ending == LifeLogEnding.ECHO) {
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog end: END echoed (ending ECHO)")
            return
        }
        val started = System.currentTimeMillis()
        val failed = closeSequence(transfer, job)
        val tookMs = System.currentTimeMillis() - started
        if (failed == null) {
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog end: close sequence ok in $tookMs ms")
            return
        }
        if (transfer.lost) {
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog end: the link dropped during the close sequence ($failed)")
            return
        }
        Timber.w("H5600: close sequence failed: $failed")
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog end: close sequence fallback after $tookMs ms ($failed), END echoed instead")
        transfer.sync.endEcho()?.let { send(job, it).await() }
    }

    /**
     * The attempt ended without END (no ready, a stall, the time limit): the abort (convoy `03 01`, DRSP `03 2E`) and the
     * close sequence, so the watch does not stay in the middle of its session.
     */
    private suspend fun abortTransfer(transfer: Transfer, job: JobScope, why: String) {
        val started = System.currentTimeMillis()
        send(job, H5600Write(H5600Channel.CONVOY, H5600LifeLogSync.ABORT_CONVOY))
        send(job, H5600Write(H5600Channel.DRSP, H5600LifeLogSync.ABORT_DRSP))
        val failed = closeSequence(transfer, job)
        val tookMs = System.currentTimeMillis() - started
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
            if (failed == null) "LifeLog end: aborted ($why), close sequence ok in $tookMs ms"
            else "LifeLog end: aborted ($why), close sequence fallback after $tookMs ms ($failed)",
        )
    }

    /**
     * The close sequence on convoy: the kind-4 query, its reply, the watch's long interval (`04 01 30 01 40 01 04 00 DC 05`),
     * its reply. Each reply within [closeReplyMs] of its write. Null when both came, else what was missing.
     */
    private suspend fun closeSequence(transfer: Transfer, job: JobScope): String? {
        // Kind-4 replies of the setup are not the close sequence's.
        while (transfer.kind4Replies.tryReceive().isSuccess) Unit
        for ((step, frame) in listOf("kind-4 query" to H5600LifeLogSync.CLOSE_QUERY, "long interval" to H5600LifeLogSync.CLOSE_INTERVAL)) {
            send(job, H5600Write(H5600Channel.CONVOY, frame)).await()
            val reply = withTimeoutOrNull(closeReplyMs.milliseconds) { transfer.kind4Replies.receiveCatching().getOrNull() }
            if (reply == null) return if (transfer.lost) "link lost at the $step" else "no reply to the $step in $closeReplyMs ms"
        }
        return null
    }

    /** After the watch reported ready: ends the attempt when no frame came for [stallMs]. */
    private suspend fun watchStall(transfer: Transfer) {
        transfer.lastActivityMs = System.currentTimeMillis()
        while (!transfer.finished.isCompleted) {
            delay(minOf(stallMs / 4, 1_000L).coerceAtLeast(10L))
            // Another job has the link (its commands may take longer than the limit): the watch waits for us, no stall.
            if (transfer.yielding) continue
            val quiet = System.currentTimeMillis() - transfer.lastActivityMs
            if (quiet > stallMs && !transfer.finished.isCompleted) {
                Timber.w("H5600: no frame from the watch for $quiet ms; the attempt ends")
                transfer.stalled = true
                finish(transfer)
                break
            }
        }
    }

    /**
     * The end of an attempt the watch stopped answering, or that ended at a damaged block ([Transfer.damagedBlock]). The
     * blocks it had confirmed are decoded and kept (it does not send them again); the open block was not confirmed, so it
     * is still on the watch for the next read. Nothing confirmed yet: the attempt is tried again.
     */
    private fun afterStall(transfer: Transfer, stepGoal: Int?): AttemptOutcome {
        val (notifications, announced, blocks) = synchronized(lock) {
            Triple(
                transfer.notifications.take(transfer.confirmedNotifications),
                LinkedHashMap(transfer.announcements.filterKeys { it in transfer.confirmed }),
                transfer.confirmed.size,
            )
        }
        val damaged = transfer.damagedBlock
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
            when {
                damaged != null -> "LifeLog attempt ended: $damaged, the block is not confirmed ($blocks blocks confirmed before)"
                transfer.stalled -> "LifeLog attempt ended: no frame from the watch for ${stallMs / 1000} s ($blocks blocks confirmed before)"
                else -> "LifeLog attempt ended: its ${OVERALL_TIMEOUT_MS / 1000} s ran out ($blocks blocks confirmed before)"
            },
        )
        if (blocks > 0 && checksumFailed(notifications, announced)) return AttemptOutcome(StepCounterData.unavailable(), restart = false)
        val kept = if (blocks == 0) null else H5600HealthDecoder.decode(notifications, announced, transfer.zone, stepGoal, transfer.watchCondition)
        if (kept == null) return AttemptOutcome(StepCounterData.unavailable(), restart = true, damaged = damaged)
        WatchDataTap.lifeLog(link.watchInfo.name, link.key, notifications, announced, transfer.watchCondition, kept)
        lastError =
            if (damaged != null) "A LifeLog block arrived damaged ($damaged). What came before it is kept; the rest is read at the next read."
            else "The watch stopped answering during the LifeLog read. What it had sent is kept; the rest is read at the next read."
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog read stopped early: steps ${kept.currentDaySteps} from $blocks confirmed blocks, the rest stays on the watch")
        return AttemptOutcome(kept, restart = false)
    }

    /** The watch refused the read in a poll answer: it ends now with that reason, without a further attempt. */
    private fun refused(reason: Int): AttemptOutcome {
        val why =
            when (reason) {
                H5600LifeLogSync.REASON_BATTERY_LOW -> "the watch battery is too low for the LifeLog read"
                else -> "the watch is too cold for the LifeLog read"
            }
        Timber.w("H5600: %s (reason %d)", why, reason)
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog read ended: $why (reason $reason)")
        lastError = "The LifeLog read ended: $why."
        return AttemptOutcome(StepCounterData.unavailable(), restart = false)
    }

    /**
     * True (logged, [lastError] set) when a chunk's checksum does not match: nothing of the read is decoded or kept, and
     * the read fails like any other.
     */
    private fun checksumFailed(notifications: List<ByteArray>, announced: Map<Int, Int>): Boolean {
        val reason = H5600HealthDecoder.checksumFailure(notifications, announced) ?: return false
        Timber.w("H5600: %s; nothing of this read is kept", reason)
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog read failed: $reason; nothing of this read is kept")
        lastError = "The LifeLog read failed: $reason. Nothing of it was kept."
        return true
    }

    /**
     * Polls the watch until it reports ready. A busy reply (`00 01`) and a poll without a reply both mean "still preparing": the
     * watch answers a few polls busy, then goes silent while it prepares and answers the next poll ready (about
     * 6.6 s after START). Before, five such polls ended the attempt 0.2 s before the watch was ready
     * and the second attempt replayed the whole setup (20 s lost on every read). Now the attempt ends only when the watch has not
     * been ready for [readyWaitMs].
     */
    private suspend fun keepPolling(transfer: Transfer) {
        val started = System.currentTimeMillis()
        var notReady = 0
        while (!transfer.finished.isCompleted) {
            // On the short interval an answer is back within two events, so a silent watch is asked again sooner.
            val waitMs = if (linkShort()) SHORT_LINK_POLL_MS else POLL_REPLY_TIMEOUT_MS
            val reply = withTimeoutOrNull(waitMs.milliseconds) { transfer.convoyReplies.receive() }
            if (!synchronized(lock) { transfer.sync.isPolling }) break
            notReady++
            if (System.currentTimeMillis() - started > readyWaitMs) {
                Timber.w("H5600: watch not ready after ${readyWaitMs / 1000} s ($notReady polls); restarting the attempt")
                transfer.silent = true
                finish(transfer)
                break
            }
            if (reply == null) {
                Timber.w("H5600: no reply to poll within $waitMs ms, retry #$notReady")
            } else {
                // `00 01 07`: in preparation, the next poll after 2 s.
                val preparing = reply.size >= 3 && reply[0] == 0x00.toByte() && reply[1] != 0x00.toByte() && reply[2] == REASON_PREPARING
                Timber.w("H5600: watch busy${if (preparing) " (in preparation)" else ""}, retry #$notReady")
                delay((if (preparing) PREPARING_RETRY_MS else POLL_REPLY_TIMEOUT_MS).milliseconds)
            }
            // The watch may have become ready during the wait: a poll then lands in the middle of the handshake.
            val send = synchronized(lock) {
                (transfer.sync.isPolling && !transfer.finished.isCompleted).also { if (it) transfer.phases?.pollSent() }
            }
            if (!send) break
            transfer.outbox.trySend(H5600Write(H5600Channel.CONVOY, byteArrayOf(0x00, 0x00, 0x00)))
        }
    }

    /**
     * The job's side of the outbox, until the attempt ended: sends every write in the order asked; after each batch (all
     * that waits, the answer to the watch's last messages) a block boundary, where a more urgent job runs first. The
     * watch's messages that come meanwhile are taken by [onNotification] and answered when this job goes on. At the end it
     * waits until its last write (the END echo) went out: the link is not handed on before.
     */
    private suspend fun sendFromOutbox(transfer: Transfer, job: JobScope) {
        var last: kotlinx.coroutines.Deferred<org.avmedia.gshockapi.casio.Outcome>? = null
        while (true) {
            // While the watch is quiet (preparing, between blocks) a more urgent job does not wait for its next message.
            val got = withTimeoutOrNull(IDLE_TURN_MS.milliseconds) { transfer.outbox.receiveCatching() }
            if (got == null) {
                yieldTurn(transfer, job)
                continue
            }
            var write = got.getOrNull() ?: break
            var ended = false
            while (true) {
                // The block ack goes only once the echo of the block end has its write result.
                if (write.afterWritten) last?.await()
                last = send(job, write).also { timeAnswer(transfer, write, it) }
                val next = transfer.outbox.tryReceive()
                if (next.isFailure) break
                val following = next.getOrNull()
                if (following == null) {
                    ended = true
                    break
                }
                write = following
            }
            if (ended) break
            yieldTurn(transfer, job)
        }
        last?.await()
    }

    /** A block boundary. When another job took the link meanwhile, the watch's quiet during it is not a stall. */
    private suspend fun yieldTurn(transfer: Transfer, job: JobScope) {
        val before = System.currentTimeMillis()
        transfer.yielding = true
        try {
            job.yieldPoint()
        } finally {
            val now = System.currentTimeMillis()
            if (now - before >= GAVE_WAY_MS) transfer.lastActivityMs = now
            transfer.yielding = false
        }
    }

    /**
     * The setup requests of this read: only the two values the decoder needs. A read starts only after `47 01` (the watch
     * finished its setup), so the watch needs no replay; the old replay of twelve reads cost about 13 s on the slow link and,
     * run before `47 01`, took the connection setup's answers.
     */
    internal fun setupCommands(): List<Int> = QUICK_SETUP_COMMANDS

    /** Sends each one-byte setup request and waits for its reply. Returns the step goal, if read. */
    private suspend fun runSetup(transfer: Transfer, job: JobScope): Int? {
        var stepGoal: Int? = null
        val commands = setupCommands()
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog: the link is set up (47 01), only 0x43 and 0x28 are read")
        for (command in commands) {
            if (transfer.lost) break
            Timber.d("H5600: setup 0x${command.toString(16)} -> watch")
            setupWaiting = true
            job.post(GetSetMode.GET, byteArrayOf(command.toByte()))
            val reply = awaitSetupReply(transfer, command)
            setupWaiting = false
            if (reply == null) {
                Timber.w("H5600: setup 0x${command.toString(16)}: no reply within ${SETUP_REPLY_TIMEOUT_MS} ms")
                continue
            }
            Timber.d("H5600: setup 0x${command.toString(16)} <- ${hex(reply, HEX_PREVIEW_BYTES)}")
            if (command == STEP_GOAL_COMMAND && reply.size >= 3) {
                stepGoal = (reply[1].toInt() and 0xFF) or ((reply[2].toInt() and 0xFF) shl 8)
            }
            if (command in H5600LifeLogSync.ECHO_REPLY_COMMANDS) {
                job.post(GetSetMode.SET, org.avmedia.gshockapi.casio.ConnectionSetup.writeBackValue(command, reply))
            }
        }
        return stepGoal
    }

    private suspend fun awaitSetupReply(
        transfer: Transfer,
        command: Int,
    ): ByteArray? =
        withTimeoutOrNull(SETUP_REPLY_TIMEOUT_MS.milliseconds) {
            var reply: ByteArray? = null
            while (reply == null) {
                // Closed by onLinkLost: no reply will come on this link.
                val candidate = transfer.setupReplies.receiveCatching().getOrNull() ?: break
                if (candidate.firstOrNull() == command.toByte()) reply = candidate
            }
            reply
        }

    private fun onNotification(
        channel: H5600Channel,
        hex: String,
    ) {
        val transfer = synchronized(lock) { active } ?: return
        // After a damaged block the attempt is over: nothing more is confirmed or answered.
        if (transfer.damagedBlock != null) return
        val bytes = h5600Bytes(hex)
        val now = System.currentTimeMillis()
        // The watch's own convoy `07` in the data phase is no progress: it waits for a block ack. Counted as activity, its
        // answers to the ack sent again kept the stall limit from ending a stuck attempt (0.1.263: 3 minutes, to the
        // attempt's time limit, instead of 20 s).
        if (!(channel == H5600Channel.CONVOY && bytes.firstOrNull() == KIND_7 && transfer.sync.isTransferring)) transfer.lastActivityMs = now
        var inData = false
        val (writes, nowDone) =
            synchronized(lock) {
                when (channel) {
                    H5600Channel.CONVOY -> {
                        if (transfer.sync.isPolling) notReady.line(bytes)?.let { org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(it) }
                        transfer.convoyReplies.trySend(bytes)
                        when (bytes.firstOrNull()) {
                            KIND_4 -> transfer.kind4Replies.trySend(bytes)
                            KIND_7 -> if (transfer.sync.isTransferring) resendAckLater(transfer)
                            KIND_ABORT -> org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
                                "LifeLog: the watch sent ${hex(bytes, HEX_PREVIEW_BYTES)} (${if (bytes.getOrNull(1) == 0x00.toByte()) "normal" else "abnormal"} end)",
                            )
                        }
                        transfer.notifications += bytes
                        transfer.bulkCount++
                        if (bytes.firstOrNull() == BULK_PREFIX_BYTE) transfer.phases?.packet()
                        if (bytes.firstOrNull() != BULK_PREFIX_BYTE || transfer.bulkCount % BULK_LOG_EVERY == 0) {
                            Timber.d("H5600: CONVOY <- ${hex(bytes, HEX_PREVIEW_BYTES)} (${bytes.size} B, #${transfer.bulkCount})")
                        }
                    }

                    H5600Channel.DRSP -> {
                        Timber.i("H5600: DRSP <- ${hex(bytes, HEX_PREVIEW_BYTES)}")
                        if (bytes.size >= 2 && (bytes[0] == ANNOUNCEMENT_COMMAND.toByte() || bytes[0] == 0x04.toByte()) && bytes[1] == 0x2E.toByte()) transfer.nextBlockFrames++
                        announcement(bytes)?.let { (index, length) ->
                            transfer.announcements[index] = length
                            Timber.i("H5600: announced index 0x${index.toString(16)} length $length")
                        }
                        if (bytes.size >= 3 && bytes[0] == 0x07.toByte() && bytes[1] == 0x2E.toByte()) {
                            // Every chunk so far is checked before the block is confirmed (its echo and block ack): a damaged
                            // block is not confirmed and stays on the watch, the attempt ends here.
                            val damaged = H5600HealthDecoder.checksumFailure(transfer.notifications, transfer.announcements)
                            if (damaged != null) {
                                transfer.damagedBlock = damaged
                                org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
                                    "LifeLog block 0x%02x not confirmed: %s".format(bytes[2].toInt() and 0xFF, damaged),
                                )
                                finish(transfer)
                                return
                            }
                            if (transfer.confirmed.add(bytes[2].toInt() and 0xFF)) transfer.phases?.blockConfirmed()
                            transfer.confirmedNotifications = transfer.notifications.size
                        }
                    }

                    H5600Channel.STATUS -> {
                        Timber.i("H5600: STATUS <- ${hex(bytes, HEX_PREVIEW_BYTES)}")
                        if (bytes.firstOrNull() == WATCH_CONDITION_COMMAND.toByte()) transfer.watchCondition = bytes
                        transfer.setupReplies.trySend(bytes)
                    }
                }
                val wasPolling = transfer.sync.isPolling
                val wasInData = transfer.sync.isTransferring
                inData = wasInData
                val next = transfer.sync.onMessage(channel, bytes)
                transfer.phases?.let { p ->
                    if (wasPolling && !transfer.sync.isPolling && transfer.sync.refusedReason == null) p.ready(now)
                    if (!wasInData && transfer.sync.isTransferring) p.dataStarts(now)
                    if (transfer.sync.isFinished) p.ended(now)
                }
                // While polling, the watchdog owns the poll timing. The busy re-polls scheduled by
                // the sync would duplicate it, so they are dropped here.
                val pending = if (transfer.sync.isPolling) next.filter { it.delayMs == 0L } else next
                // A refusal (battery low, too cold) ends the attempt at once.
                transfer.sync.refusedReason?.let { if (wasPolling) transfer.refusedReason = it }
                pending to (transfer.sync.isFinished || transfer.refusedReason != null)   // capture isFinished; complete() moves below
            }
        // Into the outbox, in the order of the messages: the job sends them. The echo writes first (e.g. the END echo for
        // 04 2e), then the end, so the job sends the echo before the attempt ends.
        synchronized(lock) {
            for (write in writes) {
                // Only the answers of the data phase are timed (not the START that opens it).
                if (inData) transfer.askedAt[write] = now
                transfer.outbox.trySend(write)
            }
            if (nowDone) finish(transfer)
        }
    }

    /**
     * The watch's own convoy `07`: no next block (an announcement or END) within [ackResendMs] sends the block ack once more,
     * once per block. The watch answers that ack with another `07`, which must not arm it again: in 0.1.263 each answer did,
     * and two such loops sent the ack every 3 s for 3 minutes. Called under [lock].
     */
    private fun resendAckLater(transfer: Transfer) {
        val seen = transfer.nextBlockFrames
        if (transfer.ackResentFor == seen || transfer.finished.isCompleted) return
        transfer.ackResentFor = seen
        transfer.ackResend = scope.launch {
            delay(ackResendMs)
            if (transfer.finished.isCompleted || transfer.nextBlockFrames != seen) return@launch
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("LifeLog: no next block ${ackResendMs} ms after the watch's 07, block ack sent again")
            transfer.outbox.trySend(H5600LifeLogSync.blockAck())
        }
    }

    /** The phone's share: from the watch's message to the write result of the answer to it ([LifeLogPhases.answered]). */
    private fun timeAnswer(transfer: Transfer, write: H5600Write, sent: kotlinx.coroutines.Deferred<org.avmedia.gshockapi.casio.Outcome>) {
        val asked = synchronized(lock) { transfer.askedAt.remove(write) } ?: return
        sent.invokeOnCompletion {
            val now = System.currentTimeMillis()
            synchronized(lock) { transfer.phases?.answered(now - asked) }
        }
    }

    /** One write of the LifeLog job: a frame in line on the link, behind the job's earlier ones. */
    private suspend fun send(job: JobScope, write: H5600Write): kotlinx.coroutines.Deferred<org.avmedia.gshockapi.casio.Outcome> {
        if (write.delayMs > 0) {
            Timber.d("H5600: waiting ${write.delayMs} ms (watch busy)")
            delay(write.delayMs)
        }
        Timber.i("H5600: ${write.channel} -> ${hex(write.data, HEX_PREVIEW_BYTES)}")
        return when (write.channel) {
            H5600Channel.CONVOY -> job.post(GetSetMode.CONVOY, write.data)
            H5600Channel.DRSP -> job.post(GetSetMode.DATA_REQUEST, write.data)
            H5600Channel.STATUS -> job.post(GetSetMode.SET, write.data)
        }
    }

    /** Index announcement `00 2E <index> <length, 3 bytes LE>` on DRSP. */
    private fun announcement(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < ANNOUNCEMENT_BYTES || bytes[0] != ANNOUNCEMENT_COMMAND.toByte() || bytes[1] != 0x2E.toByte()) {
            return null
        }
        if (bytes[2] == 0xFF.toByte()) return null
        val length =
            (bytes[3].toInt() and 0xFF) or
                    ((bytes[4].toInt() and 0xFF) shl 8) or
                    ((bytes[5].toInt() and 0xFF) shl 16)
        return (bytes[2].toInt() and 0xFF) to length
    }

    private fun hex(
        bytes: ByteArray,
        limit: Int,
    ): String {
        val shown = bytes.take(limit).joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
        return if (bytes.size > limit) "$shown ..." else shown
    }

}

/** The bytes of a notification as the protocol hands it on ("0x28 06 1D"). */
internal fun h5600Bytes(hex: String): ByteArray = Utils.byteArrayOfIntArray(Utils.toIntArray(hex).toIntArray())