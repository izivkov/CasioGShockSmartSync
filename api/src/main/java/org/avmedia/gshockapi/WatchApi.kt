package org.avmedia.gshockapi

import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.casio.ConnectionKeepAlive
import org.avmedia.gshockapi.casio.NotificationSender
import org.avmedia.gshockapi.io.AppInfoIOFunctional
import org.avmedia.gshockapi.io.AppNotificationIOFunctional
import org.avmedia.gshockapi.io.IO
import org.avmedia.gshockapi.io.LinkH5600Settings
import org.avmedia.gshockapi.io.SafeSettingWrite
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.io.TimeAdjustmentInfo
import org.avmedia.gshockapi.io.WatchConditionIO
import org.avmedia.gshockapi.io.WorkoutRunResult
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.model.Alarm
import org.avmedia.gshockapi.model.Event
import org.avmedia.gshockapi.model.ExerciseProfile
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.model.StepCounterData
import org.avmedia.gshockapi.model.WatchFaceItem
import org.avmedia.gshockapi.model.WorkoutSession
import org.avmedia.gshockapi.protocols.H5600Protocol
import org.avmedia.gshockapi.protocols.WatchProtocol
import timber.log.Timber
import java.time.ZoneId

/**
 * The public calls on one watch: every read, write and answer runs on that watch's own [WatchLink], never on another
 * watch's. Reached by the watch's key: `links.api(key)`, `links[key]?.api` or `GShockAPI.watch(key)`; made only by
 * its link.
 *
 * Every model runs on its own link: the GW-B5600 and MTG-B1000 time code, the Oceanus script and the exercise profile
 * included.
 */
@RequiresApi(Build.VERSION_CODES.O)
class WatchApi internal constructor(private val link: WatchLink) {
    /** The key of this watch in its registry. */
    val key: String get() = link.key

    /** What this watch is (name, model, address, its model's features). */
    val info: LinkWatchInfo get() = link.watchInfo

    /** This watch's standard heart rate: its presence, its stream and its own measurements. */
    val heartRate: org.avmedia.gshockapi.ble.StandardHeartRate.Watch get() = link.heartRate

    /** This watch's transfer end and last disconnect. */
    val disconnects: org.avmedia.gshockapi.ble.DisconnectReason.Watch get() = link.disconnects

    private val protocol: WatchProtocol get() = link.watchInfo.info.protocol

    // Connection start

    /**
     * The per-watch part of a connection's start: app information, the button info, the decision on it
     * ([InitCheck.decide]) and, when the connection carries on, the model's own first steps. It belongs to the link that
     * is up when it starts: when that one ends, it ends ([InitCheck.Decision.linkEnded]).
     */
    suspend fun initialize(): InitCheck.Decision = initialize(linkNumber)

    /** The number of this watch's link now: every link that comes up, and every end of one, has another. */
    internal val linkNumber: Int get() = link.connection.setup.linkNumber

    /** Whether the link [number] is still the one up. */
    private fun isOn(number: Int): Boolean =
        linkNumber == number && link.state.value != org.avmedia.gshockapi.link.LinkState.DISCONNECTED

    /** [initialize] of the link [number]: an answer, a kind or a silence of a later link is never taken for this one's. */
    internal suspend fun initialize(number: Int): InitCheck.Decision {
        val decision = if (isOn(number)) whileOn(number) { initializeOn(number) } else null
        if (decision != null && isOn(number)) return decision
        return InitCheck.linkEnded().also { it.log?.let(ConnectionKeepAlive::log) }
    }

    /** [block]'s result, or null as soon as the link [number] is no longer up: [block] is cancelled then. */
    private suspend fun <T : Any> whileOn(number: Int, block: suspend () -> T): T? = coroutineScope {
        val work = async { block() }
        val watch = launch {
            while (isOn(number)) delay(LINK_POLL_MS)
            work.cancel()
        }
        try {
            work.await()
        } catch (cancelled: CancellationException) {
            // The caller's own cancellation, or one that is not the link's end, goes on as it is.
            currentCoroutineContext().ensureActive()
            if (isOn(number)) throw cancelled
            null
        } finally {
            watch.cancel()
        }
    }

    private suspend fun initializeOn(number: Int): InitCheck.Decision {
        try {
            if (withTimeoutOrNull(INITIALIZATION_REQUEST_TIMEOUT_MS) { getAppInfo() } == null) {
                Timber.w("Timed out waiting for app info; continuing watch initialization")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.e(error, "Failed to read app info; continuing watch initialization")
        }
        var button =
            try {
                Timber.i("Requesting watch button info")
                withTimeoutOrNull(InitCheck.BUTTON_TIMEOUT_MS) { getPressedButton() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.e(error, "Failed to read button info")
                null
            }
        val setup = link.connection.setup
        // A watch that answered other frames on this link but not the kind yet is slow (a long interval), not silent:
        // one more wait for the kind answer before the link is released.
        if (button == null && setup.lastKind == null && setup.framesThisLink > 0) {
            ConnectionKeepAlive.log("No kind answer yet, but the watch sent ${setup.framesThisLink} frames on this link: waiting ${InitCheck.SLOW_EXTRA_MS / 1000} s more")
            withTimeoutOrNull(InitCheck.SLOW_EXTRA_MS) { while (setup.lastKind == null) kotlinx.coroutines.delay(100) }
            // The kind answer came late: the button info is asked once more.
            if (setup.lastKind != null) button = runCatching { withTimeoutOrNull(InitCheck.BUTTON_TIMEOUT_MS) { getPressedButton() } }
                .onFailure { if (it is CancellationException) throw it }.getOrNull()
        }
        val decision = InitCheck.decide(button, setup.isAutomaticConnect(), kindKnown = setup.lastKind != null, framesSeen = setup.framesThisLink)
        // What was read above is this link's only while it is still up.
        if (!isOn(number)) return InitCheck.linkEnded()
        decision.log?.let {
            if (decision.error == null) Timber.i(it) else Timber.w(it)
            ConnectionKeepAlive.log(it)
        }
        if (decision.complete && decision.error == null) {
            Timber.i("Watch button info received: $button")
            try {
                protocol.onInitialized(link)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.e(error, "Watch protocol initialization failed")
            }
        }
        return decision
    }

    // Connection setup

    /** True when this watch connected by itself (connection kind 13 or 14): nobody pressed a button. */
    val automaticConnect: Boolean get() = link.connection.setup.isAutomaticConnect()

    /** True once this watch's setup of the current connection is done (its first writes after a connection). */
    val setupDone: Boolean get() = link.connection.setup.watchSetupDone

    /** This watch's connection setup now: the kind of connection (null while not known), automatic, running, done. */
    val connectionSetup: ConnectionSetupState
        get() {
            val setup = link.connection.setup
            return ConnectionSetupState(setup.lastKind, setup.isAutomaticConnect(), setup.isRunning(), setup.watchSetupDone, setup.isEnded())
        }

    /** Waits up to [timeoutMs] in all for this watch's setup to be done (the library's steps idle, the watch's `47 01` in); false when it was not. */
    suspend fun awaitSetup(timeoutMs: Long = link.connection.setup.watchSetupWaitMs): Boolean =
        withTimeoutOrNull(timeoutMs) { link.connection.setup.awaitWatchSetup(timeoutMs) } ?: false

    // Button info

    suspend fun getPressedButton(): IO.WatchButton {
        val value = link.button.request()
        link.button.put(value)
        return value
    }

    fun isActionButtonPressed(): Boolean = link.button.get() == IO.WatchButton.LOWER_RIGHT

    fun isAlwaysConnectedConnectionPressed(): Boolean = link.button.get() == IO.WatchButton.ALLAYS_CONNECTED_CONNECTION

    fun isNormalButtonPressed(): Boolean = link.button.get() == IO.WatchButton.LOWER_LEFT

    fun isAutoTimeStarted(): Boolean = link.button.get() == IO.WatchButton.NO_BUTTON

    fun isFindPhoneButtonPressed(): Boolean = link.button.get() == IO.WatchButton.FIND_PHONE

    // Name, condition, error

    suspend fun getWatchName(): String = link.io.status.requestName()

    suspend fun getError(): String = link.io.status.lastError()

    suspend fun getWatchCondition(): WatchConditionIO.WatchConditionValue =
        link.io.status.requestCondition(protocol.getWatchConditionRequest())

    @Deprecated("Use the watch's driver", ReplaceWith("watch.get(Keys.BATTERY)", "org.avmedia.gshockapi.driver.Keys"), DeprecationLevel.WARNING)
    suspend fun getBatteryLevel(): Int =
        if (isGmwB5000) link.transfers.watchStatus.battery { protocol.getBatteryLevel(link) }.percent else protocol.getBatteryLevel(link)

    // GMW-B5000 family

    /** This watch is of the GMW-B5000 family (`gmw.json`; not the GMW-BZ5000). */
    val isGmwB5000: Boolean get() = org.avmedia.gshockapi.io.GmwB5000.matches(link.watchInfo.name)

    /** The last battery read of a GMW-B5000 family watch on this link, with its source (watch status or 0x28); null before one. */
    val lastGmwBattery: org.avmedia.gshockapi.io.GmwBattery? get() = link.transfers.watchStatus.lastBattery

    /** A fresh watch status transfer (GMW-B5000 family): its raw answer, battery bars and time stamp, or why it failed. */
    suspend fun readWatchStatus(): org.avmedia.gshockapi.io.LinkGmwStatus.Read = link.transfers.watchStatus.read()

    /** The GMW-B5000 family's fact checks on this watch: the raw 28, the watch status, 18, the 1D frames, 11 and 20. */
    suspend fun gmwProbe(): org.avmedia.gshockapi.io.GmwProbe.Result = org.avmedia.gshockapi.io.GmwProbe.run(link)

    /** The countdown timer's state in this watch's last `18` answer (byte 7), read-only; null when none said it. */
    val timerStatus: org.avmedia.gshockapi.io.TimerStatus? get() = link.io.timer.status

    suspend fun getWatchTemperature(): Int = protocol.getWatchTemperature(link)

    // Time

    @Deprecated("Use the watch's driver", ReplaceWith("watch.get(Keys.dstWatchState(state.state))", "org.avmedia.gshockapi.driver.Keys"), DeprecationLevel.WARNING)
    suspend fun getDSTWatchState(state: IO.DstState): String = link.time.requestDstWatchState(state)

    suspend fun getDSTForWorldCities(cityNumber: Int): String = link.time.requestDstForWorldCities(cityNumber)

    @Deprecated("Use the watch's driver", ReplaceWith("watch.get(Keys.worldCity(cityNumber))", "org.avmedia.gshockapi.driver.Keys"), DeprecationLevel.WARNING)
    suspend fun getWorldCities(cityNumber: Int): String = link.time.requestWorldCities(cityNumber)

    @Deprecated("Use the watch's driver", ReplaceWith("watch.get(Keys.HOME_TIME)", "org.avmedia.gshockapi.driver.Keys"), DeprecationLevel.WARNING)
    suspend fun getHomeTime(): String = protocol.getHomeTime(link)

    /** Sets this watch's time (and its home time zone to [timeZone]); an unknown zone writes nothing. */
    @Deprecated("Use the watch's driver", ReplaceWith("watch.set(Keys.TIME, TimeSync(timeZone, timeMs, offsetFormSystemTime))", "org.avmedia.gshockapi.driver.Keys", "org.avmedia.gshockapi.driver.TimeSync"), DeprecationLevel.WARNING)
    suspend fun setTime(timeZone: String, timeMs: Long? = null, offsetFormSystemTime: Long? = null) {
        if (!ZoneId.getAvailableZoneIds().contains(timeZone)) {
            Timber.e("setTime: Invalid timezone $timeZone passed")
            ProgressEvents.onNext("ApiError", null, link.watchInfo.address.ifEmpty { null })
            return
        }
        link.time.setTimezone(timeZone)
        protocol.setTime(link, timeMs, offset = offsetFormSystemTime)
    }

    suspend fun getTimeAdjustment(): TimeAdjustmentInfo = protocol.getTimeAdjustment(link)

    // Steps and LifeLog (an H5600 reads them with the LifeLog transfer)

    suspend fun getStepCount(peek: Boolean = true): StepCounterData = protocol.getStepCount(link, peek)

    suspend fun getStepSummary(): Int = getStepCount(peek = false).currentDaySteps ?: 0

    /** What this watch's LifeLog read is doing, for a progress line (null when idle). */
    val lifeLogStatus: StateFlow<String?> get() = link.transfers.lifeLog.status

    val isLifeLogActive: Boolean get() = link.transfers.lifeLog.isActive

    // Workouts (H5600 family)

    /** Where this watch's downloaded workouts go; a read starts only with one. True from it: stored. */
    var workoutSink: (suspend (WorkoutSession) -> Boolean)?
        get() = link.transfers.workouts.sink
        set(value) { link.transfers.workouts.sink = value }

    /**
     * [workoutSink] that is told the watch each workout is from: this watch's address when it is known (else its link's
     * key), read when the workout is stored. The app's one sink for every watch, the single-watch link's too.
     */
    fun keepWorkouts(sink: suspend (watch: String, session: WorkoutSession) -> Boolean) {
        workoutSink = { session -> sink(watchId(), session) }
    }

    /**
     * Holds back this watch's hourly workout look after a LifeLog read while [reason] (given this watch's address, else
     * its link's key) says why (words for the log); null lets it run. Workouts the watch flags are read anyway.
     */
    fun holdHourlyWorkoutCheck(reason: (watch: String) -> String?) {
        link.transfers.workouts.hourlyHold = { reason(watchId()) }
    }

    /** This watch's address, else its link's key. */
    private fun watchId(): String = link.watchInfo.address.ifEmpty { link.key }

    val workouts: SharedFlow<WorkoutSession> get() = link.transfers.workouts.workouts

    val workoutStatus: StateFlow<String?> get() = link.transfers.workouts.status

    val isWorkoutReadActive: Boolean get() = link.transfers.workouts.isActive

    /** Reads this watch's new workouts ([userAsked]: the button, at user priority). Null when it did not start. */
    @Deprecated("Use the watch's driver", ReplaceWith("watch.get(Keys.WORKOUTS)", "org.avmedia.gshockapi.driver.Keys"), DeprecationLevel.WARNING)
    suspend fun downloadWorkouts(userAsked: Boolean = true): WorkoutRunResult? = link.transfers.workouts.download(userAsked)

    // Tide (H5600 family)

    /** Sends one tide record to this watch; null when it took it, else the reason. */
    suspend fun sendTide(record: ByteArray): String? = link.transfers.tide.send(record)

    // Timer, alarms, exercise profile, reminders

    suspend fun getTimer(): Int = protocol.getTimer(link)

    fun setTimer(timerValue: Int) = protocol.setTimer(link, timerValue)

    @Deprecated("Use the watch's driver", ReplaceWith("watch.get(Keys.ALARMS)", "org.avmedia.gshockapi.driver.Keys"), DeprecationLevel.WARNING)
    suspend fun getAlarms(): ArrayList<Alarm> = protocol.getAlarms(link)

    @Deprecated("Use the watch's driver", ReplaceWith("watch.set(Keys.ALARMS, alarms)", "org.avmedia.gshockapi.driver.Keys"), DeprecationLevel.WARNING)
    fun setAlarms(alarms: ArrayList<Alarm>) = protocol.setAlarms(link, alarms)

    suspend fun getExerciseProfile(): ExerciseProfile = protocol.getExerciseProfile(link)

    fun setExerciseProfile(profile: ExerciseProfile) = protocol.setExerciseProfile(link, profile)

    suspend fun getEventsFromWatch(): ArrayList<Event> = ArrayList((1..5).map { getEventFromWatch(it) })

    suspend fun getEventFromWatch(eventNumber: Int): Event = link.io.events.request(eventNumber)

    fun setEvents(events: ArrayList<Event>) {
        if (!link.watchInfo.info.hasReminders) {
            Timber.i("setEvents: ${link.watchInfo.model} has no reminders; not written")
            return
        }
        link.io.events.set(events)
    }

    fun clearEvents() {
        if (!link.watchInfo.info.hasReminders) return
        link.io.events.clearAll()
    }

    // Settings

    suspend fun getSettings(): Settings = protocol.getSettings(link)

    fun setSettings(settings: Settings) = protocol.setSettings(link, settings)

    suspend fun getBasicSettings(): Settings = protocol.getBasicSettings(link)

    /** The H5600-family settings (sound, watch face, smart alarm, home location) of this watch. */
    val h5600Settings: LinkH5600Settings get() = link.io.h5600Settings

    suspend fun getWatchFaceItem(): WatchFaceItem? = h5600Settings.getWatchFaceItem()

    suspend fun setWatchFaceItem(item: WatchFaceItem): WatchFaceItem? = h5600Settings.setWatchFaceItem(item)

    suspend fun getH5600WatchFaceNumber(): Int? = h5600Settings.getWatchFaceNumber()

    suspend fun setH5600WatchFaceNumber(face: Int) = h5600Settings.setWatchFaceNumber(face)

    // Settings by key (the watch's driver, see org.avmedia.gshockapi.driver)

    /** This watch bound to its driver: reads and writes are jobs on this watch's link, writes the checked read-modify-write. */
    val driver: org.avmedia.gshockapi.driver.BoundWatch
        get() = link.driver

    /** The events of this watch's driver (its connection changes, buttons, data it sends): this watch's only. */
    val events: kotlinx.coroutines.flow.Flow<org.avmedia.gshockapi.driver.WatchEvent> get() = link.events

    /** True when this watch's driver has [key] (`Keys.AUTO_LIGHT`, ...). */
    fun has(key: org.avmedia.gshockapi.driver.Key<*>): Boolean = driver.has(key)

    /** The value of [key] on this watch; Unsupported (nothing sent) when its driver does not have it. */
    suspend fun <T : Any> get(key: org.avmedia.gshockapi.driver.Key<T>): org.avmedia.gshockapi.driver.DriverResult<T> = driver.get(key)

    /** Writes [value] to [key] on this watch: read, change only its bytes, write, read back. */
    suspend fun <T : Any> set(key: org.avmedia.gshockapi.driver.Key<T>, value: T): org.avmedia.gshockapi.driver.DriverResult<Unit> = driver.set(key, value)

    /** One raw settings frame (`0x45`, `0x4F`, ...) of this watch, null when it did not answer. */
    suspend fun readSettingFrame(code: Int): ByteArray? = link.rawSettings.readFrame(code)

    /**
     * One settings read of this watch by its [request] bytes: the code alone, or several bytes (`54 <activity> <item>`
     * for an activity's item, `2E <unit>` for a tide unit). Waits up to [timeoutMs] for the first answer that starts
     * with the request's code and that [accept] takes; a refusal (`FF`) names its status. [fresh]: sent for this call,
     * never joined to the same request already asked for. Another watch's answer never completes it.
     */
    suspend fun readSetting(
        request: ByteArray,
        timeoutMs: Long = org.avmedia.gshockapi.io.LinkRawSettings.READ_TIMEOUT_MS,
        fresh: Boolean = false,
        accept: (ByteArray) -> Boolean = { true },
    ): org.avmedia.gshockapi.io.LinkRawSettings.Reply = link.rawSettings.read(request, timeoutMs, fresh, accept)

    /** Runs [block] holding this watch's lock of settings frame [code], the one its checked writes of that code hold. */
    suspend fun <T> withSettingLock(code: Int, block: suspend () -> T): T = link.rawSettings.withLock(code, block)

    /** A checked change of the bytes [touched] of the settings frame [code] of this watch. */
    suspend fun modifySetting(code: Int, touched: Set<Int>, change: (ByteArray) -> ByteArray?): SettingWriteResult =
        link.rawSettings.modifySafe(code, touched, change = change)

    /** This watch's checked settings writer; [read] gives the frame a write starts from. */
    fun settingWriter(read: suspend (Int) -> ByteArray? = { link.rawSettings.readFrame(it, fresh = true) }): SafeSettingWrite = link.rawSettings.safeWriter(read)

    // App information and scratchpad

    suspend fun getAppInfo(): String = link.io.appInfo.request()

    suspend fun setScratchpadData(data: ByteArray) {
        if (!link.watchInfo.info.hasScratchpad) {
            Timber.i("setScratchpadData: ${link.watchInfo.model} has no scratchpad; not written")
            return
        }
        link.io.appInfo.setUserData(data)
    }

    suspend fun getScratchpadData(): ByteArray {
        if (!link.watchInfo.info.hasScratchpad) {
            return ByteArray(AppInfoIOFunctional.BUFFER_SIZE - AppInfoIOFunctional.USER_DATA_START_INDEX)
        }
        link.io.appInfo.request()
        return link.io.appInfo.getUserData()
    }

    fun isScratchpadReset(): Boolean = !link.watchInfo.info.hasScratchpad || link.io.appInfo.wasScratchpadReset

    // Phone notifications

    fun sendAppNotification(notification: AppNotification) {
        queueAppNotification(notification)
    }

    @Deprecated("Use the watch's driver", ReplaceWith("watch.set(Keys.NOTIFICATION, notification)", "org.avmedia.gshockapi.driver.Keys"), DeprecationLevel.WARNING)
    suspend fun sendAppNotificationAndWait(notification: AppNotification): NotificationSender.Outcome =
        queueAppNotification(notification).awaitOrDrop()

    /**
     * What the app does for this watch's notification list: [onStart] at each start command of the watch (`3D 00`, `01`,
     * `02`: it sends again what is not on the watch), [onLinkEnded] when the link ended (nothing is on the watch then).
     */
    fun onNotificationSignals(onStart: () -> Unit, onLinkEnded: () -> Unit) {
        link.notifications.gate.onStart = { onStart() }
        link.notifications.onLinkEnded = onLinkEnded
    }

    /**
     * [onNotificationSignals] that is told the watch: this watch's address when it is known (else its link's key), read
     * when the signal comes. The app's one handler for every watch, the single-watch link's too.
     */
    fun onWatchNotificationSignals(onStart: (watch: String) -> Unit, onLinkEnded: (watch: String) -> Unit) =
        onNotificationSignals({ onStart(watchId()) }, { onLinkEnded(watchId()) })

    /** Takes the notification with [id] off the watch's list (the delete frame); the outcome as for a text. */
    suspend fun deleteAppNotification(id: Int): NotificationSender.Outcome =
        queueFrame(AppNotificationIOFunctional.encodeDeletePacket(id)).awaitOrDrop()

    /**
     * Sends [notification] again under its own id (not 0): its delete frame, then the notification, as one unit
     * ([org.avmedia.gshockapi.casio.LinkNotificationSender.sendTogether]), so the watch never keeps the delete without the notification after it.
     * The outcome of the notification, or of the delete when that one failed (the notification is then not sent).
     */
    suspend fun replaceAppNotification(notification: AppNotification): NotificationSender.Outcome {
        require(notification.id != 0) { "a notification sent again needs its id" }
        val frames = listOf(AppNotificationIOFunctional.encodeDeletePacket(notification.id), AppNotificationIOFunctional.encodeNotificationPacket(notification))
        val sender = link.notifications.sender
        sender.spacingMs = if (protocol === H5600Protocol) H5600_TEXT_SPACING_MS else TEXT_SPACING_MS
        val outcomes = sender.sendTogether(frames.map { AppNotificationIOFunctional.xorEncodeBuffer(it, 0xFF) }).awaitOrDrop()
        return outcomes.firstOrNull { it != NotificationSender.Outcome.SENT } ?: outcomes.last()
    }

    /** The awaited outcome; a caller that stops waiting drops the text when it did not go out yet. */
    private suspend fun <T> Deferred<T>.awaitOrDrop(): T =
        try { await() } catch (e: kotlinx.coroutines.CancellationException) { cancel(); throw e }

    private fun queueAppNotification(notification: AppNotification): Deferred<NotificationSender.Outcome> =
        queueFrame(AppNotificationIOFunctional.encodeNotificationPacket(NotificationIds.assign(notification)))

    private fun queueFrame(encoded: ByteArray): Deferred<NotificationSender.Outcome> {
        val encrypted = AppNotificationIOFunctional.xorEncodeBuffer(encoded, 0xFF)
        val sender = link.notifications.sender
        sender.spacingMs = if (protocol === H5600Protocol) H5600_TEXT_SPACING_MS else TEXT_SPACING_MS
        return sender.send(encrypted)
    }

    /** True when this watch shows phone notifications (its model has them and, once known, the characteristic is there). */
    fun supportsAppNotifications(): Boolean =
        (link.gatt.serviceFound(GetSetMode.NOTIFY) ?: true) && link.watchInfo.info.hasAppNotifications

    // Outbound messages

    /** An outbound action (`{action: "GET_ALARMS"}`) carried out on this watch. */
    fun sendMessage(message: String) {
        link.dispatcher.sendToWatch(message)
    }

    fun resetHand() = sendMessage("{action: \"RESET_HAND\", value: \"\"}")

    private companion object {
        const val INITIALIZATION_REQUEST_TIMEOUT_MS = 3_000L

        /** How often a running init looks whether its link is still up. */
        const val LINK_POLL_MS = 100L

        /** An H5600 needs 2 s between two texts, the other models 0.5 s. */
        const val H5600_TEXT_SPACING_MS = 2_000L
        const val TEXT_SPACING_MS = 500L
    }
}

/** One watch's connection setup at one moment ([WatchApi.connectionSetup]). */
data class ConnectionSetupState(
    /** The kind of the last `0x10` answer of this connection; null while it is not known. */
    val kind: Int?,
    /** The watch connected by itself (kind 13 or 14). */
    val automatic: Boolean,
    /** The setup's own steps wait for the watch's answers. */
    val running: Boolean,
    /** The setup of this connection is done. */
    val done: Boolean,
    /**
     * The library's own setup steps of this connection have ended (done, after a deferral or a hold too, or ended by its
     * step watchdog). Not running is not ended: a setup waiting for the kind, deferred or held is not running either.
     */
    val ended: Boolean = false,
)
