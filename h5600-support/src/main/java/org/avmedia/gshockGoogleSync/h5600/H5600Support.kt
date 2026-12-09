package org.avmedia.gshockGoogleSync.h5600

/** H5600 feature entries owned by the dedicated support module. */
enum class H5600Feature {
    /** The Health screen's LifeLog content: the day, the history and the workouts. A health entry. */
    HEALTH,
    WATCH_FACE,
    TIDE,
    /** The heart-rate and body settings of the watch. A health entry. */
    WATCH_HEALTH_SETTINGS,
    SMART_ALARM,
    /** The activity (workout) settings of the watch. A health entry. */
    WORKOUT_SETTINGS,
    NOTIFICATION_SETTINGS,

    /** What the watch reports about itself over the H5600 channel: battery, temperature, firmware. Not health data. */
    DEVICE_INFO,
}

/** Capability-facing surface used by the generic app to discover H5600 screens. */
interface H5600FeatureRegistry {
    fun isAvailable(feature: H5600Feature): Boolean
}
