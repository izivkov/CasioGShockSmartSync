package org.avmedia.gshockGoogleSync.h5600

/** H5600 feature entries owned by the dedicated support module. */
enum class H5600Feature {
    HEALTH,
    WATCH_FACE,
    TIDE,
    SMART_ALARM,
    WORKOUT_SETTINGS,
    NOTIFICATION_SETTINGS,
}

/** Capability-facing surface used by the generic app to discover H5600 screens. */
interface H5600FeatureRegistry {
    fun isAvailable(feature: H5600Feature): Boolean
}
