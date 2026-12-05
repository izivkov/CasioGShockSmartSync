package org.avmedia.gshockGoogleSync.session

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.avmedia.gshockGoogleSync.log.AppLog
import org.avmedia.gshockGoogleSync.log.LogSource
import org.avmedia.gshockGoogleSync.h5600.H5600Session
import org.avmedia.gshockGoogleSync.h5600.session.ActivityStore
import org.avmedia.gshockGoogleSync.h5600.session.BackgroundReadPolicy
import org.avmedia.gshockGoogleSync.utils.LocalDataStorage
import timber.log.Timber

/**
 * Reads the LifeLog of a DW-H5600 in the background: the watch advertises and its switch in the watch list is off. Its first
 * read is immediate if it has no stored LifeLog; later reads wait for ten minutes of quiet ([BackgroundReadPolicy]). The app
 * connects, reads, stores (the history and the plugins get the result) and lets the watch go. The Health screen never reads.
 *
 * The connection is marked [BackgroundConnection], so it stays on the pre-connection screen and is not remembered as the
 * last connected watch. If the person turns the watch's switch on meanwhile, the read stops and the connection is theirs.
 */
@Singleton
class BackgroundHealthRead @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: GShockRepository,
    private val sessionManager: SessionManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val policy = BackgroundReadPolicy(PrefsActivityStore(context))

    init {
        // A connection of any watch, at its start and at its end, is activity.
        scope.launch {
            sessionManager.sessionState.map { it.phase }.distinctUntilChanged().collect { phase ->
                if (phase !is SessionPhase.Disconnected) policy.touch()
            }
        }
    }

    /** True when a background read of [address] ([name] is its Bluetooth name) may start now. */
    fun mayStart(address: String, name: String): Boolean {
        val normalizedAddress = address.uppercase()
        val hasRead = org.avmedia.gshockGoogleSync.history.LastReadStore.hasRead(context, normalizedAddress)
        val firstAttempted = LocalDataStorage.get(context, firstAttemptKey(normalizedAddress)) == "true"
        return policy.mayStart(
            isH5600Family = org.avmedia.gshockapi.WatchInfo.isH5600Family(name),
            switchOn = AlwaysConnectedAllow.isEnabled(normalizedAddress),
            sessionActive = sessionManager.activeSession != null,
            busy = H5600Session.inFlight.get(),
            initialReadPending = !hasRead && !firstAttempted,
        )
    }

    /** A background attempt starts: it counts as activity and is not retried on every advertisement. */
    fun noteAttempt(address: String) {
        val normalizedAddress = address.uppercase()
        LocalDataStorage.put(context, firstAttemptKey(normalizedAddress), "true")
        policy.touch()
    }

    /**
     * The watch is connected: waits until it is ready, reads the LifeLog, stores it and disconnects. Never throws (a failure is
     * logged). When the person allows the connection meanwhile, the read is cancelled and the session is handed over instead.
     */
    suspend fun readAndDisconnect(address: String) {
        var handedOver = false
        try {
            val ready = withTimeoutOrNull(READY_TIMEOUT_MS) { sessionManager.sessionState.first { it.phase is SessionPhase.Ready } }
            if (ready == null) {
                AppLog.failure(LogSource.Health, "Background read: the watch was not ready in time")
                return
            }
            handedOver = untilAllowed(address) { readLifeLog() }
            if (handedOver) {
                Timber.i("Background read of $address: the person allowed the connection, the session is theirs now")
                sessionManager.activeSession?.promoteToUser()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.failure(LogSource.Health, "Background read failed", error)
        } finally {
            if (!handedOver) runCatching { repository.disconnect() }
        }
    }

    private suspend fun readLifeLog() {
        // One transfer at a time, shared with the plugins' reads. It belongs to this connection: if the link drops meanwhile,
        // its result is dropped and it does not release the flag of a later connection's transfer.
        val transfer = H5600Session.begin() ?: return
        try {
            val data = withTimeoutOrNull(READ_TIMEOUT_MS) { repository.getStepCount() }
            when {
                data == null -> AppLog.failure(LogSource.Health, "Background read: the LifeLog did not arrive in time")
                data.h5600 == null -> AppLog.failure(LogSource.Health, "Background read: the answer had no LifeLog")
                H5600Session.store(data, transfer) == null ->
                    AppLog.failure(LogSource.Health, "Background read: the connection ended, the LifeLog was dropped")
                else -> AppLog.log(LogSource.Health, "Background read: LifeLog stored (steps=${data.currentDaySteps})")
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
                AlwaysConnectedAllow.enabledAddresses.first { addresses -> addresses.any { it.equals(address, ignoreCase = true) } }
                allowed = true
                work.cancel()
            }
            work.invokeOnCompletion { watcher.cancel() }
        }
        return allowed
    }

    private class PrefsActivityStore(private val context: Context) : ActivityStore {
        override var lastMs: Long
            get() = LocalDataStorage.get(context, KEY_LAST_ACTIVITY)?.toLongOrNull() ?: 0L
            set(value) = LocalDataStorage.put(context, KEY_LAST_ACTIVITY, value.toString())
    }

    companion object {
        private const val KEY_LAST_ACTIVITY = "LastWatchActivityMs"
        private const val READY_TIMEOUT_MS = 30_000L

        /** The LifeLog transfer is slow; it may take minutes. */
        private const val READ_TIMEOUT_MS = 3 * 60_000L
    }

    private fun firstAttemptKey(address: String) = "H5600FirstBackgroundAttempt_$address"
}
