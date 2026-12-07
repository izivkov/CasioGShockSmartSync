package org.avmedia.gshockGoogleSync.watch

import org.avmedia.gshockGoogleSync.h5600.FactsFeatureRegistry
import org.avmedia.gshockGoogleSync.h5600.H5600FeatureRegistry
import org.avmedia.gshockGoogleSync.h5600.H5600WatchFacts
import org.avmedia.gshockapi.WatchInfo

/**
 * The one place that decides whether a watch is an H5600. The model the library's [WatchInfo] resolves the watch to decides,
 * never a list of names in the app.
 */
object WatchInfoH5600Features {
    /** The connected watch. */
    fun facts(): H5600WatchFacts = H5600WatchFacts(isH5600 = WatchInfo.model == WatchInfo.WatchModel.DW_H5600)

    val registry: H5600FeatureRegistry = FactsFeatureRegistry { facts() }

    /** True when the connected watch is an H5600. */
    fun isH5600Watch(): Boolean = facts().isH5600

    /** A device name seen before any connection (a background read starts from an advertisement): the model it resolves to decides. */
    fun isH5600Name(watchName: String): Boolean = WatchInfo.isH5600(watchName)
}
