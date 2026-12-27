package org.avmedia.gshockapi.io

import CachedIO
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.EventAction
import org.avmedia.gshockapi.ProgressEvents
import org.avmedia.gshockapi.ble.Connection
import org.avmedia.gshockapi.utils.WatchDataListener
import timber.log.Timber

// ============================================================================
// Pure Functional Core: Connection State Utilities
// ============================================================================

/**
 * Pure functional core for connection state evaluation.
 *
 * All methods are pure: no mutable state, no side effects.
 * Handles connection status checks and response generation.
 */
@RequiresApi(Build.VERSION_CODES.O)
object WaitForConnectionIOFunctional {
    /**
     * Pure validator: Determines if connection is already established.
     *
     * Returns success response if connected, otherwise indicates waiting state.
     * No side effects - pure evaluation using Connection state.
     */

    fun checkConnectionAlreadyEstablished(): String? = if (Connection.isConnected()) "OK" else null

    /**
     * Pure validator: Determines if connection attempt is already in progress.
     *
     * Returns true if Connection is already connecting to avoid duplicate attempts.
     * No side effects - pure state check.
     */
    fun isConnectionAlreadyInProgress(): Boolean = Connection.isConnecting()

    /**
     * Pure builder: Creates success response.
     *
     * No side effects - returns constant value.
     */
    fun getSuccessResponse(): String = "OK"
}

@RequiresApi(Build.VERSION_CODES.O)
object WaitForConnectionIO {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class State(
        val deferredResult: CompletableDeferred<String>? = null,
    )

    private var state = State()

    suspend fun request(
        context: Context,
        deviceId: String?,
    ): String =
        if (Connection.concurrent && !deviceId.isNullOrEmpty()) waitForWatch(context, deviceId.uppercase())
        else waitForConnection(context, deviceId)

    /** The waits of single watches (several watches at once), by address (upper case). */
    private val waits = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<String>>()

    /**
     * Several watches at once: waits for the watch with [address] only. Another watch that is connected does not end
     * the wait, and an event of another watch neither completes nor fails it.
     */
    private suspend fun waitForWatch(
        context: Context,
        address: String,
    ): String {
        if (Connection.isConnected(address)) return WaitForConnectionIOFunctional.getSuccessResponse()
        val deferred = CompletableDeferred<String>()
        waits[address] = deferred
        setupWatchListener()
        if (!Connection.isConnecting(address)) {
            WatchDataListener.init()
            Connection.startConnection(context, address)
        }
        try {
            return withTimeout(CONNECTION_TIMEOUT_MS) { deferred.await() }
        } catch (timeout: TimeoutCancellationException) {
            Timber.e("Timed out waiting for GATT connection setup of ${org.avmedia.gshockapi.log.LogAddress.short(address)}")
            Connection.breakWait(address)
            throw IllegalStateException("Timed out waiting for watch connection", timeout)
        } finally {
            waits.remove(address, deferred)
        }
    }

    /** Ends the wait of the event's watch; an event of no watch ends every wait (as with one watch). */
    private fun completeWatch(event: String, result: String? = null, error: Throwable? = null) {
        val address = ProgressEvents.getAddress(event)?.uppercase()
        val targets = if (address == null) waits.keys.toList() else listOf(address)
        targets.forEach { a ->
            val d = waits.remove(a) ?: return@forEach
            if (error == null) {
                d.complete(result ?: WaitForConnectionIOFunctional.getSuccessResponse())
            } else {
                d.completeExceptionally(error)
            }
        }
    }

    private fun setupWatchListener() {
        ProgressEvents.subscriber.runEventActions(
            this.javaClass.name + ".watches",
            arrayOf(
                EventAction("ConnectionSetupComplete") {
                    // As with one watch: every new link of a watch starts without the answers of the last one.
                    val of = ProgressEvents.getAddress("ConnectionSetupComplete")?.let { Connection.linkOf(it) }
                    if (of != null) of.cache.clear() else CachedIO.clearCache()
                    completeWatch("ConnectionSetupComplete")
                },
                EventAction("ApiError") {
                    val message = ProgressEvents.getPayload("ApiError")?.toString() ?: "An error occurred while connecting to the watch"
                    completeWatch("ApiError", error = IllegalStateException(message))
                },
                // Only the end of the attempt now running ends the wait: the late end of an earlier link of the watch,
                // or of an attempt already let go, does not.
                EventAction(org.avmedia.gshockapi.ble.ConnectionEnds.ATTEMPT_ENDED) {
                    completeWatch(org.avmedia.gshockapi.ble.ConnectionEnds.ATTEMPT_ENDED, error = IllegalStateException("The connection ended before its setup completed"))
                },
            ),
        )
    }

    private suspend fun waitForConnection(
        context: Context,
        deviceId: String?,
    ): String {
        WaitForConnectionIOFunctional.checkConnectionAlreadyEstablished()?.let { return it }

        val deferred = CompletableDeferred<String>()
        synchronized(this) {
            state = state.copy(deferredResult = deferred)
        }

        setupConnectionListener() // MUST be before startConnection to avoid race

        if (!WaitForConnectionIOFunctional.isConnectionAlreadyInProgress()) {
            WatchDataListener.init()
            Connection.startConnection(context, deviceId)
        }
        // If already connecting, just fall through and wait for the event

        try {
            return withTimeout(CONNECTION_TIMEOUT_MS) { deferred.await() }
        } catch (timeout: TimeoutCancellationException) {
            Timber.e("Timed out waiting for GATT connection setup")
            Connection.breakWait()
            throw IllegalStateException("Timed out waiting for watch connection", timeout)
        } finally {
            synchronized(this) {
                if (state.deferredResult === deferred) {
                    state = state.copy(deferredResult = null)
                }
            }
        }
    }

    private fun setupConnectionListener() {
        val eventActions =
            arrayOf(
                EventAction("ConnectionSetupComplete") {
                    CachedIO.clearCache()
                    completeCurrentWait(WaitForConnectionIOFunctional.getSuccessResponse())
                },
                EventAction("ConnectionFailed") {
                    completeCurrentWait(error = IllegalStateException("Failed to connect to watch"))
                },
                EventAction("ApiError") {
                    val message =
                        ProgressEvents.getPayload("ApiError")?.toString()
                            ?: "An error occurred while connecting to the watch"
                    completeCurrentWait(error = IllegalStateException(message))
                },
                EventAction("Disconnect") {
                    completeCurrentWait(error = IllegalStateException("Watch disconnected before setup completed"))
                },
            )
        ProgressEvents.subscriber.runEventActions(this.javaClass.name, eventActions)
    }

    private fun completeCurrentWait(
        result: String? = null,
        error: Throwable? = null,
    ) {
        val deferred =
            synchronized(this) {
                state.deferredResult.also { state = state.copy(deferredResult = null) }
            } ?: return

        if (error == null) {
            deferred.complete(result ?: WaitForConnectionIOFunctional.getSuccessResponse())
        } else {
            deferred.completeExceptionally(error)
        }
    }

    private const val CONNECTION_TIMEOUT_MS = 20_000L
}
