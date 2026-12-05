package org.avmedia.gshockGoogleSync.h5600

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every capability mapping: which entries a watch gets, written out so that a new entry forces a decision. */
class H5600CapabilitiesTest {
    private val familyEntries = setOf(
        H5600Feature.WATCH_FACE,
        H5600Feature.TIDE,
        H5600Feature.WATCH_HEALTH_SETTINGS,
        H5600Feature.SMART_ALARM,
        H5600Feature.WORKOUT_SETTINGS,
        H5600Feature.NOTIFICATION_SETTINGS,
    )

    private fun available(facts: H5600WatchFacts) = H5600Feature.values().filter { H5600Capabilities.isAvailable(it, facts) }.toSet()

    @Test fun everyEntryIsClassified() {
        assertEquals(
            "a new H5600Feature needs a decision here and in H5600Capabilities",
            H5600Feature.values().toSet(),
            familyEntries + H5600Feature.HEALTH,
        )
    }

    @Test fun aWatchOfTheFamilyWithALifeLogGetsEveryEntry() {
        assertEquals(H5600Feature.values().toSet(), available(H5600WatchFacts(inH5600Family = true, hasLifeLog = true)))
    }

    @Test fun aWatchOfTheFamilyWithoutALifeLogGetsNoHealthScreen() {
        assertEquals(familyEntries, available(H5600WatchFacts(inH5600Family = true, hasLifeLog = false)))
    }

    @Test fun aWatchWithALifeLogOutsideTheFamilyGetsOnlyTheHealthScreen() {
        assertEquals(setOf(H5600Feature.HEALTH), available(H5600WatchFacts(inH5600Family = false, hasLifeLog = true)))
    }

    @Test fun anotherWatchGetsNothing() {
        assertEquals(emptySet<H5600Feature>(), available(H5600WatchFacts(inH5600Family = false, hasLifeLog = false)))
        assertEquals(emptySet<H5600Feature>(), available(H5600WatchFacts.NONE))
    }

    @Test fun theRegistryAsksAboutTheWatchThatIsConnectedNow() {
        var facts = H5600WatchFacts.NONE
        val registry = FactsFeatureRegistry { facts }
        assertFalse(registry.isAvailable(H5600Feature.WATCH_FACE))

        facts = H5600WatchFacts(inH5600Family = true, hasLifeLog = true) // a reconnect to another watch
        assertTrue(registry.isAvailable(H5600Feature.WATCH_FACE))
        assertTrue(registry.isAvailable(H5600Feature.HEALTH))

        facts = H5600WatchFacts.NONE
        assertFalse(registry.isAvailable(H5600Feature.WATCH_FACE))
    }

    @Test fun anAppWithoutH5600SupportOffersNothing() {
        assertEquals(emptySet<H5600Feature>(), H5600Feature.values().filter { NoH5600Features.isAvailable(it) }.toSet())
    }
}
