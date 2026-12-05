package org.avmedia.gshockGoogleSync.watch

import org.avmedia.gshockGoogleSync.h5600.FactsFeatureRegistry
import org.avmedia.gshockGoogleSync.h5600.H5600FeatureRegistry
import org.avmedia.gshockGoogleSync.h5600.H5600WatchFacts
import org.avmedia.gshockapi.WatchInfo

/**
 * The H5600 feature registry of the connected watch, from the library's watch information. It is the one place that turns a
 * watch name or model into H5600 capabilities. For now it only shadows the checks the screens still make themselves
 * (`isH5600Watch()`, `smartAlarmShownFor()`, the Health screen's model check); [H5600ShadowMappingTest] holds the two together.
 */
object WatchInfoH5600Features {
    fun facts(): H5600WatchFacts = H5600WatchFacts(
        inH5600Family = WatchInfo.isH5600Family(WatchInfo.name),
        hasLifeLog = WatchInfo.model == WatchInfo.WatchModel.DW_H5600,
    )

    val registry: H5600FeatureRegistry = FactsFeatureRegistry { facts() }
}
