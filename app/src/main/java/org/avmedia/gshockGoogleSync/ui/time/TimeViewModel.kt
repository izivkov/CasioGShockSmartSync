package org.avmedia.gshockGoogleSync.ui.time

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.avmedia.gshockGoogleSync.ActionContainer
import org.avmedia.gshockGoogleSync.R
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.avmedia.gshockGoogleSync.scratchpad.TimeSettingsStorage
import org.avmedia.gshockGoogleSync.session.ChangeTracker
import org.avmedia.gshockGoogleSync.session.ComponentId
import org.avmedia.gshockGoogleSync.session.SessionManager
import org.avmedia.gshockGoogleSync.ui.actions.WatchTimeUpdater
import org.avmedia.gshockGoogleSync.ui.common.AppSnackbar
import org.avmedia.gshockGoogleSync.ui.common.IWatchFeatureManager
import org.avmedia.gshockGoogleSync.utils.LocalDataStorage
import org.avmedia.gshockGoogleSync.voice.VoiceCommandManager
import org.avmedia.gshockGoogleSync.voice.VoiceDispatcher
import org.avmedia.gshockGoogleSync.voice.VoiceSpeechFeedback
import org.avmedia.gshockapi.EventAction
import org.avmedia.gshockapi.ProgressEvents
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

private const val FEATURE_HOME_TIME = "time.home_time"
private const val FEATURE_TIMER = "time.timer"

data class TimeState(
    val timer: Int = 0,
    val homeTime: String = "",
    val batteryLevel: Int = 0,
    val temperature: Int = 0,
    val watchName: String = "",
    val timeZoneOption: TimeSettingsStorage.TimeZoneOption = TimeSettingsStorage.TimeZoneOption.SYSTEM,
    val timeOffset: Long = 0L,
    val isListening: Boolean = false,
    val isVoiceCommandSupported: Boolean = false,
    val isVoiceVerbose: Boolean = true,
    val isSendingTime: Boolean = false,
    /** True while the values shown are the stored ones and the watch is being read. */
    val updating: Boolean = false,
    /** True while the watch values shown are the stored ones, not yet confirmed by the watch on this link. */
    val fromStore: Boolean = false,
    /** When the stored values were saved, epoch millis; 0 = not known. */
    val storedAtMs: Long = 0L,
)

sealed interface TimeAction {
    data class SetTimer(val hours: Int, val minutes: Int, val seconds: Int) : TimeAction
    data class UpdateTimer(val timeMs: Int) : TimeAction
    data object SendTimeToWatch : TimeAction
    data object RefreshState : TimeAction
    data class SetTimeZoneOption(val option: TimeSettingsStorage.TimeZoneOption) : TimeAction
    data class SetVoiceVerbose(val enabled: Boolean) : TimeAction
    data object StartVoiceCommand : TimeAction
}

/** The longest the Time screen waits for the watch values before it stops showing "Updating...". */
internal const val READ_LIMIT_MS = 30_000L

@HiltViewModel
class TimeViewModel @Inject constructor(
    private val api: GShockRepository,
    private val timeSettingsStorage: TimeSettingsStorage,
    private val watchTimeUpdater: WatchTimeUpdater,
    private val watchFeatureManager: IWatchFeatureManager,
    private val voiceCommandManager: VoiceCommandManager,
    private val voiceDispatcher: VoiceDispatcher,
    private val voiceSpeechFeedback: VoiceSpeechFeedback,
    private val actionContainer: ActionContainer,
    private val sessionManager: SessionManager,
    @param:ApplicationContext private val appContext: Context
) : ViewModel() {

    private val snapshots = HomeSnapshotStore(org.avmedia.gshockGoogleSync.watch.AppStores.LocalKeyValueStore(appContext))

    // The first frame comes from the stored values; the watch is read in the background ([refreshState]).
    private val _state = MutableStateFlow(
        HomeSnapshotStore.firstState(
            runCatching { snapshots.load(org.avmedia.gshockapi.WatchInfo.getAddress()) }.getOrNull(),
            TimeState(isVoiceVerbose = runCatching { LocalDataStorage.getVoiceVerbose(appContext) }.getOrDefault(true)),
        )
    )
    val state = _state.asStateFlow()
    private val openedAt = System.currentTimeMillis()
    private var firstReadLogged = false

    // Compares the timer with the value last read from, or sent to, the watch.
    private val timerChanges = ChangeTracker<Int>(ComponentId.TIMER, sessionManager)

    /** True while the timer differs from what is on the watch. */
    val isTimerModified: StateFlow<Boolean> = sessionManager.isPendingSaveFlow(ComponentId.TIMER)
        .stateIn(viewModelScope, SharingStarted.Eagerly, sessionManager.isPendingSave(ComponentId.TIMER))

    private var eventSubscription: AutoCloseable? = null
    private var saveJob: Job? = null

    init {
        refreshState()
        setupEventSubscription()
    }

    private fun setupEventSubscription() {
        eventSubscription = ProgressEvents.subscribe(
            arrayOf(
                EventAction("TimerUpdated") {
                    val payload = ProgressEvents.getPayload("TimerUpdated") as? Int
                    if (payload != null) {
                        _state.update { it.copy(timer = payload) }
                        timerChanges.setBaseline(payload, payload)
                    } else {
                        refreshState()
                    }
                }
            )
        )
    }

    fun onAction(action: TimeAction) {
        when (action) {
            is TimeAction.SetTimer -> {
                val newTimer = action.hours * 3600 + action.minutes * 60 + action.seconds
                _state.update { it.copy(timer = newTimer) }
                timerChanges.update(newTimer)
            }

            is TimeAction.UpdateTimer -> viewModelScope.launch {
                val setTimerAction =
                    actionContainer.getAction(ActionContainer.SetTimerAction::class.java)
                if (setTimerAction.shouldRun(ActionContainer.RunEnvironment.DIRECT_INVOCATION)) {
                    // Disable the Send button right away; it is re-enabled only if the send fails.
                    val sent = _state.value.timer
                    val previousBaseline = timerChanges.baseline()
                    timerChanges.setBaseline(sent, sent)
                    if (!setTimerAction.runWithTimer(appContext, action.timeMs)) {
                        timerChanges.setBaseline(previousBaseline, _state.value.timer)
                    }
                }
            }

            TimeAction.SendTimeToWatch -> {
                if (_state.value.isSendingTime) return
                _state.update { it.copy(isSendingTime = true) }
                viewModelScope.launch {
                    runCatching {
                        watchTimeUpdater.updateTime()
                        readState() // wait for the read-back, so the button stays disabled until it's done
                    }.onFailure { e ->
                        AppSnackbar(e.message ?: "Api Error")
                    }
                    // The button stays disabled until the time is set and read back.
                    _state.update { it.copy(isSendingTime = false) }
                }
            }

            TimeAction.RefreshState -> refreshState()

            is TimeAction.SetTimeZoneOption -> {
                val offset = calculateOffset(action.option)
                _state.update { it.copy(timeZoneOption = action.option, timeOffset = offset) }
                timeSettingsStorage.setTimeZoneOption(action.option)

                saveJob?.cancel()
                saveJob = viewModelScope.launch {
                    delay(0)
                    timeSettingsStorage.save()
                    saveJob = null
                }
            }

            is TimeAction.SetVoiceVerbose -> {
                _state.update { it.copy(isVoiceVerbose = action.enabled) }
                viewModelScope.launch {
                    LocalDataStorage.setVoiceVerbose(appContext, action.enabled)
                }
            }

            TimeAction.StartVoiceCommand -> startVoiceCommand()
        }
    }

    private fun startVoiceCommand() {
        if (!voiceCommandManager.isRecognitionAvailable()) {
            AppSnackbar(appContext.getString(R.string.voice_recognition_unavailable))
            return
        }

        _state.update { it.copy(isListening = true) }

        val startListening = {
            viewModelScope.launch {
                // Grace period for the audio system to switch from TTS to mic
                delay(100)
                voiceCommandManager.startListening(
                    onResult = { text ->
                        _state.update { it.copy(isListening = false) }
                        voiceDispatcher.dispatch(text)
                    },
                    onError = { error ->
                        _state.update { it.copy(isListening = false) }
                        AppSnackbar(error)
                    }
                )
            }
        }

        if (_state.value.isVoiceVerbose) {
            voiceSpeechFeedback.speak("Tell me what to do or say 'Help'") { startListening() }
        } else {
            startListening()
        }
    }

    private fun calculateOffset(option: TimeSettingsStorage.TimeZoneOption): Long =
        SolarTimeHelper.calculateTimeOffset(appContext, option)

    override fun onCleared() {
        eventSubscription?.close()
        saveJob?.let {
            saveJob?.cancel()
            viewModelScope.launch {
                timeSettingsStorage.save()
            }
        }
    }

    private fun refreshState() {
        // Automatic refresh (screen opened, event): a failed read keeps the old values and is only logged.
        // The Home Assistant push reads the watch at the same moment as this screen, and a read that
        // loses that race is not an error the owner can act on. The Send button still reports its own errors.
        viewModelScope.launch { readState(silent = true) }
    }

    private suspend fun readState(silent: Boolean = false) {
        _state.update { it.copy(updating = true) }
        // A read that waits for a link that is away gives up after a while: "Updating..." never stays.
        runCatching { kotlinx.coroutines.withTimeout(READ_LIMIT_MS.milliseconds) {
            timeSettingsStorage.load()
            val option = timeSettingsStorage.getTimeZoneOption()
            val offset = calculateOffset(option)

            val timer = if (watchFeatureManager.isFeatureSupported(FEATURE_TIMER)) api.getTimer() else 0
            timerChanges.setBaseline(timer, timer)
            val homeTime = if (watchFeatureManager.isFeatureSupported(FEATURE_HOME_TIME)) api.getHomeTime() else ""
            val batteryLevel = api.getBatteryLevel()
            val temperature = api.getWatchTemperature()
            val watchName = api.getWatchName()
            val isVoiceCommandSupported = voiceCommandManager.isRecognitionAvailable() &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val isVoiceVerbose = LocalDataStorage.getVoiceVerbose(appContext)

            _state.update {
                it.copy(
                    timer = timer,
                    homeTime = homeTime,
                    batteryLevel = batteryLevel,
                    temperature = temperature,
                    watchName = watchName,
                    timeZoneOption = option,
                    timeOffset = offset,
                    isVoiceCommandSupported = isVoiceCommandSupported,
                    isVoiceVerbose = isVoiceVerbose,
                    updating = false,
                    fromStore = false,
                )
            }
            val address = org.avmedia.gshockapi.WatchInfo.getAddress()
            val snapshot = HomeSnapshotStore.of(_state.value)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { snapshots.save(address, snapshot) } }
            if (!firstReadLogged) {
                firstReadLogged = true
                // The time the stored values were on screen before the watch's came in (the first frame waits for none).
                org.avmedia.gshockGoogleSync.log.AppLog.log(
                    org.avmedia.gshockGoogleSync.log.LogSource.App,
                    "Home screen: watch values after ${System.currentTimeMillis() - openedAt} ms, stored values shown at once",
                )
            }
            Unit
        } }.onFailure {
            // The watch did not answer: the stored values stay marked as stored, never passing for fresh.
            _state.update { s -> HomeSnapshotStore.afterFailedRead(s) }
            if (silent) timber.log.Timber.w(it, "Time screen refresh failed") else AppSnackbar("Api Error")
        }
    }
}