package org.avmedia.gshockGoogleSync.h5600

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The capability mapping: a watch the library resolves to the DW-H5600 model gets every entry, any other watch none. */
class H5600CapabilitiesTest {
    private fun available(facts: H5600WatchFacts) = H5600Feature.values().filter { H5600Capabilities.isAvailable(it, facts) }.toSet()

    @Test fun anH5600ModelGetsEveryEntry() {
        assertEquals(H5600Feature.values().toSet(), available(H5600WatchFacts(isH5600 = true)))
    }

    @Test fun anotherWatchGetsNothing() {
        assertEquals(emptySet<H5600Feature>(), available(H5600WatchFacts(isH5600 = false)))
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
