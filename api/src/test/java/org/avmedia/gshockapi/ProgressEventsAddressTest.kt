package org.avmedia.gshockapi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Two watches' events of the same name: each action sees the watch and payload its event was sent with. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProgressEventsAddressTest {
    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun eachDeliveryCarriesItsOwnWatch() {
        val seen = mutableListOf<Pair<String?, Any?>>()
        val name = "TestDisconnect" + System.nanoTime()
        val sub = ProgressEvents.subscribe(arrayOf(EventAction(name) { seen += ProgressEvents.getAddress(name) to ProgressEvents.getPayload(name) }))
        ProgressEvents.onNext(name, "a", "AA:00")
        ProgressEvents.onNext(name, "b", "BB:00")
        ProgressEvents.onNext(name, "c")
        sub.close()
        assertEquals(listOf<Pair<String?, Any?>>("AA:00" to "a", "BB:00" to "b", null to "c"), seen)
        // Outside a delivery: the last one sent.
        assertEquals(null, ProgressEvents.getAddress(name))
        assertEquals("c", ProgressEvents.getPayload(name))
    }
}
