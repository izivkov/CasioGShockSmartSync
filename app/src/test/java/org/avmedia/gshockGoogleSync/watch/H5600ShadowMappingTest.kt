package org.avmedia.gshockGoogleSync.watch

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.avmedia.gshockGoogleSync.h5600.H5600Feature
import org.avmedia.gshockGoogleSync.ui.alarms.smartAlarmShown
import org.avmedia.gshockGoogleSync.ui.watchhealth.isH5600Watch
import org.avmedia.gshockapi.WatchInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The model the library resolves a watch to decides whether it is an H5600: every H5600 entry of the app asks the same
 * registry, and every watch of the DW-H5600 model gets all of them.
 *
 * `WatchInfo.setNameAndModel` publishes the name through `ProgressEvents`, which needs a Main dispatcher: the tests set one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class H5600ShadowMappingTest {
    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After fun tearDown() {
        WatchInfo.reset()
        Dispatchers.resetMain()
    }

    private val h5600Models = listOf("DW-H5600", "DW-GH5600", "GM-H5600", "GBX-H5600", "GBD-H2000")
    private val others = listOf(
        "GBD-H1000", "GBD-100", "GW-B5600", "GMW-B5000", "DW-B5600", "ABL-100", "ABL-100WE", "OCW-S400", "OCW-S7000", "GA-B2100",
        "Some Other Watch",
    )

    private fun entries() = H5600Feature.values().filter { WatchInfoH5600Features.registry.isAvailable(it) }.toSet()

    @Test fun everyWatchOfTheH5600ModelGetsEveryEntry() {
        for (watch in h5600Models) {
            WatchInfo.setNameAndModel("CASIO $watch")
            assertEquals(watch, H5600Feature.values().toSet(), entries())
        }
    }

    @Test fun otherWatchesGetNothing() {
        for (watch in others) {
            WatchInfo.setNameAndModel("CASIO $watch")
            assertEquals(watch, emptySet<H5600Feature>(), entries())
        }
    }

    @Test fun theScreensAskTheSameThing() {
        for (watch in h5600Models + others) {
            WatchInfo.setNameAndModel("CASIO $watch")
            val h5600 = WatchInfo.model == WatchInfo.WatchModel.DW_H5600
            assertEquals(watch, h5600, isH5600Watch())
            assertEquals(watch, h5600, smartAlarmShown())
            assertEquals(watch, h5600, WatchInfoH5600Features.facts().isH5600)
            assertEquals(watch, h5600, entries().isNotEmpty())
        }
    }

    @Test fun withNoWatchConnectedThereAreNoEntries() {
        WatchInfo.reset()
        assertEquals(emptySet<H5600Feature>(), entries())
    }

    @Test fun theRegistryFollowsAReconnectToAnotherWatch() {
        WatchInfo.setNameAndModel("CASIO ABL-100")
        assertFalse(WatchInfoH5600Features.registry.isAvailable(H5600Feature.WATCH_FACE))
        WatchInfo.setNameAndModel("CASIO DW-H5600")
        assertTrue(WatchInfoH5600Features.registry.isAvailable(H5600Feature.WATCH_FACE))
    }

    /** A device name seen before a connection is resolved to its model by the library, as for a connected watch. */
    @Test fun aNameSeenBeforeAConnectionIsDecidedByTheModelToo() {
        for (watch in h5600Models) assertTrue(watch, WatchInfoH5600Features.isH5600Name("CASIO $watch"))
        for (watch in others) assertFalse(watch, WatchInfoH5600Features.isH5600Name("CASIO $watch"))
    }

    @Test fun theNameLookupAgreesWithTheConnectedWatch() {
        for (watch in h5600Models + others) {
            WatchInfo.setNameAndModel("CASIO $watch")
            assertEquals(watch, WatchInfoH5600Features.facts().isH5600, WatchInfoH5600Features.isH5600Name("CASIO $watch"))
        }
    }
}
