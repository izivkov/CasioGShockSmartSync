package org.avmedia.gshockGoogleSync.session

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.avmedia.gshockGoogleSync.h5600.session.ActivityStore
import org.avmedia.gshockGoogleSync.h5600.session.BackgroundReadHost
import org.avmedia.gshockGoogleSync.h5600.session.H5600BackgroundRead
import org.avmedia.gshockGoogleSync.h5600.history.LastReadStore
import org.avmedia.gshockGoogleSync.log.AppLog
import org.avmedia.gshockGoogleSync.log.LogSource
import org.avmedia.gshockGoogleSync.utils.LocalDataStorage
import org.avmedia.gshockGoogleSync.watch.WatchInfoH5600Features
import org.avmedia.gshockapi.model.StepCounterData

/**
 * The app's side of the DW-H5600 background read ([H5600BackgroundRead], in the H5600 module): it connects the module to the
 * session manager, the repository, the watch list switches and the stores. The connection is marked [BackgroundConnection], so
 * it stays on the pre-connection screen and is not remembered as the last connected watch.
 */
@Singleton
class BackgroundHealthRead @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: GShockRepository,
    private val sessionManager: SessionManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reader = H5600BackgroundRead(AppHost(), PrefsActivityStore(context))

    init {
        // A connection of any watch, at its start and at its end, is activity.
        scope.launch {
            sessionManager.sessionState.map { it.phase }.distinctUntilChanged().collect { phase ->
                // A notification delivery is not use of the app: it must not postpone the health reads.
                if (phase !is SessionPhase.Disconnected && !NotificationConnection.active.value) reader.noteActivity()
            }
        }
    }

    /** True when a background read of [address] ([name] is its Bluetooth name) may start now. */
    fun mayStart(address: String, name: String): Boolean = reader.mayStart(address, WatchInfoH5600Features.isHealthReadName(name))

    /** A background attempt starts: it counts as activity and is not retried on every advertisement. */
    fun noteAttempt(address: String) {
        reader.noteAttempt(address)
    }

    /**
     * The watch is connected: waits until it is ready, reads the LifeLog, stores it and disconnects. Never throws (a failure is
     * logged). When the person allows the connection meanwhile, the read is cancelled and the session is handed over instead.
     */
    suspend fun readAndDisconnect(address: String) {
        reader.readAndDisconnect(address)
    }

    private inner class AppHost : BackgroundReadHost {
        override val sessionActive: Boolean get() = sessionManager.activeSession != null

        override val switchedOn: Flow<Set<String>> get() = AlwaysConnectedAllow.enabledAddresses

        override suspend fun awaitReady(timeoutMs: Long): Boolean =
            withTimeoutOrNull(timeoutMs) { sessionManager.sessionState.first { it.phase is SessionPhase.Ready } } != null

        override suspend fun readLifeLog(): StepCounterData = repository.getStepCount()

        override fun handOverToUser() {
            sessionManager.activeSession?.promoteToUser()
        }

        override suspend fun disconnect() {
            repository.disconnect()
        }

        override fun hasStoredRead(address: String): Boolean = LastReadStore.hasRead(context, address)

        override fun firstAttemptMade(address: String): Boolean =
            LocalDataStorage.get(context, firstAttemptKey(address)) == "true"

        override fun markFirstAttempt(address: String) {
            LocalDataStorage.put(context, firstAttemptKey(address), "true")
        }

        override fun isSwitchOn(address: String): Boolean = AlwaysConnectedAllow.isEnabled(address)

        override fun info(message: String) {
            AppLog.log(LogSource.Health, message)
        }

        override fun failure(message: String, error: Throwable?) {
            AppLog.failure(LogSource.Health, message, error)
        }
    }

    private class PrefsActivityStore(private val context: Context) : ActivityStore {
        override var lastMs: Long
            get() = LocalDataStorage.get(context, KEY_LAST_ACTIVITY)?.toLongOrNull() ?: 0L
            set(value) = LocalDataStorage.put(context, KEY_LAST_ACTIVITY, value.toString())
    }

    private companion object {
        const val KEY_LAST_ACTIVITY = "LastWatchActivityMs"

        fun firstAttemptKey(address: String) = "H5600FirstBackgroundAttempt_$address"
    }
}
