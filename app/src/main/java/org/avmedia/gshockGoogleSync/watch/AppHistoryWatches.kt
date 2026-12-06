package org.avmedia.gshockGoogleSync.watch

import android.content.Context
import org.avmedia.gshockGoogleSync.h5600.history.HistoryFiles
import org.avmedia.gshockGoogleSync.h5600.history.HistoryWatches

/** The watch store as the history of the H5600 module sees it: values kept per watch, with their time. */
fun WatchStore.asHistoryFiles(): HistoryFiles {
    val store = this
    return object : HistoryFiles {
        override fun get(watch: String, name: String): String? = store.get(watch, name)?.value

        override fun put(watch: String, name: String, value: String, atMs: Long?) {
            if (atMs == null) store.put(watch, name, value) else store.put(watch, name, value, atMs)
        }

        override fun isLegacyOwner(watch: String): Boolean = store.isLegacyOwner(watch)
    }
}

/** What the history in the H5600 module asks of the app: which watch is connected or current, and where its values are kept. */
object AppHistoryWatches : HistoryWatches {
    override fun connectedKey(): String = CurrentWatch.key()

    override fun currentKey(context: Context): String = CurrentWatch.keyOrLast(context)

    override fun keyOf(address: String): String = WatchKeys.of(address)

    override fun files(context: Context): HistoryFiles = AppStores.watchStore(context).asHistoryFiles()
}
