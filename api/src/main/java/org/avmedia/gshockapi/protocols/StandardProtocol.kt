package org.avmedia.gshockapi.protocols

import android.os.Build
import androidx.annotation.RequiresApi
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.io.AlarmsIO
import org.avmedia.gshockapi.io.ExerciseIO
import org.avmedia.gshockapi.io.HomeTimeIOFunctional
import org.avmedia.gshockapi.io.SettingsIO
import org.avmedia.gshockapi.io.StepCounterIO
import org.avmedia.gshockapi.io.TimeAdjustmentIO
import org.avmedia.gshockapi.io.TimeAdjustmentInfo
import org.avmedia.gshockapi.io.TimeIO
import org.avmedia.gshockapi.io.TimerIO
import org.avmedia.gshockapi.io.WatchConditionIO
import org.avmedia.gshockapi.io.WorldCitiesIO
import org.avmedia.gshockapi.model.Alarm
import org.avmedia.gshockapi.model.ExerciseProfile
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.model.StepCounterData
import org.avmedia.gshockapi.utils.Utils

@RequiresApi(Build.VERSION_CODES.O)
open class StandardProtocol : WatchProtocol {
    companion object : StandardProtocol()

    override fun extractKey(data: String): Int? {
        return runCatching { Utils.toIntArray(data)[0] }.getOrNull()
    }

    override fun unwrapPayload(
        data: String,
        key: Int,
    ): String {
        return data
    }

    override suspend fun onInitialized() {
        if (WatchInfo.confirmsConnection) TimeAdjustmentIO.confirmConnection()
    }

    override fun getWatchConditionRequest(): String {
        return "28"
    }

    override suspend fun setTime(
        timeMs: Long?,
        offset: Long?,
    ) {
        // TimeIO owns the complete setup sequence and tailors it to the
        // connected model.  Performing setup here as well used to force a
        // world-city (0x1f) transaction for watches such as the ABL-100WE,
        // which do not implement that register.  The watch replies with
        // FF 81 1F and the actual current-time command never follows.
        TimeIO.set(timeMs, offset)
    }

    override suspend fun getStepCount(peek: Boolean): StepCounterData = StepCounterIO.request(peek)

    override suspend fun getTimer(): Int {
        return TimerIO.request(getTimerRequest())
    }

    override fun setTimer(timerValue: Int) {
        TimerIO.set(timerValue)
    }

    override fun getTimerRequest(): String {
        return "18"
    }

    override fun getTimerSize(): Int {
        return 7
    }

    override suspend fun getHomeTime(): String {
        val raw = WorldCitiesIO.request(0)
        return HomeTimeIOFunctional.parseHomeCity(raw, 2)
    }

    override suspend fun getBatteryLevel(): Int {
        return WatchConditionIO.request(getWatchConditionRequest()).batteryLevel
    }

    override suspend fun getWatchTemperature(): Int {
        return WatchConditionIO.request(getWatchConditionRequest()).temperature
    }

    override suspend fun getAlarms(): ArrayList<Alarm> {
        return AlarmsIO.request()
    }

    override fun setAlarms(alarms: ArrayList<Alarm>) {
        AlarmsIO.set(alarms)
    }

    override suspend fun getExerciseProfile(): ExerciseProfile {
        return ExerciseIO.request()
    }

    override fun setExerciseProfile(profile: ExerciseProfile) {
        ExerciseIO.set(profile)
    }

    override suspend fun getSettings(): Settings {
        // Basic watch settings (0x13) only exist on watches that have them.
        val settings = if (WatchInfo.hasWatchSettings) SettingsIO.request() else Settings()
        val timeAdjustment = TimeAdjustmentIO.request()
        settings.timeAdjustment = timeAdjustment.isTimeAdjustmentSet
        settings.adjustmentTimeMinutes = timeAdjustment.adjustmentTimeMinutes
        return settings
    }

    override fun setSettings(settings: Settings) {
        if (WatchInfo.hasWatchSettings) SettingsIO.set(settings)
        TimeAdjustmentIO.set(settings)
    }

    override suspend fun getBasicSettings(): Settings {
        return if (WatchInfo.hasWatchSettings) SettingsIO.request() else Settings()
    }

    override suspend fun getTimeAdjustment(): TimeAdjustmentInfo {
        return TimeAdjustmentIO.request()
    }
}
