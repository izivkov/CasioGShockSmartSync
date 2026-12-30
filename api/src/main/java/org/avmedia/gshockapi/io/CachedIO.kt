package org.avmedia.gshockapi.io

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.utils.Utils
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

// ============================================================================
// Pure Functional Core: Cache Key Generation
// ============================================================================

/**
 * Pure functional core for cache operations.
 *
 * All methods are pure: no mutable state, no side effects.
 * Handles key generation and normalization for cache entries.
 */
object CachedIOFunctional {
    /**
     * Pure generator: Creates normalized cache key from command data.
     *
     * Extracts relevant prefix from compact string command:
     * - For 0x1D, 0x1E, 0x1F, 0x30, 0x31: Uses first 4 characters
     * - For others: Uses first 2 characters
     * All keys are uppercase.
     *
     * No side effects - pure string transformation.
     */
    fun createKey(data: String): String =
        Utils.toCompactString(data)
            .let { shortStr ->
                val startOfData = shortStr.substring(0, 2).uppercase(Locale.ROOT)
                val keyLength = if (startOfData in arrayOf("1D", "1E", "1F", "30", "31")) 4 else 2
                shortStr.substring(0, keyLength).uppercase(Locale.ROOT)
            }
}

object CachedIO {
    private data class State(
        val cache: Map<String, Any?> = emptyMap(),
    )

    @Volatile
    private var state = State()
    private val requestLocks = ConcurrentHashMap<String, Mutex>()

    /** The longest one read waits for the watch's answer. */
    private const val READ_TIMEOUT_MS = 10_000L

    /** Cancelled by [clearCache]: a read still waiting then belongs to a link that is gone, and must free its key. */
    @Volatile
    private var connection = Job()

    /**
     * Every change of the cache goes through here: it is written from several coroutines at once (settings reads, a
     * LifeLog result, a connection that clears it), and a plain read-copy-write of [state] loses entries.
     */
    private fun update(transform: (State) -> State) {
        synchronized(this) { state = transform(state) }
    }

    fun clearCache() {
        cancelPending()
        update { it.copy(cache = emptyMap()) }
    }

    /** Cancels the reads of the current link, both waiting for an answer and queued for a lock. Cached values stay. */
    fun cancelPending() {
        synchronized(this) { connection.also { connection = Job() } }
            .cancel()
    }

    fun remove(key: String) {
        update { it.copy(cache = it.cache - key.uppercase(Locale.ROOT)) }
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun <T : Any> request(
        key: String,
        compute: suspend (String) -> T,
    ): T {
        val normalizedKey = key.uppercase(Locale.ROOT)
        // Taken before the lock: a caller that queued on a link now gone must not send its read later.
        val link = connection
        return requestLocks.computeIfAbsent(normalizedKey) { Mutex() }.withLock {
            val cached = state.cache[normalizedKey]
            Timber.i("---> Cache ht for $normalizedKey is $cached")
            cached?.let { it as T } ?: gatedCompute(key, link, compute).also { value -> put(normalizedKey, value) }
        }
    }

    /** A read from the watch never goes out while a transfer runs (else `0x11` goes out every 4 to 5 s during a workout read). */
    private suspend fun <T : Any> gatedCompute(
        key: String,
        link: Job,
        compute: suspend (String) -> T,
    ): T {
        org.avmedia.gshockapi.io.WatchExchange.awaitNoTransfer()
        return org.avmedia.gshockapi.io.WatchExchange.settingsExchange { bounded(key, link, compute) }
    }

    /**
     * Runs [compute] until it answers, [READ_TIMEOUT_MS] passes, or the connection changes. Without this an unanswered
     * read keeps the lock of its key for the life of the process, and every later request of that key waits silently.
     */
    private suspend fun <T : Any> bounded(
        key: String,
        link: Job,
        compute: suspend (String) -> T,
    ): T =
        coroutineScope {
            link.ensureActive()
            val read = async { withTimeout(READ_TIMEOUT_MS) { compute(key) } }
            val handle = link.invokeOnCompletion { read.cancel(CancellationException("Connection changed: $key")) }
            try {
                read.await()
            } catch (e: TimeoutCancellationException) {
                Timber.w("No answer from the watch for $key in $READ_TIMEOUT_MS ms")
                throw e
            } finally {
                handle.dispose()
            }
        }

    fun set(
        key: String,
        func: () -> Unit,
    ) {
        func()
        remove(key)
    }

    fun put(
        key: String,
        value: Any,
    ) {
        update { it.copy(cache = it.cache + (key.uppercase(Locale.ROOT) to value)) }
    }

    /** The cached value, or null when there is none (a new connection clears the cache). */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrNull(key: String): T? = state.cache[key.uppercase(Locale.ROOT)] as T?

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(key: String): T =
        state.cache[key.uppercase(Locale.ROOT)]?.let { it as T }
            ?: throw IllegalStateException("Key $key not found in cache")

    fun createKey(data: String): String = CachedIOFunctional.createKey(data)
}