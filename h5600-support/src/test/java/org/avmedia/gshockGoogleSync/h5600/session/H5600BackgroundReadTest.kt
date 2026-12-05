package org.avmedia.gshockGoogleSync.h5600.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.avmedia.gshockGoogleSync.h5600.H5600Session
import org.avmedia.gshockapi.model.H5600HealthData
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The background read of a DW-H5600: ready, read, store, disconnect; and what happens when the watch is not ready, the read
 * is slow, fails, is cancelled, the person allows the connection, or the connection ends during the read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class H5600BackgroundReadTest {
    private val address = "AA:BB:CC:DD:EE:03"

    private class FakeActivity(override var lastMs: Long = 0L) : ActivityStore

    private class FakeHost : BackgroundReadHost {
        override var sessionActive = false
        override val switchedOn = MutableStateFlow<Set<String>>(emptySet())
        var ready = true
        var read: suspend () -> StepCounterData = { error("no read set") }
        var stored = mutableSetOf<String>()
        var attempted = mutableSetOf<String>()
        var handedOver = 0
        var disconnected = 0
        val infos = mutableListOf<String>()
        val failures = mutableListOf<String>()

        override suspend fun awaitReady(timeoutMs: Long) = ready
        override suspend fun readLifeLog() = read()
        override fun handOverToUser() { handedOver++ }
        override suspend fun disconnect() { disconnected++ }
        override fun hasStoredRead(address: String) = address in stored
        override fun firstAttemptMade(address: String) = address in attempted
        override fun markFirstAttempt(address: String) { attempted += address }
        override fun isSwitchOn(address: String) = address in switchedOn.value
        override fun info(message: String) { infos += message }
        override fun failure(message: String, error: Throwable?) { failures += message }
    }

    private val host = FakeHost()
    private val activity = FakeActivity()
    private val reader = H5600BackgroundRead(host, activity, readyTimeoutMs = 1_000, readTimeoutMs = 5_000)

    private fun lifeLog(steps: Int = 100) = StepCounterData.unavailable().copy(currentDaySteps = steps, h5600 = H5600HealthData())

    @After fun reset() {
        H5600Session.connectionEnded()
        H5600Session.clear()
        H5600Session.onStored = null
        H5600Session.onDownloaded = null
        H5600Session.dayMerger = { it }
    }

    @Test fun aReadyWatchIsReadStoredAndDisconnected() = runTest {
        val data = lifeLog(100)
        host.read = { data }

        reader.readAndDisconnect(address)

        assertSame(data, H5600Session.data)
        assertEquals(1, host.disconnected)
        assertEquals(0, host.handedOver)
        assertTrue(host.failures.isEmpty())
        assertFalse("the transfer flag is released", H5600Session.inFlight.get())
    }

    @Test fun aWatchThatIsNotReadyInTimeIsDisconnectedWithoutReading() = runTest {
        host.ready = false
        var read = false
        host.read = { read = true; lifeLog() }

        reader.readAndDisconnect(address)

        assertFalse(read)
        assertNull(H5600Session.data)
        assertEquals(1, host.disconnected)
        assertEquals(1, host.failures.size)
    }

    @Test fun aReadThatTakesTooLongStoresNothingAndDisconnects() = runTest {
        host.read = { delay(Long.MAX_VALUE); lifeLog() }

        reader.readAndDisconnect(address)

        assertNull(H5600Session.data)
        assertEquals(1, host.disconnected)
        assertEquals(listOf("Background read: the LifeLog did not arrive in time"), host.failures)
        assertFalse(H5600Session.inFlight.get())
    }

    @Test fun anAnswerWithoutALifeLogStoresNothing() = runTest {
        host.read = { StepCounterData.unavailable().copy(currentDaySteps = 5) }

        reader.readAndDisconnect(address)

        assertNull(H5600Session.data)
        assertEquals(1, host.disconnected)
        assertEquals(listOf("Background read: the answer had no LifeLog"), host.failures)
    }

    @Test fun aFailingReadIsLoggedAndTheWatchIsDisconnected() = runTest {
        host.read = { throw IllegalStateException("link lost") }

        reader.readAndDisconnect(address) // never throws

        assertNull(H5600Session.data)
        assertEquals(1, host.disconnected)
        assertEquals(listOf("Background read failed"), host.failures)
        assertFalse(H5600Session.inFlight.get())
    }

    @Test fun aConnectionThatEndsDuringTheReadDropsTheResult() = runTest {
        var stored = false
        H5600Session.onStored = { stored = true }
        host.read = {
            H5600Session.connectionEnded() // the link dropped while the transfer ran
            lifeLog()
        }

        reader.readAndDisconnect(address)

        assertNull("the new connection's cache stays empty", H5600Session.data)
        assertFalse(stored)
        assertEquals(listOf("Background read: the connection ended, the LifeLog was dropped"), host.failures)
    }

    @Test fun whenThePersonAllowsTheConnectionTheReadStopsAndTheSessionIsHandedOver() = runTest {
        host.read = { awaitCancellation() }
        val job = launch { reader.readAndDisconnect(address) }
        advanceUntilIdle()
        assertTrue("the read is running", H5600Session.inFlight.get())

        host.switchedOn.value = setOf(address.lowercase()) // the address is compared ignoring case
        advanceUntilIdle()
        job.join()

        assertEquals(1, host.handedOver)
        assertEquals("the watch stays connected", 0, host.disconnected)
        assertNull(H5600Session.data)
        assertFalse("the cancelled transfer released its flag", H5600Session.inFlight.get())
        assertTrue(host.failures.isEmpty())
    }

    @Test fun aSwitchOfAnotherWatchDoesNotInterrupt() = runTest {
        val data = lifeLog()
        host.read = { delay(1_000); data }
        val job = launch { reader.readAndDisconnect(address) }
        advanceUntilIdle()
        host.switchedOn.value = setOf("11:22:33:44:55:66")
        job.join()

        assertSame(data, H5600Session.data)
        assertEquals(0, host.handedOver)
        assertEquals(1, host.disconnected)
    }

    @Test fun cancellingTheReadPropagatesAndStillLetsTheWatchGo() = runTest {
        host.read = { awaitCancellation() }
        val job = launch { reader.readAndDisconnect(address) }
        advanceUntilIdle()

        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(1, host.disconnected)
        assertFalse(H5600Session.inFlight.get())
    }

    @Test fun aSecondReadWhileOneRunsStoresNothingAndStartsNoSecondTransfer() = runTest {
        val running = H5600Session.begin() // a transfer of the plugins' read
        assertNotNull(running)
        var read = false
        host.read = { read = true; lifeLog() }

        reader.readAndDisconnect(address)

        assertFalse("no second transfer", read)
        assertNull(H5600Session.data)
        assertTrue("the running transfer keeps its flag", H5600Session.inFlight.get())
    }

    @Test fun aWatchWithNothingStoredMayStartItsFirstReadAtOnce() {
        activity.lastMs = System.currentTimeMillis() // the app was just in use
        assertTrue(reader.mayStart(address, isH5600Family = true))
    }

    @Test fun theFirstAttemptIsNotRepeatedOnEveryAdvertisement() {
        activity.lastMs = System.currentTimeMillis()
        reader.noteAttempt(address)
        assertEquals("the attempt is remembered in upper case", setOf(address), host.attempted)
        assertFalse("not quiet for ten minutes yet", reader.mayStart(address, isH5600Family = true))
    }

    @Test fun aWatchWithAStoredReadWaitsForTheQuietPeriod() {
        host.stored += address
        activity.lastMs = System.currentTimeMillis()
        assertFalse(reader.mayStart(address, isH5600Family = true))
        activity.lastMs = System.currentTimeMillis() - BackgroundReadPolicy.QUIET_MS - 1
        assertTrue(reader.mayStart(address, isH5600Family = true))
    }

    @Test fun noBackgroundReadForOtherWatchesOrWhileTheSwitchIsOnOrASessionIsActiveOrBusy() {
        assertFalse("not an H5600 family watch", reader.mayStart(address, isH5600Family = false))

        host.switchedOn.value = setOf(address)
        assertFalse("the person allows the connection", reader.mayStart(address, isH5600Family = true))
        host.switchedOn.value = emptySet()

        host.sessionActive = true
        assertFalse("a watch is connected", reader.mayStart(address, isH5600Family = true))
        host.sessionActive = false

        val running = H5600Session.begin()
        assertFalse("a transfer runs", reader.mayStart(address, isH5600Family = true))
        H5600Session.end(running!!)

        assertTrue(reader.mayStart(address, isH5600Family = true))
    }

    @Test fun anyConnectionIsActivity() {
        host.stored += address
        activity.lastMs = 0L
        assertTrue(reader.mayStart(address, isH5600Family = true))
        reader.noteActivity()
        assertTrue("the activity time is kept", activity.lastMs > 0L)
        assertFalse(reader.mayStart(address, isH5600Family = true))
    }
}
