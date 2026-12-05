package org.avmedia.gshockGoogleSync.watch

import org.avmedia.gshockGoogleSync.h5600.H5600Feature
import org.avmedia.gshockGoogleSync.ui.alarms.smartAlarmShownFor
import org.avmedia.gshockGoogleSync.ui.watchhealth.isH5600Watch
import org.avmedia.gshockapi.WatchInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The H5600 feature registry gives the same answer as the checks the screens make today, for every kind of watch. Until the
 * screens ask the registry, this test is what keeps the two from drifting apart.
 */
class H5600ShadowMappingTest {
    @After fun tearDown() = WatchInfo.reset()

    private val watches = listOf(
        "DW-H5600", "DW-GH5600", "GM-H5600", "GBX-H5600", // the H5600 family
        "GBD-H2000", // the DW-H5600 model, but not in the family
        "GBD-H1000", "GBD-100", "GW-B5600", "GMW-B5000", "DW-B5600", "ABL-100", "ABL-100WE", "OCW-S400", "OCW-S7000", "GA-B2100",
        "Some Other Watch",
    ).map { "CASIO $it" }

    /** What each screen checks today. */
    private fun today(feature: H5600Feature): Boolean = when (feature) {
        // HealthViewModel.isDwH5600() (private): the model, not the family.
        H5600Feature.HEALTH -> WatchInfo.model == WatchInfo.WatchModel.DW_H5600
        // SettingsScreen: the five rows of WatchHealthLinks show together.
        H5600Feature.WATCH_FACE,
        H5600Feature.TIDE,
        H5600Feature.WATCH_HEALTH_SETTINGS,
        H5600Feature.WORKOUT_SETTINGS,
        H5600Feature.NOTIFICATION_SETTINGS,
        -> isH5600Watch()
        // The Alarms tab.
        H5600Feature.SMART_ALARM -> smartAlarmShownFor(WatchInfo.name)
    }

    private fun registry(feature: H5600Feature) = WatchInfoH5600Features.registry.isAvailable(feature)

    @Test fun theRegistryAnswersAsTheScreensDoForEveryWatch() {
        for (watch in watches) {
            WatchInfo.setNameAndModel(watch)
            for (feature in H5600Feature.values()) {
                assertEquals("$watch, $feature", today(feature), registry(feature))
            }
        }
    }

    @Test fun theFamilyGetsEveryEntry() {
        for (watch in listOf("DW-H5600", "DW-GH5600", "GM-H5600", "GBX-H5600")) {
            WatchInfo.setNameAndModel("CASIO $watch")
            assertEquals(watch, H5600Feature.values().toSet(), H5600Feature.values().filter { registry(it) }.toSet())
        }
    }

    @Test fun aWatchOfTheModelOutsideTheFamilyGetsOnlyTheHealthScreen() {
        WatchInfo.setNameAndModel("CASIO GBD-H2000")
        assertEquals(setOf(H5600Feature.HEALTH), H5600Feature.values().filter { registry(it) }.toSet())
    }

    @Test fun otherWatchesGetNothing() {
        for (watch in listOf("ABL-100", "GW-B5600", "OCW-S400", "Some Other Watch")) {
            WatchInfo.setNameAndModel("CASIO $watch")
            assertEquals(watch, emptySet<H5600Feature>(), H5600Feature.values().filter { registry(it) }.toSet())
        }
    }

    @Test fun withNoWatchConnectedThereAreNoEntries() {
        WatchInfo.reset()
        assertEquals(emptySet<H5600Feature>(), H5600Feature.values().filter { registry(it) }.toSet())
    }

    @Test fun theRegistryFollowsAReconnectToAnotherWatch() {
        WatchInfo.setNameAndModel("CASIO ABL-100")
        assertEquals(false, registry(H5600Feature.WATCH_FACE))
        WatchInfo.setNameAndModel("CASIO DW-H5600")
        assertEquals(true, registry(H5600Feature.WATCH_FACE))
    }
}
