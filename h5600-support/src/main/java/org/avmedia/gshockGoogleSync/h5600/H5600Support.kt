package org.avmedia.gshockGoogleSync.h5600

/** H5600 feature entries owned by the dedicated support module. */
enum class H5600Feature {
    /** The Health screen's LifeLog content: the day, the history and the workouts. */
    HEALTH,
    WATCH_FACE,
    TIDE,
    WATCH_HEALTH_SETTINGS,
    SMART_ALARM,
    WORKOUT_SETTINGS,
    NOTIFICATION_SETTINGS,
}

/** Capability-facing surface used by the generic app to discover H5600 screens. */
interface H5600FeatureRegistry {
    fun isAvailable(feature: H5600Feature): Boolean
}
