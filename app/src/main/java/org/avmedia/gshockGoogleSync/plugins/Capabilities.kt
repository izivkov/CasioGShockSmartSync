package org.avmedia.gshockGoogleSync.plugins

import org.avmedia.gshockGoogleSync.h5600.H5600Feature
import org.avmedia.gshockGoogleSync.watch.WatchInfoH5600Features
import org.avmedia.smartsync.plugin.api.Capability

/** What a watch model has, from the library's model table, as the plugin interface names it. Android-free. */
object Capabilities {
    /** The flags of the model table the mapping reads. */
    data class Model(
        val healthFamily: Boolean,
        val alwaysConnected: Boolean,
        val notifications: Boolean,
        val battery: Boolean,
        val temperature: Boolean,
        val stepCounter: Boolean,
        val homeTime: Boolean,
        val worldCities: Boolean,
        val timer: Boolean,
        val alarms: Boolean,
        val watchSettings: Boolean,
        /** The watch reports itself over the H5600 channel (firmware); not a health capability. */
        val h5600Device: Boolean = false,
    )

    fun of(m: Model): Set<Capability> = buildSet {
        if (m.healthFamily) addAll(HEALTH_FAMILY)
        if (m.h5600Device) add(Capability.FIRMWARE_INFO)
        if (m.alwaysConnected) add(Capability.ALWAYS_CONNECTED)
        if (m.notifications) add(Capability.NOTIFICATIONS)
        if (m.battery) add(Capability.BATTERY)
        if (m.temperature) add(Capability.TEMPERATURE)
        // A watch that counts steps keeps a health log of them: Health Connect needs HEALTH_LOG to write steps.
        if (m.stepCounter) addAll(listOf(Capability.STEPS, Capability.HEALTH_LOG))
        if (m.homeTime) add(Capability.HOME_TIME)
        if (m.worldCities) add(Capability.WORLD_CITIES)
        if (m.timer) add(Capability.TIMER)
        if (m.alarms) add(Capability.ALARMS)
        if (m.watchSettings) add(Capability.WATCH_SETTINGS)
    }

    /** The connected watch's capabilities from the library's model table; [notifications] as the link says. */
    fun connected(notifications: Boolean): Set<Capability> {
        val w = org.avmedia.gshockapi.WatchInfo
        return of(
            Model(
                healthFamily = WatchInfoH5600Features.registry.isAvailable(H5600Feature.HEALTH),
                alwaysConnected = runCatching { w.alwaysConnected }.getOrDefault(false),
                notifications = notifications,
                battery = w.hasBatteryLevel, temperature = w.hasTemperature, stepCounter = w.hasStepCounter && !WatchInfoH5600Features.isHealthDisabledH5600(),
                homeTime = w.hasHomeTime, worldCities = w.hasWorldCities, timer = w.hasTimer,
                alarms = true, watchSettings = w.hasWatchSettings,
                h5600Device = WatchInfoH5600Features.registry.isAvailable(H5600Feature.DEVICE_INFO),
            ),
        )
    }

    /** The DW-H5600 family: the health log and what it carries. */
    val HEALTH_FAMILY = setOf(
        Capability.HEALTH_LOG, Capability.HEART_RATE, Capability.SLEEP, Capability.BLOOD_OXYGEN, Capability.WORKOUTS,
        Capability.HEALTH_SETTINGS, Capability.FIRMWARE_INFO,
    )

    fun names(caps: Set<Capability>): String = caps.map { it.name }.sorted().joinToString(",")

    fun parse(text: String?): Set<Capability> =
        text.orEmpty().split(',').mapNotNull { n -> Capability.entries.firstOrNull { it.name == n.trim() } }.toSet()
}

/** What a watch could do at its last connection, kept per watch by the plugin hub. */
object WatchCapabilities {
    /** Whether [watch] showed app notifications at its last connection; null before its first connection. */
    fun notificationsSupported(context: android.content.Context, watch: String): Boolean? {
        val store = org.avmedia.gshockGoogleSync.watch.AppStores.watchStore(context)
        store.get(watch, PluginHub.KEY_CAPS)?.value?.let { return org.avmedia.smartsync.plugin.api.Capability.NOTIFICATIONS in Capabilities.parse(it) }
        // Before its first connection with this version: what versions before the plugin interface kept.
        return store.get(watch, "ha.push.ok")?.value?.let { it == "yes" }
    }
}
