package org.avmedia.gshockGoogleSync.ui.health

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.avmedia.gshockGoogleSync.h5600.H5600Health
import org.avmedia.gshockGoogleSync.h5600.H5600Session
import org.avmedia.gshockGoogleSync.h5600.history.HistoryDb
import org.avmedia.gshockGoogleSync.h5600.history.HistoryMapper
import org.avmedia.gshockGoogleSync.history.HistoryTestData
import org.avmedia.gshockGoogleSync.watch.AppHistoryWatches
import org.avmedia.gshockapi.model.ExerciseProfile
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** What the Health screen's ViewModel asks of the H5600 module: the stored day, what the connection delivered, the profile. */
@RunWith(RobolectricTestRunner::class)
class H5600HealthTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val savedWatches = HistoryDb.watches

    // The database of the current watch is shared by the whole test run, and Room refuses the main thread: every test starts empty.
    @Before fun install() {
        HistoryDb.watches = AppHistoryWatches
        runBlocking { withContext(Dispatchers.IO) { HistoryDb.get(context).clearAllTables() } }
    }

    @After fun restore() {
        HistoryDb.watches = savedWatches
        H5600Session.connectionEnded()
        H5600Session.clear()
    }

    @Test fun theAverageProfileStandsInForTheWatchsOwn() {
        assertEquals(ExerciseProfile(stepGoal = 8000, height = 170, weight = 70), H5600Health.averageProfile)
    }

    @Test fun whatTheConnectionDeliveredIsWhatTheSessionHolds() = runBlocking {
        assertNull(H5600Health.sessionData())
        val merged = H5600Session.store(StepCounterData.unavailable().copy(currentDaySteps = 123))
        assertSame(merged, H5600Health.sessionData())
    }

    @Test fun withNothingStoredThereIsNoStoredDay() = runBlocking {
        assertNull(H5600Health.storedDay(context))
    }

    @Test fun theLastStoredDayIsShownWithItsSteps() = runBlocking {
        withContext(Dispatchers.IO) { HistoryDb.get(context).dao().upsert(HistoryMapper.map(HistoryTestData.transfer(steps = 5000))) }

        val day = H5600Health.storedDay(context)

        assertNotNull(day)
        assertEquals(5000, day!!.currentDaySteps)
    }

    @Test fun aStoredDayThatCannotBeReadIsNoDayAndNoCrash() = runBlocking {
        HistoryDb.watches = null // the database cannot be opened: the failure is logged, the screen stays as it was
        assertNull(H5600Health.storedDay(context))
    }
}
