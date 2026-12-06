package org.avmedia.gshockGoogleSync.history

import android.content.Context
import java.time.LocalDateTime
import org.avmedia.gshockGoogleSync.h5600.history.HistoryDb
import org.avmedia.gshockGoogleSync.h5600.history.HistoryFiles
import org.avmedia.gshockGoogleSync.h5600.history.HistoryWatches
import org.avmedia.gshockGoogleSync.h5600.history.LastReadStore
import org.avmedia.gshockapi.model.H5600HealthData
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** The time and step goal of the last stored read, kept per watch, and the one-time move of the values of older versions. */
@RunWith(RobolectricTestRunner::class)
class LastReadStoreTest {
    /** Values per watch in memory; like the app's store, nothing is kept for no watch. */
    private class Files(private val legacyOwner: String) : HistoryFiles {
        val kept = HashMap<Pair<String, String>, String>()
        val times = HashMap<Pair<String, String>, Long?>()
        override fun get(watch: String, name: String) = if (watch.isBlank()) null else kept[watch to name]
        override fun put(watch: String, name: String, value: String, atMs: Long?) {
            if (watch.isBlank()) return
            kept[watch to name] = value
            times[watch to name] = atMs
        }
        override fun isLegacyOwner(watch: String) = watch.isNotBlank() && watch == legacyOwner
    }

    private class Watches(var connected: String, var last: String, val files: Files) : HistoryWatches {
        override fun connectedKey() = connected
        override fun currentKey(context: Context) = connected.ifBlank { last }
        override fun keyOf(address: String) = address
        override fun files(context: Context) = files
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val files = Files(legacyOwner = "a")
    private val watches = Watches(connected = "a", last = "a", files = files)
    private val saved = HistoryDb.watches
    private val at = LocalDateTime.of(2026, 11, 20, 8, 30)

    private fun read(goal: Int? = 8000, time: LocalDateTime? = at) =
        StepCounterData.unavailable().copy(timestamp = time, h5600 = H5600HealthData(stepGoal = goal))

    @Before fun install() {
        HistoryDb.watches = watches
        context.getSharedPreferences("health_last_read", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun restore() {
        HistoryDb.watches = saved
    }

    @Test fun whatWasSavedIsLoadedForTheSameWatch() {
        LastReadStore.save(context, read())

        val last = LastReadStore.load(context)!!
        assertEquals(at, last.at)
        assertEquals(8000, last.stepGoal)
        assertTrue(LastReadStore.hasRead(context, "a"))
    }

    @Test fun aWatchNeverReadHasNothingStored() {
        val last = LastReadStore.load(context)!!
        assertNull(last.at)
        assertNull(last.stepGoal)
        assertFalse(LastReadStore.hasRead(context, "a"))
    }

    @Test fun theValuesBelongToTheWatchThatWasConnected() {
        LastReadStore.save(context, read())

        watches.connected = "b"
        watches.last = "b"
        assertNull(LastReadStore.load(context)!!.at)
        assertFalse(LastReadStore.hasRead(context, "b"))
        assertTrue(LastReadStore.hasRead(context, "a"))
    }

    @Test fun withoutAConnectedWatchTheLastOneIsShownButNothingIsSaved() {
        LastReadStore.save(context, read())

        watches.connected = ""
        assertEquals("the last watch's values are shown", at, LastReadStore.load(context)!!.at)

        LastReadStore.save(context, read(goal = 1, time = at.plusDays(1)))
        assertEquals("a read with no connected watch is not kept", at, LastReadStore.load(context)!!.at)
    }

    @Test fun aReadWithoutAGoalKeepsTheEarlierGoal() {
        LastReadStore.save(context, read(goal = 8000))
        LastReadStore.save(context, read(goal = null, time = at.plusDays(1)))

        val last = LastReadStore.load(context)!!
        assertEquals(at.plusDays(1), last.at)
        assertEquals(8000, last.stepGoal)
    }

    @Test fun theValuesOfOlderVersionsBecomeTheLegacyOwnersOnce() {
        val prefs = context.getSharedPreferences("health_last_read", Context.MODE_PRIVATE)
        prefs.edit().putString("at", at.toString()).putInt("goal", 9000).commit()

        assertTrue("the legacy owner has read before", LastReadStore.hasRead(context, "a"))

        val last = LastReadStore.load(context)!!
        assertEquals(at, last.at)
        assertEquals(9000, last.stepGoal)
        assertFalse("the old preferences are used up", prefs.contains("at") || prefs.contains("goal"))
        assertEquals("moved as the oldest value there is", 0L, files.times["a" to "health.last_read.at"])
    }

    @Test fun anotherWatchNeverTakesTheValuesOfOlderVersions() {
        val prefs = context.getSharedPreferences("health_last_read", Context.MODE_PRIVATE)
        prefs.edit().putString("at", at.toString()).putInt("goal", 9000).commit()

        assertFalse(LastReadStore.hasRead(context, "b"))
        assertTrue("left for the legacy owner", prefs.contains("at"))
    }

    @Test fun withoutInstalledWatchesNothingIsStoredAndNothingFails() {
        HistoryDb.watches = null
        LastReadStore.save(context, read())
        assertNull(LastReadStore.load(context))
        assertFalse(LastReadStore.hasRead(context, "a"))
    }
}
