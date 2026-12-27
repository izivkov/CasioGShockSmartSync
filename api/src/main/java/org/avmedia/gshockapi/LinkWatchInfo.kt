package org.avmedia.gshockapi

import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.map

/**
 * What one link's watch is: its name, model, address and the model's features. Each link has its own, so a second
 * watch never reads the first one's model. Made only by its [org.avmedia.gshockapi.link.WatchLink]; the model tables
 * stay in [WatchInfo].
 */
@RequiresApi(Build.VERSION_CODES.O)
class LinkWatchInfo internal constructor() {
    private val states = kotlinx.coroutines.flow.MutableStateFlow<WatchInfo.State?>(null)

    private var current: WatchInfo.State?
        get() = states.value
        set(value) { states.value = value }

    /** This watch's name as it changes ("" until known): its link binds its driver again when the model changes. */
    internal val names: kotlinx.coroutines.flow.Flow<String> = states.map { it?.name.orEmpty() }

    internal val state: WatchInfo.State get() = current ?: WatchInfo.State().also { current = it }

    val name: String get() = state.name
    val shortName: String get() = state.shortName
    val model: WatchInfo.WatchModel get() = state.model

    /** The features of this watch's model (GENERIC until its name is known). */
    val info: WatchInfo.ModelInfo get() = state.info

    // Each model feature of this watch, by the name the single-watch [WatchInfo] reads it (`watch(address).info.alarmCount`).
    val worldCitiesCount: Int get() = info.worldCitiesCount
    val dstCount: Int get() = info.dstCount
    val alarmCount: Int get() = info.alarmCount
    val hasAutoLight: Boolean get() = info.hasAutoLight
    val hasReminders: Boolean get() = info.hasReminders
    val shortLightDuration: String get() = info.shortLightDuration
    val longLightDuration: String get() = info.longLightDuration
    val weekLanguageSupported: Boolean get() = info.weekLanguageSupported
    val hasWorldCities: Boolean get() = info.worldCities
    val hasTemperature: Boolean get() = info.hasTemperature
    val hasBatteryLevel: Boolean get() = info.hasBatteryLevel
    val batteryLevelLowerLimit: Int get() = info.batteryLevelLowerLimit
    val batteryLevelUpperLimit: Int get() = info.batteryLevelUpperLimit
    val alwaysConnected: Boolean get() = info.alwaysConnected
    val keepsConnection: Boolean get() = info.keepsConnection
    val findButtonUserDefined: Boolean get() = info.findButtonUserDefined
    val hasPowerSavingMode: Boolean get() = info.hasPowerSavingMode
    val hasDoNotDisturb: Boolean get() = info.hasDoNotDisturb
    val chimeInSettings: Boolean get() = info.chimeInSettings
    val vibrate: Boolean get() = info.vibrate
    val hasHealthFunctions: Boolean get() = info.hasHealthFunctions
    val hasMessages: Boolean get() = info.hasMessages
    val hasDateFormat: Boolean get() = info.hasDateFormat
    val hasHomeTime: Boolean get() = info.hasHomeTime
    val hasMultipleFonts: Boolean get() = info.hasMultipleFonts
    val hasStepCounter: Boolean get() = info.hasStepCounter
    val hasStepCounterMock: Boolean get() = info.hasStepCounterMock
    val hasNewTimeFormat: Boolean get() = info.hasNewTimeFormat
    val hasTimeAdjustment: Boolean get() = info.hasTimeAdjustment
    val confirmsConnection: Boolean get() = info.confirmsConnection
    val hasSecondDial: Boolean get() = info.hasSecondDial
    val hasFineWatchCondition: Boolean get() = info.hasFineWatchCondition
    val hasTimeFormat: Boolean get() = info.hasTimeFormat
    val hasHourlyChime: Boolean get() = info.hasHourlyChime
    val hasLongTimerKey: Boolean get() = info.hasLongTimerKey
    val hasExerciseProfile: Boolean get() = info.hasExerciseProfile
    val hasExcersiseProfile: Boolean get() = info.hasExerciseProfile
    val settingsSize: Int get() = info.settingsSize
    val hasScratchpad: Boolean get() = info.hasScratchpad
    val hasTimer: Boolean get() = info.hasTimer
    val hasLight: Boolean get() = info.hasLight
    val hasOperationTone: Boolean get() = info.hasOperationTone
    val hasWatchSettings: Boolean get() = info.hasWatchSettings
    val hasTimeAdjustmentMinutes: Boolean get() = info.hasTimeAdjustmentMinutes
    val hasAppNotifications: Boolean get() = info.hasAppNotifications
    val protocol: org.avmedia.gshockapi.protocols.WatchProtocol get() = info.protocol

    /** How many faces this watch has (faces 1 to the count); 0 when it has no face setting (the model table's count for its name). */
    val faceCount: Int get() = state.faceCount

    /** True when this watch shows phone notifications; [serviceFound] null while its characteristics are not known: the model decides. */
    fun showsAppNotifications(serviceFound: Boolean?): Boolean = (serviceFound ?: true) && hasAppNotifications

    /** Empty until the connection code set it. */
    val address: String get() = current?.address ?: ""

    /** The watch's Bluetooth name is known: model and features follow from it (the address is set again after it). */
    fun setNameAndModel(name: String) {
        current = WatchInfo.buildState(name)
    }

    fun setAddress(address: String) {
        current = state.copy(address = address)
    }

    fun reset() {
        current = null
    }

    internal fun setModelForTest(name: String) = setNameAndModel(name)
}
