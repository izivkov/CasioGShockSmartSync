package org.avmedia.gshockGoogleSync.h5600

import CachedIO
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The DW-H5600 Health data lives in [CachedIO], so it lasts exactly as long as the connection: the library clears the cache
 * when a connection is set up, opening the screen shows what is cached, and only the first open of a connection reads.
 */
class H5600SessionCacheTest {
    private fun transfer(steps: Int) = StepCounterData.unavailable().copy(currentDaySteps = steps)

    @After fun reset() {
        H5600Session.clear()
        H5600Session.onStored = null
        H5600Session.onDownloaded = null
        H5600Session.dayMerger = { it }
    }

    @Test fun aStoredTransferIsTheConnectionsData() = runBlocking<Unit> {
        assertNull(H5600Session.data)
        var kept: StepCounterData? = null
        var downloaded: StepCounterData? = null
        H5600Session.onStored = { kept = it }
        H5600Session.onDownloaded = { downloaded = it }

        val merged = H5600Session.store(transfer(100))

        assertSame(merged, H5600Session.data)
        assertSame(merged, kept)
        assertSame(merged, downloaded)
        assertSame("it is in the library's cache, not in a cache of this object", merged, CachedIO.getOrNull<StepCounterData>("H5600_LIFELOG"))
    }

    @Test fun downloadedIsNotAnnouncedUntilHistoryStorageCompletes() = runBlocking {
        val persisted = CompletableDeferred<Unit>()
        var announced = false
        H5600Session.onStored = { persisted.await() }
        H5600Session.onDownloaded = { announced = true }

        val transfer = async { H5600Session.store(transfer(100)) }
        yield()
        assertFalse(announced)

        persisted.complete(Unit)
        transfer.await()
        assertTrue(announced)
    }

    @Test fun theDayIsMergedBeforeItIsKept() = runBlocking<Unit> {
        val day = transfer(999)
        H5600Session.dayMerger = { day }
        H5600Session.store(transfer(100))
        assertSame(day, H5600Session.data)
    }

    @Test fun aFailingMergeKeepsTheTransferAsItCame() = runBlocking<Unit> {
        H5600Session.dayMerger = { error("no stored day") }
        val fresh = transfer(100)
        H5600Session.store(fresh)
        assertSame(fresh, H5600Session.data)
    }

    @Test fun aNewConnectionClearsIt() = runBlocking<Unit> {
        H5600Session.store(transfer(100))
        CachedIO.clearCache() // what the library does when a connection is set up
        assertNull(H5600Session.data)
    }

    @Test fun theScreenOpensFromTheCachedDataBeforeTheOpenGate() {
        val vmFile = listOf(
            File("app/src/main/java/org/avmedia/gshockGoogleSync/ui/health/HealthViewModel.kt"),
            File("../app/src/main/java/org/avmedia/gshockGoogleSync/ui/health/HealthViewModel.kt")
        ).firstOrNull { it.exists() } ?: error("HealthViewModel.kt not found")
        val vm = vmFile.readText()
        val opened = vm.substringAfter("private fun onOpened()").substringBefore("\n    private fun showSessionData")
        val sessionIndex = listOf(opened.indexOf("H5600Health.sessionData"), opened.indexOf("H5600Session.data")).filter { it >= 0 }.minOrNull() ?: -1
        val gateIndex = opened.indexOf("HealthOpenRead.shared.tryStart()")
        assertTrue("Expected session data check ($sessionIndex) before gate ($gateIndex) in: $opened", sessionIndex in 0 until gateIndex)
    }

    @Test fun thereIsNoSecondCacheForTheWatch() {
        val sessionFile = listOf(
            File("src/main/java/org/avmedia/gshockGoogleSync/h5600/H5600Session.kt"),
            File("h5600-support/src/main/java/org/avmedia/gshockGoogleSync/h5600/H5600Session.kt")
        ).firstOrNull { it.exists() } ?: error("H5600Session.kt not found")
        val session = sessionFile.readText()
        assertFalse("a clock or a stored value of its own", "currentTimeMillis" in session || "StoredValue" in session)
        assertTrue("CachedIO.put" in session && "CachedIO.getOrNull" in session)
    }
}
