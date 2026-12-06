package org.avmedia.gshockGoogleSync.di

import kotlinx.coroutines.runBlocking
import org.avmedia.gshockGoogleSync.utils.LocalDataStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The names of the own tide points are the one thing the tide screen keeps in the app, and an update must find them: the keys
 * are those of earlier versions. Each test uses its own point, because the storage is shared by the whole test run.
 */
@RunWith(RobolectricTestRunner::class)
class LocalTideNameStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val store get() = LocalTideNameStore(context)

    @Test fun theKeysAreTheOnesOfEarlierVersions() {
        assertEquals(listOf("tide_point_name_1", "tide_point_name_2", "tide_point_name_3"), (1..3).map { LocalTideNameStore.key(it) })
    }

    @Test fun aPointNeverNamedHasAnEmptyName() {
        assertEquals("", store.name(2))
    }

    @Test fun aNameStoredByAnEarlierVersionIsFound() = runBlocking {
        LocalDataStorage.putAndWait(context, "tide_point_name_1", "Harbour")
        assertEquals("Harbour", store.name(1))
    }

    @Test fun aSavedNameIsStoredUnderTheOldKey() {
        store.setName(3, "Pier")
        // LocalDataStorage.put is asynchronous, as it was when the screen called it itself.
        val deadline = System.currentTimeMillis() + 5_000
        while (LocalDataStorage.get(context, "tide_point_name_3") != "Pier" && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals("Pier", LocalDataStorage.get(context, "tide_point_name_3"))
        assertTrue(store.name(3) == "Pier")
    }
}
