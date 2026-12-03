package org.avmedia.gshockapi.ble

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async

class StandardHeartRateTest {
    private fun u(s: String) = UUID.fromString(s)

    private val h5600 = listOf(
        StandardHeartRate.Service(u("00001800-0000-1000-8000-00805f9b34fb"), listOf(u("00002a00-0000-1000-8000-00805f9b34fb") to listOf("READ"))),
        StandardHeartRate.Service(u("26eb000d-b012-49a8-b1f8-394fb2032b0f"), listOf(u("26eb0023-b012-49a8-b1f8-394fb2032b0f") to listOf("WRITE", "NOTIFY"))),
        StandardHeartRate.Service(u("00001801-0000-1000-8000-00805f9b34fb"), emptyList()),
    )

    @Test fun tableLineNamesEveryCharacteristicAndTheHeartRateService() {
        assertEquals("1800: 2a00 READ; 26eb000d: 26eb0023 WRITE|NOTIFY; 1801: -; heart rate service 180d: no", StandardHeartRate.tableLine(h5600))
        val w = StandardHeartRate.Watch()
        w.onDiscovery(h5600)
        assertFalse(w.present)
        val withHrs = h5600 + StandardHeartRate.Service(StandardHeartRate.SERVICE, listOf(StandardHeartRate.MEASUREMENT to listOf("NOTIFY")))
        assertTrue(StandardHeartRate.tableLine(withHrs).endsWith("180d: 2a37 NOTIFY; heart rate service 180d: yes"))
        w.onDiscovery(withHrs)
        assertTrue(w.present)
        w.onDiscovery(emptyList())
    }

    @Test fun measurementInEightAndSixteenBits() {
        assertEquals(72, StandardHeartRate.bpm(byteArrayOf(0x00, 72)))
        assertEquals(300, StandardHeartRate.bpm(byteArrayOf(0x01, 0x2C, 0x01)))
        assertNull(StandardHeartRate.bpm(byteArrayOf(0x01, 0x2C)))
        assertNull(StandardHeartRate.bpm(byteArrayOf(0x00, 0x00)))
        assertNull(StandardHeartRate.bpm(byteArrayOf(0x00)))
    }

    @Test fun measurementSubscribedOnlyWhileAStreamIsWanted() = kotlinx.coroutines.runBlocking {
        val other = u("26eb0023-b012-49a8-b1f8-394fb2032b0f")
        val all = listOf(other, StandardHeartRate.MEASUREMENT)
        val w = StandardHeartRate.Watch()
        w.stream(false)
        assertEquals(listOf(other), w.subscribable(all))
        // Not connected (no service known): kept as wanted for the next link's setup.
        assertFalse(w.stream(true))
        assertTrue(w.wanted)
        assertEquals(all, w.subscribable(all))
        w.stream(false)
        assertFalse(w.wanted)
    }

    /** Two watches: each one's presence, stream and measurements stay on its own link. */
    @Test fun eachWatchHasItsOwnHeartRate() = kotlinx.coroutines.runBlocking {
        val links = org.avmedia.gshockapi.link.testLinks()
        val a = org.avmedia.gshockapi.link.readyLink(links, "A", org.avmedia.gshockapi.link.FakeGatt())
        val b = org.avmedia.gshockapi.link.readyLink(links, "B", org.avmedia.gshockapi.link.FakeGatt())
        val withHrs = h5600 + StandardHeartRate.Service(StandardHeartRate.SERVICE, listOf(StandardHeartRate.MEASUREMENT to listOf("NOTIFY")))
        a.heartRate.onDiscovery(withHrs)
        b.heartRate.onDiscovery(h5600)
        assertTrue(a.heartRate.present)
        assertFalse(b.heartRate.present)
        val asked = mutableListOf<String>()
        a.heartRate.control = { on -> asked += "A $on"; true }
        b.heartRate.control = { on -> asked += "B $on"; true }
        assertTrue(a.api.heartRate.stream(true))
        assertTrue(a.heartRate.wanted)
        assertFalse(b.heartRate.wanted)
        assertEquals(listOf("A true"), asked)
        val gotA = mutableListOf<Int>()
        val gotB = mutableListOf<Int>()
        a.heartRate.sink = { v, _ -> gotA += v }
        b.heartRate.sink = { v, _ -> gotB += v }
        val firstOfA = async(kotlinx.coroutines.Dispatchers.Default) { a.heartRate.measurements.first() }
        val firstOfB = async(kotlinx.coroutines.Dispatchers.Default) { b.heartRate.measurements.first() }
        kotlinx.coroutines.delay(100)
        a.heartRate.onMeasurement(byteArrayOf(0x00, 72), 1L)
        b.heartRate.onMeasurement(byteArrayOf(0x00, 90), 2L)
        assertEquals(listOf(72), gotA)
        assertEquals(listOf(90), gotB)
        assertEquals(72 to 1L, kotlinx.coroutines.withTimeout(2_000) { firstOfA.await() })
        assertEquals(90 to 2L, kotlinx.coroutines.withTimeout(2_000) { firstOfB.await() })
    }
}
