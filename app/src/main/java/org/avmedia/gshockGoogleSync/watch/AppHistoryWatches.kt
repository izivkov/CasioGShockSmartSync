package org.avmedia.gshockGoogleSync.watch

import android.content.Context
import org.avmedia.gshockGoogleSync.h5600.history.HistoryFiles
import org.avmedia.gshockGoogleSync.h5600.history.HistoryWatches

/** The watch store as the history database sees it: the file name of each watch is kept with the watch's values. */
fun WatchStore.asHistoryFiles(): HistoryFiles {
    val store = this
    return object : HistoryFiles {
        override fun get(watch: String, name: String): String? = store.get(watch, name)?.value

        override fun put(watch: String, name: String, value: String) {
            store.put(watch, name, value)
        }

        override fun isLegacyOwner(watch: String): Boolean = store.isLegacyOwner(watch)
    }
}

/** What the history database in the H5600 module asks of the app: which watch is current, and where the file names are kept. */
object AppHistoryWatches : HistoryWatches {
    override fun currentKey(context: Context): String = CurrentWatch.keyOrLast(context)

    override fun files(context: Context): HistoryFiles = AppStores.watchStore(context).asHistoryFiles()
}
