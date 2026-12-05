package org.avmedia.gshockGoogleSync.h5600.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockGoogleSync.h5600.H5600Session

/**
 * Reads the LifeLog of a DW-H5600 in the background: the watch advertises and its switch in the watch list is off. Its first
 * read is immediate if it has no stored LifeLog; later reads wait for ten minutes of quiet ([BackgroundReadPolicy]). The app
 * connects, reads, stores (the history and the plugins get the result) and lets the watch go. The Health screen never reads.
 *
 * If the person turns the watch's switch on meanwhile, the read stops and the connection is theirs. A result of a connection
 * that ended during the read is dropped ([H5600Session.Transfer]).
 */
class H5600BackgroundRead(
    private val host: BackgroundReadHost,
    activity: ActivityStore,
    private val readyTimeoutMs: Long = READY_TIMEOUT_MS,
    private val readTimeoutMs: Long = READ_TIMEOUT_MS,
) {
    private val policy = BackgroundReadPolicy(activity)

    /** A connection of any watch, at its start and at its end, is activity. */
    fun noteActivity() = policy.touch()

    /** True when a background read of [address] may start now. [isH5600Family]: the watch's name is an H5600 family name. */
    fun mayStart(address: String, isH5600Family: Boolean): Boolean {
        val normalized = address.uppercase()
        return policy.mayStart(
            isH5600Family = isH5600Family,
            switchOn = host.isSwitchOn(normalized),
            sessionActive = host.sessionActive,
            busy = H5600Session.inFlight.get(),
            initialReadPending = !host.hasStoredRead(normalized) && !host.firstAttemptMade(normalized),
        )
    }

    /** A background attempt starts: it counts as activity and is not retried on every advertisement. */
    fun noteAttempt(address: String) {
        host.markFirstAttempt(address.uppercase())
        policy.touch()
    }

    /**
     * The watch is connected: waits until it is ready, reads the LifeLog, stores it and disconnects. Never throws (a failure is
     * logged). When the person allows the connection meanwhile, the read is cancelled and the session is handed over instead.
     */
    suspend fun readAndDisconnect(address: String) {
        var handedOver = false
        try {
            if (!host.awaitReady(readyTimeoutMs)) {
                host.failure("Background read: the watch was not ready in time")
                return
            }
            handedOver = untilAllowed(address) { readLifeLog() }
            if (handedOver) {
                host.info("Background read of $address: the person allowed the connection, the session is theirs now")
                host.handOverToUser()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            host.failure("Background read failed", error)
        } finally {
            if (!handedOver) runCatching { host.disconnect() }
        }
    }

    private suspend fun readLifeLog() {
        // One transfer at a time, shared with the plugins' reads. It belongs to this connection: if the link drops meanwhile,
        // its result is dropped and it does not release the flag of a later connection's transfer.
        val transfer = H5600Session.begin() ?: return
        try {
            val data = withTimeoutOrNull(readTimeoutMs) { host.readLifeLog() }
            when {
                data == null -> host.failure("Background read: the LifeLog did not arrive in time")
                data.h5600 == null -> host.failure("Background read: the answer had no LifeLog")
                H5600Session.store(data, transfer) == null ->
                    host.failure("Background read: the connection ended, the LifeLog was dropped")
                else -> host.info("Background read: LifeLog stored (steps=${data.currentDaySteps})")
            }
        } finally {
            H5600Session.end(transfer)
        }
    }

    /** Runs [block] until the person allows the connection of [address]; then it is cancelled and true is returned. */
    private suspend fun untilAllowed(address: String, block: suspend () -> Unit): Boolean {
        var allowed = false
        coroutineScope {
            val work = launch { block() }
            val watcher = launch {
                host.switchedOn.first { addresses -> addresses.any { it.equals(address, ignoreCase = true) } }
                allowed = true
                work.cancel()
            }
            work.invokeOnCompletion { watcher.cancel() }
        }
        return allowed
    }

    companion object {
        const val READY_TIMEOUT_MS = 30_000L

        /** The LifeLog transfer is slow; it may take minutes. */
        const val READ_TIMEOUT_MS = 3 * 60_000L
    }
}
