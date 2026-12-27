package org.avmedia.gshockapi.io

/** The answers one link's watch gave, by key ("10", "1D00"): another watch never gets them. Made only by its link. */
class LinkCache internal constructor() {
    private data class State(
        val cache: Map<String, Any?> = emptyMap(),
        val cacheOff: Boolean = false,
    )

    @Volatile private var state = State()

    /**
     * Every change of the cache goes through here: it is written from several coroutines at once (settings reads, a
     * LifeLog result, a connection that clears it), and a plain read-copy-write of [state] loses entries.
     */
    private fun update(transform: (State) -> State) {
        synchronized(this) { state = transform(state) }
    }

    fun clear() {
        update { it.copy(cache = emptyMap()) }
    }

    fun remove(key: String) {
        update { it.copy(cache = it.cache - key.uppercase()) }
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun <T : Any> request(
        key: String,
        compute: suspend (String) -> T,
    ): T =
        when {
            state.cacheOff -> compute(key).also { value -> put(key, value) }
            else -> state.cache[key.uppercase()]?.let { it as T } ?: compute(key).also { value -> put(key, value) }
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
        update { it.copy(cache = it.cache + (key.uppercase() to value)) }
    }

    /** The cached value, or null when there is none (a new connection clears the cache). */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrNull(key: String): T? = state.cache[key.uppercase()] as T?

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(key: String): T =
        state.cache[key.uppercase()]?.let { it as T }
            ?: throw IllegalStateException("Key $key not found in cache")
}
