package org.avmedia.gshockGoogleSync.watch

import org.avmedia.gshockGoogleSync.h5600.FactsFeatureRegistry
import org.avmedia.gshockGoogleSync.h5600.H5600FeatureRegistry
import org.avmedia.gshockGoogleSync.h5600.H5600WatchFacts
import org.avmedia.gshockapi.WatchInfo

/**
 * The one place that decides whether a watch is an H5600. The model the library's [WatchInfo] resolves the watch to decides,
 * never a list of names in the app.
 *
 * It is also where the build-time switch lands: the app sets [enabled] from its `H5600_ENABLED` build setting when it starts.
 * With it off, no watch is an H5600 as far as the app is concerned (no entry, no background read, no H5600 values), and a
 * connected H5600 is not read as a step counter either ([isUnsupportedWatch]): reading it that way would start a LifeLog
 * transfer of up to three minutes.
 */
object WatchInfoH5600Features {
    /** Set by the app when it starts; true unless the build was made without H5600 support. */
    @Volatile
    var enabled: Boolean = true

    /** The connected watch. */
    fun facts(): H5600WatchFacts = H5600WatchFacts(isH5600 = enabled && WatchInfo.model == WatchInfo.WatchModel.DW_H5600)

    val registry: H5600FeatureRegistry = FactsFeatureRegistry { facts() }

    /** True when the connected watch is an H5600 this build supports. */
    fun isH5600Watch(): Boolean = facts().isH5600

    /** A device name seen before any connection (a background read starts from an advertisement): the model it resolves to decides. */
    fun isH5600Name(watchName: String): Boolean = enabled && WatchInfo.isH5600(watchName)

    /** True when the connected watch is an H5600 and this build was made without H5600 support: it must not be read as a step counter. */
    fun isUnsupportedWatch(): Boolean = !enabled && WatchInfo.model == WatchInfo.WatchModel.DW_H5600
}
