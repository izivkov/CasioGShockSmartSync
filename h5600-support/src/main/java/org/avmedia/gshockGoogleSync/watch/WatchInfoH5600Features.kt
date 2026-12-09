package org.avmedia.gshockGoogleSync.watch

import org.avmedia.gshockGoogleSync.h5600.FactsFeatureRegistry
import org.avmedia.gshockGoogleSync.h5600.H5600FeatureRegistry
import org.avmedia.gshockGoogleSync.h5600.H5600WatchFacts
import org.avmedia.gshockapi.WatchInfo

/**
 * The one place that decides whether a watch is an H5600, and whether this build has its health functions. The model the
 * library's [WatchInfo] resolves the watch to decides what a watch is, never a list of names in the app.
 *
 * The build-time switch lands here: the app sets [healthEnabled] from its `H5600_HEALTH_ENABLED` build setting when it starts.
 * With it off the DW-H5600 is still an H5600: it connects, and its time, alarms, smart alarm, watch face, tide, notification
 * settings and device information work as before. Only the health functions are gone (the LifeLog, the Health screen's
 * history and workouts, the health and activity settings, the background read, the health values and capabilities).
 */
object WatchInfoH5600Features {
    /** Set by the app when it starts; true unless the build was made without the H5600 health functions. */
    @Volatile
    var healthEnabled: Boolean = true

    /** The connected watch. */
    fun facts(): H5600WatchFacts = H5600WatchFacts(
        isH5600 = WatchInfo.model == WatchInfo.WatchModel.DW_H5600,
        healthEnabled = healthEnabled,
    )

    val registry: H5600FeatureRegistry = FactsFeatureRegistry { facts() }

    /** True when the connected watch is an H5600, whatever the build has of its health. */
    fun isH5600Watch(): Boolean = facts().isH5600

    /** A device name seen before any connection: the model it resolves to decides. */
    fun isH5600Name(watchName: String): Boolean = WatchInfo.isH5600(watchName)

    /** True when the LifeLog of the watch with this name may be read in the background: an H5600, in a build with its health. */
    fun isHealthReadName(watchName: String): Boolean = healthEnabled && isH5600Name(watchName)

    /**
     * True when the connected watch is an H5600 and this build has no H5600 health. The library still reports a step counter
     * for it, but its steps come as a LifeLog, and reading it as a step counter would start a transfer of up to three minutes:
     * it must not be treated as a step counter.
     */
    fun isHealthDisabledH5600(): Boolean = !healthEnabled && WatchInfo.model == WatchInfo.WatchModel.DW_H5600
}
