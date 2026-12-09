package org.avmedia.gshockGoogleSync.h5600

/**
 * What the connected watch is, and what the app was built with, as far as the H5600 entries care. The app fills it in from the
 * library's watch information and its build setting, so this module never reads a watch name: the model the library resolves
 * the watch to decides.
 */
data class H5600WatchFacts(
    /** The library resolves the watch to the DW-H5600 model (DW-H5600, DW-GH5600, GM-H5600, GBX-H5600, GBD-H2000, ...). */
    val isH5600: Boolean,
    /** The app was built with the H5600 health functions. False in a build made without them: the watch is still an H5600. */
    val healthEnabled: Boolean = true,
) {
    companion object {
        val NONE = H5600WatchFacts(isH5600 = false)
    }
}

/**
 * Which H5600 entries a watch gets. Pure. A watch of the H5600 model gets all of them, except that a build without the health
 * functions leaves out the health entries: the watch connects and works as before, it just has no health. A new entry must be
 * classified here.
 */
object H5600Capabilities {
    fun isAvailable(feature: H5600Feature, facts: H5600WatchFacts): Boolean = when (feature) {
        H5600Feature.HEALTH,
        H5600Feature.WATCH_HEALTH_SETTINGS,
        H5600Feature.WORKOUT_SETTINGS,
        -> facts.isH5600 && facts.healthEnabled

        H5600Feature.WATCH_FACE,
        H5600Feature.TIDE,
        H5600Feature.SMART_ALARM,
        H5600Feature.NOTIFICATION_SETTINGS,
        H5600Feature.DEVICE_INFO,
        -> facts.isH5600
    }
}

/** The registry for the watch that is connected now: [facts] is read at every question, because the watch can change. */
class FactsFeatureRegistry(private val facts: () -> H5600WatchFacts) : H5600FeatureRegistry {
    override fun isAvailable(feature: H5600Feature): Boolean = H5600Capabilities.isAvailable(feature, facts())
}

/** The registry of an app without H5600 support: no entry is available. */
object NoH5600Features : H5600FeatureRegistry {
    override fun isAvailable(feature: H5600Feature): Boolean = false
}
