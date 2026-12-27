package org.avmedia.gshockapi.link

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import org.avmedia.gshockapi.LinkWatchInfo
import org.avmedia.gshockapi.WatchApi
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.casio.ConnectionContext
import org.avmedia.gshockapi.casio.ConnectionKeepAlive
import org.avmedia.gshockapi.casio.LinkDispatcher
import org.avmedia.gshockapi.casio.LinkNotifications
import org.avmedia.gshockapi.casio.LinkWriter
import org.avmedia.gshockapi.casio.Outcome
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WatchQueue
import org.avmedia.gshockapi.casio.WatchTransport
import org.avmedia.gshockapi.io.LinkButtonInfo
import org.avmedia.gshockapi.io.LinkCache
import org.avmedia.gshockapi.io.LinkIO
import org.avmedia.gshockapi.io.LinkRawSettings
import org.avmedia.gshockapi.io.LinkTime
import org.avmedia.gshockapi.io.LinkTransfers
import org.avmedia.gshockapi.protocols.H5600Protocol

/** The GATT of one watch: writes, and the notification subscriptions the setup makes. A fake in the tests. */
interface LinkGatt : WatchTransport {
    /** The characteristics that notify or indicate, as discovered on this connection (empty while not known). */
    fun notifiable(): List<UUID> = emptyList()

    /** Turns notifications on for [characteristic]; returns when the descriptor write result came, false when it failed. */
    suspend fun subscribe(characteristic: UUID): Boolean = true

    /** Whether this connection has the service of [handle]: null while its services are not known (or a fake does not say). */
    fun serviceFound(handle: GetSetMode): Boolean? = null

    /**
     * Asks the phone's radio for the short connection interval ([fast]) or the power-saving one. It is a request only: the
     * watch may refuse it or ask for its own interval later. False when it could not be asked (no link, a fake).
     */
    fun requestConnectionSpeed(fast: Boolean): Boolean = false

    /** The connection interval the phone last reported for this connection, in ms; null while it reported none. */
    fun connectionIntervalMs(): Double? = null

    /** The peripheral latency of that report (connection events the watch may skip); null while the phone reported none. */
    fun connectionLatency(): Int? = null
}

/**
 * One watch: its own GATT, its own frame sequencer, its own job queue and its own connection setup. Nothing in it is
 * shared with another link. Created by a [WatchLinks] registry.
 */
class WatchLink internal constructor(
    val key: String,
    gatt: LinkGatt,
    private val scope: CoroutineScope,
    initial: LinkState = LinkState.DISCONNECTED,
) {
    @Volatile var gatt: LinkGatt = gatt

    /** The frame sequencer of this link: one frame at a time, a read done when its answer came. Reached only through [jobs]. */
    @Volatile var frames: WatchQueue = WatchQueue(
        scope,
        transport = object : WatchTransport {
            override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean = writeResult(channel, frame).ok

            override suspend fun writeResult(channel: WatchChannel, frame: ByteArray): org.avmedia.gshockapi.casio.WriteResult {
                // Each read of 0x28: its answer is told apart from a 0x28 the watch sends by itself.
                if (channel == WatchChannel.READ_REQUEST && frame.size == 1 && frame[0] == org.avmedia.gshockapi.io.WatchCondition.CODE.toByte()) conditions.asked()
                // A command frame changes its own code (the time, the setup's 39/3A/3B, a setting): only that code's kept
                // answer is old. A write on another channel (transfers, texts) may change anything: no answer is given again.
                if (channel == WatchChannel.ALL_FEATURES && frame.isNotEmpty()) {
                    rawSettings.forgetWritten(frame[0].toInt() and 0xFF)
                    fast.onWrite()
                } else if (channel != WatchChannel.READ_REQUEST && channel != WatchChannel.NOTIFICATION) {
                    rawSettings.forgetAnswers()
                    fast.onWrite()
                }
                return this@WatchLink.gatt.writeResult(channel, frame)
            }
        },
        // The answer lengths of this link's own model.
        layouts = { watchInfo.info.protocol === H5600Protocol },
    )

    val jobs = WatchJobQueue(scope, { frames }, initial)

    /** This link's reads of `0x28` that wait for their answer: any other `0x28` the watch sent by itself ([LinkDispatcher]). */
    val conditions: org.avmedia.gshockapi.io.ConditionNotices = org.avmedia.gshockapi.io.ConditionNotices()

    val state: StateFlow<LinkState> get() = jobs.state

    /** This link's connection upkeep (`49`, `47`) and setup (`0x10` .. `0x39`): its writes are command jobs on this link. */
    val connection: ConnectionContext = ConnectionContext(LinkWriter(this))

    /** What this link's watch is (name, model, address, the model's features). */
    val watchInfo: LinkWatchInfo = LinkWatchInfo()

    /** The answers this link's watch gave, by key. */
    val cache: LinkCache = LinkCache()

    /** This link's button info (`0x10`): its own request, answer and kind of connection. */
    val button: LinkButtonInfo = LinkButtonInfo(this, cache)

    /** This link's settings reads and writes (the raw table): its own request in flight and its own locks. */
    val rawSettings: LinkRawSettings = LinkRawSettings(this)

    /** This link's time: its time zone, its DST, world city and home time reads and the time write. */
    val time: LinkTime = LinkTime(this)

    /** This link's settings, alarms, timer, reminders, name, battery, app information and activity record. */
    val io: LinkIO = LinkIO(this)

    /** This link's LifeLog and workout transfers: what runs, waits or failed on them is this watch's alone. */
    val transfers: LinkTransfers = LinkTransfers(this)

    /** The phone's ask for the short connection interval at the points of a transfer (the watch takes it back itself). */
    val speed: TransferLinkSpeed = TransferLinkSpeed({ this.gatt })

    /** The idle shapes asked on this link, the watch's reports after them and the switches to the short interval. */
    val idle: LinkIdleReport = LinkIdleReport()

    /** The short interval while work runs on this link, counted, let back after a grace ([LinkSpeedHold]). */
    val fast: LinkSpeedHold = LinkSpeedHold({ this.gatt }, scope, { key }, onLetGo = ::idleAfterStretch)

    /**
     * The end of a held stretch (a settings read, the connection setup, a time sync, a LifeLog read), 2 s after its last
     * work, with the link still short: the watch takes the set idle shape then (field 0.1.324: an ask while short right
     * at a transfer end gave 300 ms latency 0 in 0.5 s; asks on its idle 390 ms were ignored). With a set shape
     * ([TransferEndLink.setShape]) its frame goes out once, on convoy (the H5600 family only); nothing with the default.
     * Left out: a stretch whose LifeLog read did not end with END, a transfer that runs, and a shape asked already
     * after the stretch's last work. Nor when the link that held the stretch is gone (down, or another link is up since
     * its start): field 0.1.490 asked 2 s after the drop and took the next link's first report as its answer.
     */
    private fun idleAfterStretch(burst: LinkSpeedHold.Burst, works: Set<String>) {
        if (!watchInfo.info.hasStepCounter) return
        if (org.avmedia.gshockapi.io.TransferEndLink.isDefault()) return
        if (state.value == LinkState.DISCONNECTED || linkDownMs >= burst.startedMs || linkUpMs > burst.startedMs) {
            ConnectionKeepAlive.log("Link: idle shape not asked after the ${burst.what}: the link ended")
            return
        }
        if (idle.askedSince(burst.startedMs + burst.durationMs)) return
        if (LinkSpeedHold.LIFELOG_READ in works && !transfers.lifeLog.lastReadDone) {
            ConnectionKeepAlive.log("Link: idle shape not asked after the ${burst.what}: its LifeLog read did not end with END")
            return
        }
        if (transfers.busy) {
            ConnectionKeepAlive.log("Link: idle shape not asked after the ${burst.what}: a transfer runs")
            return
        }
        val shape = org.avmedia.gshockapi.io.TransferEndLink.setShape(burst.what + linkNow()) ?: return
        idle.asked(burst.what, shape, "set", System.currentTimeMillis())
        // Not carried into the next link: a drop before it went out cancels it.
        command(GetSetMode.CONVOY, shape.frame(), OnDisconnect.CANCEL)
    }

    /** When this link's GATT was last ready, and when it was last lost: a stretch started before either is an earlier link's. */
    @Volatile private var linkUpMs = 0L
    @Volatile private var linkDownMs = -1L

    /** " (link 15 ms, latency 1)" for the ask's log line, "" while not reported. */
    private fun linkNow(): String {
        val ms = gatt.connectionIntervalMs() ?: return ""
        val latency = gatt.connectionLatency()?.let { ", latency $it" } ?: ""
        return String.format(java.util.Locale.US, " (link %.0f ms%s)", ms, latency)
    }

    /**
     * The fallback: each interval report of this link ([org.avmedia.gshockapi.ble.IGShockManager]) of the watch's own
     * idle interval (over 50 ms and not the set shape, e.g. 390 ms latency 4 on a new link) asks the set shape, once per
     * link (field 0.1.324: the watch mostly ignores it there). Not with the default, while the link is short, during a
     * transfer or held work, or when a shape was asked within [idleReaskMs].
     */
    /** The shortest time between an ask and the fallback ask on an idle report; a test seam. */
    @Volatile internal var idleReaskMs: Long = 10_000L

    fun onIntervalReport(intervalMs: Double, latency: Int, nowMs: Long = System.currentTimeMillis()) {
        if (!watchInfo.info.hasStepCounter || intervalMs <= TransferLinkSpeed.SHORT_MS) return
        val shape = org.avmedia.gshockapi.io.TransferEndLink.wanted() ?: return
        if (shape.matches(intervalMs, latency)) return
        if (transfers.busy || fast.held) return
        if (idle.askedSince(nowMs - idleReaskMs)) return
        if (!idle.takeFallback()) return
        val what = String.format(java.util.Locale.US, "watch's idle report (%.0f ms, latency %d)", intervalMs, latency)
        val asked = org.avmedia.gshockapi.io.TransferEndLink.setShape(what) ?: return
        idle.asked(what, asked, "set", nowMs)
        command(GetSetMode.CONVOY, asked.frame(), OnDisconnect.CANCEL)
    }

    /** This link's notification texts: its watch's gate (`3D`, the MTU) and one text at a time, held while a transfer runs. */
    val notifications: LinkNotifications = LinkNotifications(this) { transfers.busy }

    /** Where this link's watch's notifications go: to this link's own objects. */
    val dispatcher: LinkDispatcher = LinkDispatcher(this)

    /** The public calls on this watch (settings, alarms, time, health and workout reads, texts, tide, ...): all on this link. */
    val api: WatchApi by lazy { WatchApi(this) }

    init {
        connection.setup.busy = { transfers.busy }
        connection.setup.afterSetup = { transfers.workouts.onSetupDone(it) }
        // The setup is over on this link (47 01, done on a kind without it, or ended by the step watchdog): its hold ends.
        connection.setup.onSetupOver = { setupLink -> endSetupHold(setupLink = setupLink) }
        // A new setup asks for the button info again: an answer of the last connection is not this one's.
        connection.setup.onReset = { button.forgetAnswer() }
        // Whether the end of the setup writes the time: the app's choice for this watch and kind.
        connection.setup.timeAtSetup = { kind -> org.avmedia.gshockapi.casio.TimeAtSetup.decide(key, kind) }
        connection.setup.timeWhenAsked = { live -> org.avmedia.gshockapi.casio.TimeAtSetup.watchAsks(key, live) }
        // A watch busy when its link came: the setup's writes wait for a clear 0x28 ([org.avmedia.gshockapi.io.WatchQuiet]).
        connection.setup.watchBusy = { org.avmedia.gshockapi.io.WatchQuiet.setupHeld(key) }
        // A held setup's 0x28: the app's verdict (its safety net counts), and the end of the app's hold starts it.
        connection.setup.busyAfter = { frame -> org.avmedia.gshockapi.io.WatchQuiet.busyAfter(key, frame) }
        org.avmedia.gshockapi.io.WatchQuiet.register(key, connection.setup)
        // The end of the setup writes this watch's own time and DST values.
        // [then] runs once the write ended (written or given up): the setup's 0x28 read after the time.
        connection.setup.timeWriter = { then ->
            // This link's own time code, for every model.
            scope.launch {
                try {
                    // One more try when a read or the write did not get through and the watch is still there.
                    for (attempt in 1..TIME_WRITE_TRIES) {
                        val failed = runCatching { time.set() }.exceptionOrNull() ?: break
                        ConnectionKeepAlive.log("time write failed (try $attempt of $TIME_WRITE_TRIES): ${failed.message}")
                        if (attempt == TIME_WRITE_TRIES || state.value != LinkState.READY) break
                        kotlinx.coroutines.delay(timeRetryMs)
                    }
                } finally {
                    runCatching { then() }
                }
            }
        }
    }

    /** This watch's transfer end and last disconnect, apart from every other watch's. */
    val disconnects: org.avmedia.gshockapi.ble.DisconnectReason.Watch = org.avmedia.gshockapi.ble.DisconnectReason.Watch()

    /** This watch's standard heart rate (presence, stream, measurements), apart from every other watch's. */
    val heartRate: org.avmedia.gshockapi.ble.StandardHeartRate.Watch = org.avmedia.gshockapi.ble.StandardHeartRate.Watch()

    /**
     * False once this link left its registry ([WatchLinks.close]), and for the single-watch facade's own link, which no
     * registry tracks: a driver on it fails at once.
     */
    internal var tracked: Boolean
        get() = trackedState.value
        set(value) { trackedState.value = value }

    private val trackedState = kotlinx.coroutines.flow.MutableStateFlow(true)

    /** This watch as a driver's connection: every driver call on it is a job on this link. */
    @get:androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.O)
    val driverConnection: org.avmedia.gshockapi.driver.LinkConnection by lazy { org.avmedia.gshockapi.driver.LinkConnection(this) }

    private var boundModel: String? = null
    private var bound: org.avmedia.gshockapi.driver.BoundWatch? = null

    /**
     * This watch bound to the driver of its model: made the first time it is asked and made again when the model
     * changes. Only a link of a registry has one: on any other it throws [IllegalStateException].
     */
    @get:androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.O)
    val driver: org.avmedia.gshockapi.driver.BoundWatch
        get() {
            checkTracked()
            val model = org.avmedia.gshockapi.driver.DataFile.modelName(watchInfo.name)
            synchronized(this) {
                bound?.takeIf { boundModel == model }?.let { return it }
                return org.avmedia.gshockapi.driver.Drivers.bind(driverConnection).also { bound = it; boundModel = model }
            }
        }

    /** Fails fast when this link is not tracked by a registry ([tracked]). */
    internal fun checkTracked() = check(tracked) {
        "No tracked connection for watch $key: the drivers work only on a link of WatchLinks (watch(address))"
    }

    /**
     * The events of this watch's driver, bound again whenever this watch's model changes. Each watch has its own: a
     * subscriber names its watch ([WatchApi.events]), never "the current one". It never fails for want of a driver: it
     * ends when this link leaves its registry, and a link no registry tracks (the single-watch one) has none, so it
     * ends at once. A collector started when the link opens ([WatchLinks.eachLink]) runs as long as the link.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @get:androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.O)
    val events: kotlinx.coroutines.flow.Flow<org.avmedia.gshockapi.driver.WatchEvent> by lazy {
        // The model as the link's state or the watch's name changes (a link opened before its watch is named binds later).
        val ofModel = kotlinx.coroutines.flow.combine(state, watchInfo.names) { _, name -> org.avmedia.gshockapi.driver.DataFile.modelName(name) }
            .distinctUntilChanged()
            .flatMapLatest { if (tracked) driver.events else kotlinx.coroutines.flow.emptyFlow() }
        // Unit marks the end: this link is not tracked (any more).
        kotlinx.coroutines.flow.merge(trackedState.filter { !it }.map { Unit }, ofModel)
            .takeWhile { it !is Unit }
            .filterIsInstance<org.avmedia.gshockapi.driver.WatchEvent>()
    }

    /** How often this link dropped: what was started before a drop (a text in several chunks) sees that it is on another link now. */
    @Volatile var drops: Int = 0
        private set

    /** How long the setup's time write waits before its second try; a test seam. */
    @Volatile internal var timeRetryMs: Long = 3_000L

    /** One request or write as a command job (fire and forget unless the result is awaited). */
    fun command(handle: GetSetMode, data: ByteArray, onDisconnect: OnDisconnect = OnDisconnect.WAIT): Deferred<JobOutcome<Outcome>> =
        submit(JobSpec("%s 0x%02X".format(handle.name.lowercase(), (data.firstOrNull()?.toInt() ?: 0) and 0xFF), COMMANDS, JobPriority.COMMAND, onDisconnect = onDisconnect, settleMs = JobSpec.COMMAND_SETTLE_MS)) {
            exchange(handle, data)
        }

    /**
     * [command] for a frame that is made when its turn comes ([frame] may wait: a time is stamped right before it goes
     * out, not when it was asked behind other writes). [onAck] hears how long a write that got through took.
     */
    fun command(handle: GetSetMode, code: Int, onAck: (Long) -> Unit = {}, frame: suspend () -> ByteArray): Deferred<JobOutcome<Outcome>> =
        submit(JobSpec("%s 0x%02X".format(handle.name.lowercase(), code and 0xFF), COMMANDS, JobPriority.COMMAND, settleMs = JobSpec.COMMAND_SETTLE_MS)) {
            val data = frame()
            val start = System.nanoTime()
            exchange(handle, data).also { if (it.ok) onAck((System.nanoTime() - start) / 1_000_000L) }
        }

    /** Extra steps of the setup after the subscriptions (protocol reads and writes), run inside the setup job. */
    @Volatile var protocolSetup: suspend JobScope.() -> Unit = {}

    /** How long this link's subscriptions may take ([SUBSCRIBE_BUDGET_MS]); a test seam. */
    @Volatile internal var subscribeBudgetMs: Long = SUBSCRIBE_BUDGET_MS

    /** A subscription that failed faster than this is tried once more ([SUBSCRIBE_FAST_FAIL_MS]); a test seam. */
    @Volatile internal var subscribeFastFailMs: Long = SUBSCRIBE_FAST_FAIL_MS

    /** Characteristic subscriptions that failed in the last setup, for the log. */
    @Volatile var failedSubscriptions: List<UUID> = emptyList()
        private set

    fun <T> submit(spec: JobSpec, block: suspend JobScope.() -> T): Deferred<JobOutcome<T>> = jobs.submit(spec, block)

    /**
     * A long transfer (LifeLog, workouts, tide) as one background job on this link: it holds the link between its
     * boundaries and gives way at them, and one transfer runs at a time. A drop ends it. [quiet]: it starts only after
     * the settle of the jobs before it ([JobSpec.COMMAND_SETTLE_MS] after a command, [JobSpec.TRANSFER_SETTLE_MS] after a
     * LifeLog or workout read), and its own end keeps the next quiet transfer waiting [JobSpec.TRANSFER_SETTLE_MS].
     */
    fun <T> transfer(name: String, deadlineMs: Long, quiet: Boolean = false, block: suspend JobScope.() -> T): Deferred<JobOutcome<T>> {
        // Several watches: one transfer over all links at a time ([TransferGate]); with one watch it starts at once.
        if (!org.avmedia.gshockapi.io.TransferGate.active()) return submitTransfer(name, deadlineMs, quiet, block)
        val what = "$name of ${watchInfo.name.ifBlank { key }} ($key)"
        return scope.async { org.avmedia.gshockapi.io.TransferGate.run(what) { submitTransfer(name, deadlineMs, quiet, block).await() } }
    }

    private fun <T> submitTransfer(name: String, deadlineMs: Long, quiet: Boolean, block: suspend JobScope.() -> T): Deferred<JobOutcome<T>> =
        submit(
            JobSpec(
                name, TRANSFERS, JobPriority.BACKGROUND, deadlineMs, OnDisconnect.CANCEL,
                settleMs = if (quiet) JobSpec.TRANSFER_SETTLE_MS else 0L, startsQuiet = quiet,
            ),
        ) {
            // The watch ends the link about 51 s after a transfer by itself: its disconnect is told apart by this time.
            try { block() } finally { disconnects.onTransferEnded() }
        }

    /**
     * The GATT is up and its services are known. The setup runs as one job before every other: each subscription after
     * the previous one's descriptor write result, then [protocolSetup]. Nothing else writes until it ended.
     */
    fun onGattReady(): Deferred<JobOutcome<Unit>> {
        linkUpMs = System.currentTimeMillis()
        // A stretch of the last link ends here; work still running from it is carried into this link's stretch.
        fast.newLink()
        holdForWatchSetup()
        return setupJob()
    }

    /**
     * How long the connection setup holds the short interval at most when its end does not come ([SETUP_HOLD_MS]); a
     * test seam, read when the GATT is ready.
     */
    @Volatile internal var setupHoldMs: Long = SETUP_HOLD_MS

    private val setupHoldLock = Any()

    /** While the setup's hold runs ([holdForWatchSetup]): its own number, the setup's link number at its start, its deadline. */
    private var setupHold: Long? = null
    private var setupHoldLink = 0
    private var setupHolds = 0L
    private var setupHoldDeadline: kotlinx.coroutines.Job? = null

    /**
     * The connection setup holds the short interval from the GATT until the setup is over on this link: `47 01` (a link
     * the watch made, kind 13 or 14), the setup done on a kind that gets no `47 01` (a link the phone made), the step
     * watchdog's end, the link's end, or [setupHoldMs] as a backstop. Field 0.1.487: the hold covered only the
     * subscriptions; the rest of the setup stayed short only while other work happened to hold the link, so on a relink
     * with nothing else to do the stretch ended and the idle shape was asked while the watch still set up.
     */
    private fun holdForWatchSetup() {
        endSetupHold()
        val ms = setupHoldMs
        val deadline: kotlinx.coroutines.Job
        // Taken and noted under one lock: a drop or close in between finds it and lets it go.
        synchronized(setupHoldLock) {
            val n = ++setupHolds
            fast.acquire(LinkSpeedHold.CONNECTION_SETUP)
            setupHold = n
            setupHoldLink = connection.setup.linkNumber
            deadline = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                kotlinx.coroutines.delay(ms)
                if (endSetupHold(hold = n)) {
                    ConnectionKeepAlive.log(String.format(java.util.Locale.US, "Link: the connection setup's hold ends: its end did not come in %.1f s", ms / 1000.0))
                }
            }
            setupHoldDeadline = deadline
        }
        deadline.start()
    }

    /**
     * Ends the connection setup's hold; true when it was held. [setupLink]: only when it is the hold of that setup link
     * (a late end of an earlier link's setup leaves this one alone); [hold]: only that hold (its own deadline).
     */
    private fun endSetupHold(setupLink: Int? = null, hold: Long? = null): Boolean {
        synchronized(setupHoldLock) {
            val held = setupHold ?: return false
            if (setupLink != null && setupLink != setupHoldLink) return false
            if (hold != null && hold != held) return false
            setupHold = null
            if (hold == null) setupHoldDeadline?.cancel()
            setupHoldDeadline = null
        }
        fast.release()
        return true
    }

    private fun setupJob(): Deferred<JobOutcome<Unit>> = jobs.linkUp {
        // A new link: no answer of the last one is given again.
        rawSettings.forgetAnswers()
        fast.hold(LinkSpeedHold.CONNECTION_SETUP) {
            val g = gatt
            val failed = mutableListOf<UUID>()
            // The loop stays inside the setup job's deadline, so the failed ones are always said.
            val until = System.currentTimeMillis() + subscribeBudgetMs
            suspend fun subscribeInTime(uuid: UUID): Boolean {
                val left = until - System.currentTimeMillis()
                return left > 0 && (kotlinx.coroutines.withTimeoutOrNull(left) { g.subscribe(uuid) } ?: false)
            }
            for (uuid in g.notifiable()) {
                val started = System.currentTimeMillis()
                if (subscribeInTime(uuid)) continue
                val name = uuid.toString().substring(4, 8)
                // One more try after a quick refusal (a descriptor write can fail while the phone bonds): without it no
                // answer of that characteristic comes on this link. Not after a timeout: the stack is stuck then.
                if (System.currentTimeMillis() - started < subscribeFastFailMs) {
                    org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("subscription to $name failed, tried once more")
                    kotlinx.coroutines.delay(SUBSCRIBE_RETRY_DELAY_MS)
                    if (subscribeInTime(uuid)) continue
                }
                failed += uuid
            }
            failedSubscriptions = failed
            if (failed.isNotEmpty()) {
                org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
                    "subscriptions failed on this link: ${failed.joinToString { it.toString().substring(4, 8) }}; the link goes on without their notifications",
                )
            }
            protocolSetup()
        }
    }

    /** The link dropped (the watch may come back by itself): its jobs wait or end, the next `0x10` answer starts a new setup. */
    fun onGattLost() {
        linkDownMs = System.currentTimeMillis()
        drops++
        endSetupHold()
        rawSettings.forgetAnswers()
        notifications.linkEnded()
        jobs.linkDown("The link to the watch was closed.")
        connection.setup.onLinkLost()
        conditions.reset()
        // A LifeLog read in progress ends with the link (it must not run its setup on the next one).
        transfers.lifeLog.onLinkLost()
    }

    /** A notification of this link's watch: a read that waits may take it as its answer. */
    fun onNotification(characteristic: UUID, bytes: ByteArray) {
        connection.setup.onFrame()
        frames.onNotification(characteristic, bytes)
    }

    internal fun close() {
        tracked = false
        endSetupHold()
        jobs.close("The link to the watch was closed.")
        // Its frame loop ends too (it held this link on the registry's scope for as long as the process lived).
        frames.close("The link to the watch was closed.")
    }
}

/** How long the subscriptions of a link may take, inside the setup job's [WatchJobQueue.SETUP_DEADLINE_MS]. */
private const val SUBSCRIBE_BUDGET_MS = 25_000L

/**
 * The backstop of the connection setup's hold when the setup's end does not come: as long as the setup's step watchdog
 * ([org.avmedia.gshockapi.casio.ConnectionSetup.STEP_TIMEOUT_MS]) waits for one step.
 */
private const val SETUP_HOLD_MS = org.avmedia.gshockapi.casio.ConnectionSetup.STEP_TIMEOUT_MS

/** A subscription that failed faster than this was refused (not stuck): it is tried once more. */
private const val SUBSCRIBE_FAST_FAIL_MS = 2_000L

/** The pause before that second try. */
private const val SUBSCRIBE_RETRY_DELAY_MS = 300L

/** The setup's time write: the first try and one more. */
private const val TIME_WRITE_TRIES = 2

/** The source of the link's own commands (the setup, the keep-alive and the single-watch API): one source, first asked first run. */
private val COMMANDS = JobSource.System("single-watch API")

/** The source of the link's long transfers (LifeLog, workouts, tide). */
private val TRANSFERS = JobSource.System("transfer")

/**
 * The links of every watch the phone talks to, by key (the stable watch id; the address until that exists). No current
 * or default link: every caller names its watch.
 */
class WatchLinks(private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
    private val links = ConcurrentHashMap<String, WatchLink>()

    /** The link for [key], created with [gatt] the first time; a later call gives the same link its new GATT. */
    fun open(key: String, gatt: LinkGatt): WatchLink {
        var made = false
        val link = links.computeIfAbsent(key) { made = true; WatchLink(it, gatt, scope) }
        if (made) {
            runCatching { onOpen?.invoke(link) }
            listeners.forEach { runCatching { it(link) } }
        }
        link.gatt = gatt
        return link
    }

    /** Told of each link made (the app gives it its workout store, keyed by the link's watch). */
    @Volatile var onOpen: ((WatchLink) -> Unit)? = null

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(WatchLink) -> Unit>()

    /**
     * [listener] for each link: every one open now, then each one made later, once per link (its sinks, its signals, a
     * collector of its [WatchLink.events], which ends when the link closes). Any number of listeners; close the result
     * to stop hearing of new links.
     */
    fun eachLink(listener: (WatchLink) -> Unit): AutoCloseable {
        // Added before the links open now are told, so a link made meanwhile is not missed; [seen] tells each link once.
        val seen = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<WatchLink, Boolean>())
        val once: (WatchLink) -> Unit = { if (seen.add(it)) listener(it) }
        listeners += once
        links.values.forEach { runCatching { once(it) } }
        return AutoCloseable { listeners.remove(once) }
    }

    operator fun get(key: String): WatchLink? = links[key]

    /** The public calls on the watch of [key], null when no link of that key is open. */
    fun api(key: String): WatchApi? = links[key]?.api

    fun all(): List<WatchLink> = links.values.toList()

    /** Forgets [link] itself, never another one opened under its key; its caller closes it. False when it is not here. */
    internal fun forget(link: WatchLink): Boolean = links.remove(link.key, link)

    /** Ends every job of [key] and forgets the link. */
    fun close(key: String) {
        links.remove(key)?.close()
    }
}

/** A GATT that is not there: every write fails. */
internal object NoGatt : LinkGatt {
    override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean = false
}
