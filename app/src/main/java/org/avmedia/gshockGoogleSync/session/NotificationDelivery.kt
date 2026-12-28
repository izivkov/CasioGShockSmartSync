package org.avmedia.gshockGoogleSync.session

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.avmedia.gshockGoogleSync.log.AppLog
import org.avmedia.gshockGoogleSync.log.LogSource
import org.avmedia.gshockGoogleSync.notifications.PhoneNotificationPolicy
import org.avmedia.gshockGoogleSync.notifications.PostedNotification
import org.avmedia.gshockGoogleSync.pairing.CompanionDeviceCoordinator
import org.avmedia.gshockGoogleSync.utils.LocalDataStorage
import org.avmedia.gshockGoogleSync.watch.WatchInfoH5600Features
import org.avmedia.gshockapi.AppNotification
import org.avmedia.gshockapi.casio.NotificationSender

/** True while a connection made only to send notifications is up. Other connections wait for it to end. */
object NotificationConnection {
    val active = MutableStateFlow(false)
}

/**
 * Phone notifications for an H5600 that is not connected: connect, send what is waiting, disconnect. A watch that does
 * not answer (not advertising) loses those notifications; they are not kept for later.
 */
@Singleton
class NotificationDelivery @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: GShockRepository,
    private val sessionManager: SessionManager,
    private val coordinator: CompanionDeviceCoordinator,
) {
    private class Pending(
        val address: String,
        val notification: AppNotification,
        val onFailed: () -> Unit,
        val postedMs: Long = System.currentTimeMillis(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** By notification key: an update replaces the one still waiting. */
    private val queue = LinkedHashMap<String, Pending>()
    private var worker: Job? = null

    /** One user of the link at a time: notifications, or the watch face. */
    private val linkLock = Mutex()

    /**
     * The H5600 a notification posted now has to be delivered to by this class, or null when the normal path handles
     * it (a watch is connected and ready) or there is no such watch.
     */
    fun targetFor(n: PostedNotification, ownPackage: String): String? {
        val normalPath = !NotificationConnection.active.value &&
            sessionManager.isReady &&
            sessionManager.sessionState.value.cause != ConnectionCause.BACKGROUND_READ
        if (normalPath) return null

        // Whatever the watch's settings say, these would make the phone connect over and over.
        val noise = PhoneNotificationPolicy.FLAG_ONGOING_EVENT or
            PhoneNotificationPolicy.FLAG_FOREGROUND_SERVICE or
            PhoneNotificationPolicy.FLAG_GROUP_SUMMARY
        val silent = n.importance != PhoneNotificationPolicy.IMPORTANCE_UNKNOWN &&
            n.importance < PhoneNotificationPolicy.IMPORTANCE_DEFAULT
        if (n.packageName == ownPackage || n.flags and noise != 0 || silent) return null

        val last = LocalDataStorage.get(context, "LastDeviceAddress", "").orEmpty()
        return LocalDataStorage.getDeviceAddresses(context)
            .filter {
                WatchInfoH5600Features.isH5600Name(LocalDataStorage.getDeviceName(context, it).orEmpty()) &&
                    WatchList.admits(it.uppercase())
            }
            .sortedByDescending { it.equals(last, ignoreCase = true) }
            .firstOrNull()
            ?.uppercase()
    }

    @Synchronized
    fun send(key: String, address: String, notification: AppNotification, onFailed: () -> Unit) {
        queue.remove(key)
        queue[key] = Pending(address, notification, onFailed)
        while (queue.size > MAX_PENDING) queue.remove(queue.keys.first())?.onFailed?.invoke()
        if (worker == null) worker = scope.launch { run() }
    }

    /** Removed on the phone before it was sent: not sent. */
    @Synchronized
    fun removed(key: String) {
        queue.remove(key)
    }

    private suspend fun run() {
        while (true) {
            val address = nextAddress() ?: return
            try {
                val reached = withWatch(address) {
                    drain(address)
                    true
                }
                if (!reached) drop(address, "not reachable")
            } catch (error: Exception) {
                AppLog.failure(LogSource.App, "Phone notifications: delivery failed", error)
                drop(address, "delivery failed")
            }
        }
    }

    /**
     * Runs [block] with [address] connected: on the person's own connection when it is up, else on a short one that is
     * closed afterwards. False when the watch could not be reached.
     */
    suspend fun withWatch(address: String, block: suspend () -> Boolean): Boolean = linkLock.withLock {
        val userConnection = sessionManager.isReady &&
            sessionManager.sessionState.value.cause != ConnectionCause.BACKGROUND_READ
        if (userConnection && repository.isConnectedTo(address)) return@withLock block()

        // Another connection (a health read, another watch) finishes first.
        withTimeoutOrNull(BUSY_TIMEOUT_MS) {
            while (sessionManager.activeSession != null) delay(1_000)
        } ?: return@withLock false
        connectAndDisconnect(address, block)
    }

    private suspend fun connectAndDisconnect(address: String, block: suspend () -> Boolean): Boolean {
        NotificationConnection.active.value = true
        BackgroundConnection.active = true
        try {
            if (!coordinator.connectForNotification(address)) return false
            withTimeoutOrNull(READY_TIMEOUT_MS) {
                sessionManager.sessionState.first { it.phase is SessionPhase.Ready }
            } ?: return false
            return block()
        } finally {
            if (repository.isConnectedTo(address)) {
                // Allowed by the person meanwhile: the connection is theirs now.
                if (AlwaysConnectedAllow.isEnabled(address)) sessionManager.activeSession?.promoteToUser()
                else repository.disconnect()
            }
            if (!AlwaysConnectedAllow.isEnabled(address)) {
                withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                    while (sessionManager.activeSession != null) delay(100)
                }
            }
            delay(SETTLE_MS)
            BackgroundConnection.active = false
            NotificationConnection.active.value = false
        }
    }

    private suspend fun drain(address: String) {
        while (true) {
            val pending = take(address) ?: return
            val outcome = repository.sendAppNotificationAndWait(pending.notification)
            if (outcome != NotificationSender.Outcome.SENT) {
                pending.onFailed()
                AppLog.log(LogSource.App, "Phone notification not sent: $outcome")
            }
        }
    }

    @Synchronized
    private fun nextAddress(): String? {
        val oldest = System.currentTimeMillis() - MAX_AGE_MS
        queue.values.removeAll { it.postedMs < oldest }
        return queue.values.firstOrNull()?.address ?: run {
            worker = null
            null
        }
    }

    @Synchronized
    private fun take(address: String): Pending? {
        val entry = queue.entries.firstOrNull { it.value.address == address } ?: return null
        queue.remove(entry.key)
        return entry.value
    }

    private fun drop(address: String, why: String) {
        var count = 0
        while (true) {
            (take(address) ?: break).onFailed()
            count++
        }
        if (count > 0) AppLog.log(LogSource.App, "Phone notifications: $count dropped, watch $why")
    }

    private companion object {
        const val MAX_PENDING = 10
        const val MAX_AGE_MS = 5 * 60_000L
        const val READY_TIMEOUT_MS = 30_000L
        const val CLOSE_TIMEOUT_MS = 5_000L
        const val SETTLE_MS = 500L
        const val BUSY_TIMEOUT_MS = 4 * 60_000L
    }
}
