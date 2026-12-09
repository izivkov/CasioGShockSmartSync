package org.avmedia.gshockGoogleSync.h5600

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capability mapping: a watch the library resolves to the DW-H5600 model gets every entry. A build without the H5600 health
 * functions leaves out the health entries only: the watch is still an H5600. Any other watch gets nothing.
 */
class H5600CapabilitiesTest {
    private val healthEntries = setOf(H5600Feature.HEALTH, H5600Feature.WATCH_HEALTH_SETTINGS, H5600Feature.WORKOUT_SETTINGS)
    private val otherEntries = setOf(
        H5600Feature.WATCH_FACE,
        H5600Feature.TIDE,
        H5600Feature.SMART_ALARM,
        H5600Feature.NOTIFICATION_SETTINGS,
        H5600Feature.DEVICE_INFO,
    )

    private fun available(facts: H5600WatchFacts) = H5600Feature.values().filter { H5600Capabilities.isAvailable(it, facts) }.toSet()

    @Test fun everyEntryIsClassified() {
        assertEquals(
            "a new H5600Feature needs a decision here and in H5600Capabilities",
            H5600Feature.values().toSet(),
            healthEntries + otherEntries,
        )
    }

    @Test fun anH5600WithItsHealthGetsEveryEntry() {
        assertEquals(H5600Feature.values().toSet(), available(H5600WatchFacts(isH5600 = true, healthEnabled = true)))
    }

    @Test fun anH5600InABuildWithoutHealthKeepsEverythingButHealth() {
        assertEquals(otherEntries, available(H5600WatchFacts(isH5600 = true, healthEnabled = false)))
    }

    @Test fun anotherWatchGetsNothingWhateverTheBuild() {
        assertEquals(emptySet<H5600Feature>(), available(H5600WatchFacts(isH5600 = false, healthEnabled = true)))
        assertEquals(emptySet<H5600Feature>(), available(H5600WatchFacts(isH5600 = false, healthEnabled = false)))
        assertEquals(emptySet<H5600Feature>(), available(H5600WatchFacts.NONE))
    }

    @Test fun theRegistryAsksAboutTheWatchThatIsConnectedNow() {
        var facts = H5600WatchFacts.NONE
        val registry = FactsFeatureRegistry { facts }
        assertFalse(registry.isAvailable(H5600Feature.WATCH_FACE))

        facts = H5600WatchFacts(isH5600 = true) // a reconnect to another watch
        assertTrue(registry.isAvailable(H5600Feature.WATCH_FACE))
        assertTrue(registry.isAvailable(H5600Feature.HEALTH))

        facts = H5600WatchFacts.NONE
        assertFalse(registry.isAvailable(H5600Feature.WATCH_FACE))
    }

    @Test fun anAppWithoutH5600SupportOffersNothing() {
        assertEquals(emptySet<H5600Feature>(), H5600Feature.values().filter { NoH5600Features.isAvailable(it) }.toSet())
    }
}
