package org.avmedia.gshockGoogleSync.h5600.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Which database file a watch gets, with the file names kept in a plain map instead of the app's watch store. */
class HistoryDbFilesTest {
    private class Files(private val legacyOwner: String) : HistoryFiles {
        val kept = HashMap<Pair<String, String>, String>()
        override fun get(watch: String, name: String) = kept[watch to name]
        override fun put(watch: String, name: String, value: String, atMs: Long?) { kept[watch to name] = value }
        override fun isLegacyOwner(watch: String) = watch == legacyOwner
    }

    private val a = "watch-a"
    private val b = "watch-b"
    private val files = Files(legacyOwner = a)

    @Test fun theLegacyOwnerKeepsTheFileOfOlderVersions() {
        assertEquals(HistoryDb.NAME, HistoryDb.fileFor(files, a, legacyFileExists = true))
    }

    @Test fun anotherWatchGetsItsOwnFile() {
        assertEquals("health_history-$b.db", HistoryDb.fileFor(files, b, legacyFileExists = true))
    }

    @Test fun withoutAnOlderFileEveryWatchGetsItsOwn() {
        assertEquals("health_history-$a.db", HistoryDb.fileFor(files, a, legacyFileExists = false))
    }

    @Test fun theFileIsKeptSoTheSameWatchGetsTheSameFileNextTime() {
        val first = HistoryDb.fileFor(files, b, legacyFileExists = true)
        assertEquals(first, HistoryDb.fileFor(files, b, legacyFileExists = true))
        assertEquals("kept with the watch", first, files.kept[b to "history.db"])
    }

    @Test fun aKeptFileWinsOverTheLegacyRule() {
        files.put(a, "history.db", "health_history-moved.db")
        assertEquals("health_history-moved.db", HistoryDb.fileFor(files, a, legacyFileExists = true))
    }

    @Test fun noWatchNeverOpensAWatchsHistory() {
        val none = HistoryDb.fileFor(files, "", legacyFileExists = true)
        assertNotEquals(HistoryDb.NAME, none)
        assertEquals("nothing is kept for no watch", emptyMap<Pair<String, String>, String>(), files.kept)
    }
}
