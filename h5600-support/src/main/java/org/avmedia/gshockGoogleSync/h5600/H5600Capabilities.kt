package org.avmedia.gshockGoogleSync.h5600

/**
 * What the connected watch is, as far as the H5600 entries care. The app fills it in from the library's watch information, so
 * this module never reads a model name.
 *
 * The two facts are not the same set: the library maps a few more names to the DW-H5600 model than it lists in the H5600
 * family (GBD-H2000 is one), and the current app checks use the model for the Health screen and the family for the rest.
 */
data class H5600WatchFacts(
    /** The watch belongs to the H5600 family (the watches with the watch face, tide, smart alarm and health settings). */
    val inH5600Family: Boolean,
    /** The watch is of the DW-H5600 model: it has a LifeLog the Health screen shows. */
    val hasLifeLog: Boolean,
) {
    companion object {
        val NONE = H5600WatchFacts(inH5600Family = false, hasLifeLog = false)
    }
}

/** Which H5600 entries a watch gets. Pure. */
object H5600Capabilities {
    fun isAvailable(feature: H5600Feature, facts: H5600WatchFacts): Boolean = when (feature) {
        H5600Feature.HEALTH -> facts.hasLifeLog
        H5600Feature.WATCH_FACE,
        H5600Feature.TIDE,
        H5600Feature.WATCH_HEALTH_SETTINGS,
        H5600Feature.SMART_ALARM,
        H5600Feature.WORKOUT_SETTINGS,
        H5600Feature.NOTIFICATION_SETTINGS,
        -> facts.inH5600Family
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
