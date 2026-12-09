package org.avmedia.gshockGoogleSync.h5600

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A LifeLog transfer belongs to the connection that began it. When that connection ends (a link drop, or a new session), the
 * transfer may neither store its result nor release the "one transfer at a time" flag of a later connection.
 */
class H5600SessionGuardTest {
    private fun transfer(steps: Int) = StepCounterData.unavailable().copy(currentDaySteps = steps)

    @Before
    @After
    fun reset() {
        H5600Session.connectionEnded()
        H5600Session.clear()
        H5600Session.onStored = null
        H5600Session.onDownloaded = null
        H5600Session.dayMerger = { it }
    }

    @Test fun onlyOneTransferRunsAtATime() {
        val first = H5600Session.begin()
        assertNotNull(first)
        assertTrue(H5600Session.inFlight.get())
        assertNull("a second transfer must not start", H5600Session.begin())

        H5600Session.end(first!!)
        assertFalse(H5600Session.inFlight.get())
        assertNotNull(H5600Session.begin())
    }

    @Test fun aTransferOfTheCurrentConnectionIsStored() = runBlocking<Unit> {
        var kept: StepCounterData? = null
        var downloaded: StepCounterData? = null
        H5600Session.onStored = { kept = it }
        H5600Session.onDownloaded = { downloaded = it }
        val transfer = H5600Session.begin()!!

        val merged = H5600Session.store(transfer(100), transfer)

        assertNotNull(merged)
        assertSame(merged, H5600Session.data)
        assertSame(merged, kept)
        assertSame(merged, downloaded)
    }

    @Test fun aTransferOfAnEndedConnectionStoresNothing() = runBlocking<Unit> {
        var stored = false
        var downloaded = false
        H5600Session.onStored = { stored = true }
        H5600Session.onDownloaded = { downloaded = true }
        val old = H5600Session.begin()!!

        H5600Session.connectionEnded()
        val result = H5600Session.store(transfer(100), old)

        assertNull(result)
        assertNull("the new connection's cache stays empty", H5600Session.data)
        assertFalse("no history record of a stale transfer", stored)
        assertFalse("no plugin push of a stale transfer", downloaded)
    }

    @Test fun aStaleTransferDoesNotReplaceTheNewConnectionsData() = runBlocking<Unit> {
        val old = H5600Session.begin()!!
        H5600Session.connectionEnded()
        val current = H5600Session.begin()!!
        val fresh = H5600Session.store(transfer(200), current)

        assertNull(H5600Session.store(transfer(100), old))

        assertSame(fresh, H5600Session.data)
    }

    @Test fun theLateEndOfAnOldTransferDoesNotReleaseTheNewOne() {
        val old = H5600Session.begin()!!
        H5600Session.connectionEnded()
        assertFalse("a new connection may start its transfer at once", H5600Session.inFlight.get())

        val current = H5600Session.begin()
        assertNotNull(current)

        H5600Session.end(old) // the old transfer finishes late
        assertTrue("the new transfer is still running", H5600Session.inFlight.get())
        assertNull("and it still excludes a second one", H5600Session.begin())

        H5600Session.end(current!!)
        assertFalse(H5600Session.inFlight.get())
    }

    @Test fun aConnectionThatEndsWhileTheDayIsMergedStoresNothing() = runBlocking<Unit> {
        val mergeStarted = CountDownLatch(1)
        val mergeMayFinish = CountDownLatch(1)
        H5600Session.dayMerger = {
            mergeStarted.countDown()
            if (!mergeMayFinish.await(5, TimeUnit.SECONDS)) {
                error("mergeMayFinish latch timed out")
            }
            it
        }
        var stored = false
        H5600Session.onStored = { stored = true }
        val old = H5600Session.begin()!!

        val result = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async {
            H5600Session.store(transfer(100), old)
        }
        assertTrue("mergeStarted latch timed out", mergeStarted.await(5, TimeUnit.SECONDS))
        H5600Session.connectionEnded() // the link drops while the merge runs off the main thread
        mergeMayFinish.countDown()

        assertNull(result.await())
        assertNull(H5600Session.data)
        assertFalse(stored)
    }

    @Test fun aStoreWithoutATransferIsNotGuarded() = runBlocking<Unit> {
        val merged = H5600Session.store(transfer(100))
        assertSame(merged, H5600Session.data)
    }
}
