package org.avmedia.gshockGoogleSync.h5600

import org.avmedia.gshockapi.io.CachedIO
import org.avmedia.gshockapi.model.StepCounterData

/**
 * The DW-H5600 LifeLog of the current connection. It is kept in [CachedIO] like every other value the library reads from
 * the watch, so it lives exactly as long as the connection: the library clears the cache when a connection is set up
 * ([org.avmedia.gshockapi.ble.IGShockManager]), and the first open of the Health screen in the next connection reads the
 * watch once. This object keeps no cache of its own; it is the one place that stores a transfer and says what happens
 * with it (the day merge, the history, the plugins).
 */
object H5600Session {
    private const val KEY = "H5600_LIFELOG"

    /** One LifeLog transfer at a time, shared by the Health screen and the plugins' reads. */
    val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Guards [inFlight] and [generation], and the cache write of a guarded [store]. */
    private val lock = Any()

    /** Counts the connections that ended; a [Transfer] belongs to the count at which it began. */
    private var generation = 0L

    /** One LifeLog transfer. It belongs to the connection that was current when [begin] returned it. */
    class Transfer internal constructor(internal val generation: Long)

    /** Starts the transfer of the current connection, or returns null when one is already running. */
    fun begin(): Transfer? = synchronized(lock) {
        if (inFlight.compareAndSet(false, true)) Transfer(generation) else null
    }

    /** The transfer is over. Does nothing when its connection has ended: the flag then belongs to a later transfer. */
    fun end(transfer: Transfer) {
        synchronized(lock) {
            if (transfer.generation == generation) inFlight.set(false)
        }
    }

    /**
     * The connection ended or was replaced (a link drop, a new session). Transfers begun before this neither store nor release
     * [inFlight] any more, so a new connection can start its own at once. The cache is not touched: it lasts until the library
     * clears it when the next connection is set up.
     */
    fun connectionEnded() {
        synchronized(lock) {
            generation++
            inFlight.set(false)
        }
    }

    /** Called with the stored transfer after its history has been recorded. */
    @Volatile
    var onDownloaded: ((StepCounterData) -> Unit)? = null

    /** Called with every stored transfer; may suspend until durable history is written. */
    @Volatile
    var onStored: (suspend (StepCounterData) -> Unit)? = null

    /**
     * Lays a new transfer over the stored day (set by the app: [org.avmedia.gshockGoogleSync.h5600.history.TodayHours] with the
     * stored hours). Runs off the main thread in [store]; a failure keeps the transfer as it came.
     */
    @Volatile
    var dayMerger: (StepCounterData) -> StepCounterData = { it }

    /** The last transfer of this connection; null when the connection has not read one yet. */
    val data: StepCounterData?
        get() = CachedIO.getOrNull(KEY)

    /**
     * Stores a new transfer merged with the stored day, so the screen and Home Assistant get one full day. With a [transfer],
     * a result of a connection that has ended is dropped (null is returned): no cache write, no history record, no plugin push.
     */
    suspend fun store(fresh: StepCounterData, transfer: Transfer? = null): StepCounterData? {
        if (transfer != null && !isCurrent(transfer)) return null
        val merged = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { dayMerger(fresh) }.getOrDefault(fresh)
        }
        // The connection may have ended during the merge: check again where the cache is written.
        synchronized(lock) {
            if (transfer != null && transfer.generation != generation) return null
            CachedIO.put(KEY, merged)
        }
        onStored?.invoke(merged)
        onDownloaded?.invoke(merged)
        return merged
    }

    private fun isCurrent(transfer: Transfer): Boolean = synchronized(lock) { transfer.generation == generation }

    fun clear() {
        CachedIO.remove(KEY)
    }
}
