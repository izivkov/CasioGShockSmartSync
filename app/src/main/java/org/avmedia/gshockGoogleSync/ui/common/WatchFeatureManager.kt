package org.avmedia.gshockGoogleSync.ui.common

import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.avmedia.gshockGoogleSync.session.SessionManager
import org.avmedia.gshockGoogleSync.watch.WatchInfoH5600Features
import org.avmedia.gshockapi.WatchInfo
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

interface IWatchFeatureManager {
    fun isFeatureSupported(featureId: String): Boolean
    fun isCardSupported(cardId: String): Boolean
    fun getString(featureId: String): String?
    fun getWatchName(): String
    fun getAlarmCount(): Int
}

@Singleton
class WatchFeatureManager @Inject constructor(
    sessionManager: SessionManager
) : IWatchFeatureManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val refreshCounter = mutableIntStateOf(0)

    init {
        // WatchInfo is a global the library fills in as the watch reports itself. Bump the counter
        // whenever the session learns the watch name or finishes setup so observers re-read it.
        scope.launch {
            sessionManager.sessionState
                .map { it.watch.name to it.isSetupComplete }
                .distinctUntilChanged()
                .collect { refreshCounter.intValue++ }
        }
    }

    // To support a new WatchInfo feature: add one line here.
    private val featureMap = mapOf(
        "locale.date_format" to { WatchInfo.hasDateFormat },
        "locale.time_format" to { WatchInfo.hasTimeFormat },
        "locale.week_language" to { WatchInfo.weekLanguageSupported },
        "settings.power_saving" to { WatchInfo.hasPowerSavingMode },
        "settings.do_not_disturb" to { WatchInfo.hasDoNotDisturb },
        "settings.multiple_fonts" to { WatchInfo.hasMultipleFonts },
        "light.auto_light" to { WatchInfo.hasAutoLight },
        "light.duration" to { WatchInfo.hasLight },
        "operation_tone.sound" to { WatchInfo.hasOperationTone },
        "operation_tone.vibrate" to { WatchInfo.vibrate },
        "time.battery" to { WatchInfo.hasBatteryLevel },
        "time.world_cities" to { WatchInfo.hasWorldCities },
        "time.home_time" to { WatchInfo.hasHomeTime },
        "time.temperature" to { WatchInfo.hasTemperature },
        "actions.find_phone" to { WatchInfo.findButtonUserDefined },
        "actions.reminders" to { WatchInfo.hasReminders },
        // An H5600 in a build without H5600 support is no step counter: its steps come as a LifeLog, and reading it as a counter would start a transfer.
        "time.step_counter" to { WatchInfo.hasStepCounter && !WatchInfoH5600Features.isUnsupportedWatch() },
        "alarms.chime" to { WatchInfo.chimeInSettings },
        "time_adjustment.supported" to { WatchInfo.hasTimeAdjustment },
        "time_adjustment.always_connected" to { WatchInfo.alwaysConnected },
        "time_adjustment.minutes" to { WatchInfo.hasTimeAdjustmentMinutes },
        "time.timer" to { WatchInfo.hasTimer },
        "alarms" to { WatchInfo.alarmCount > 0 },
        "actions.configurable" to { WatchInfo.hasScratchpad },
        "settings.watch_settings" to { WatchInfo.hasWatchSettings }
    )

    // To support a new WatchInfo string field: add one line here.
    private val stringMap = mapOf(
        "light.short_duration" to { WatchInfo.shortLightDuration },
        "light.long_duration" to { WatchInfo.longLightDuration }
    )

    // To group features under one card: add/extend one line here.
    // A cardId with no entry (or an empty list) falls back to "always supported" —
    // see isCardSupported below.
    private val cardGroups = mapOf(
        "locale_card" to listOf("locale.date_format", "locale.time_format", "locale.week_language"),
        "power_saving_card" to listOf("settings.power_saving"),
        "font_card" to listOf("settings.multiple_fonts"),
        "light_card" to listOf("light.auto_light", "light.duration"),
        "operation_tone_card" to listOf("operation_tone.sound", "operation_tone.vibrate"),
        "step_counter_card" to listOf("time.step_counter"),
        "time_adjustment_card" to listOf("time_adjustment.supported", "time_adjustment.always_connected"),
        "home_time_card" to listOf("time.home_time"),
        "battery_temperature_card" to listOf("time.battery", "time.temperature")
    )

    override fun isFeatureSupported(featureId: String): Boolean {
        refreshCounter.intValue // Observe for recomposition

        // If it's a card group, delegate to isCardSupported to ensure entire card hides
        if (cardGroups.containsKey(featureId)) {
            return isCardSupported(featureId)
        }

        val lookup = featureMap[featureId]
        if (lookup == null) {
            Timber.w("isFeatureSupported: unknown featureId '$featureId' — defaulting to supported=true")
        }
        val supported = lookup?.invoke() ?: true
        Timber.d("isFeatureSupported: id=$featureId, supported=$supported (Watch: ${WatchInfo.model})")
        return supported
    }

    override fun isCardSupported(cardId: String): Boolean {
        refreshCounter.intValue // Observe for recomposition
        val features = cardGroups[cardId]
        if (features == null) {
            Timber.w("isCardSupported: unknown cardId '$cardId' — defaulting to supported=true")
            return true
        }
        val supported = features.any { isFeatureSupported(it) }
        Timber.d("isCardSupported: id=$cardId, supported=$supported")
        return supported
    }

    override fun getString(featureId: String): String? {
        refreshCounter.intValue // Observe for recomposition
        val lookup = stringMap[featureId]
        if (lookup == null) {
            Timber.w("getString: unknown featureId '$featureId'")
        }
        return lookup?.invoke()
    }

    override fun getWatchName(): String {
        refreshCounter.intValue // Observe for recomposition
        return WatchInfo.name
    }

    override fun getAlarmCount(): Int {
        refreshCounter.intValue // Observe for recomposition
        return WatchInfo.alarmCount
    }
}