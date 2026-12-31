package org.avmedia.gshockGoogleSync.pairing

import org.avmedia.gshockGoogleSync.session.BackgroundConnection
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.os.Build
import androidx.core.location.LocationManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.avmedia.gshockGoogleSync.utils.LocalDataStorage
import org.avmedia.gshockapi.EventAction
import org.avmedia.gshockapi.ProgressEvents
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CompanionDeviceCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: GShockRepository,
    private val backgroundHealthRead: org.avmedia.gshockGoogleSync.session.BackgroundHealthRead,
    private val sessionManager: org.avmedia.gshockGoogleSync.session.SessionManager
) {
    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeScanAddresses: Set<String>? = null
    private val localStorageCleanupMutex = Mutex()

    /** Addresses with an attempt loop running: a second request for the same watch joins the first. */
    private val connecting = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    init {
        ProgressEvents.subscribe(
            arrayOf(
                EventAction("DeviceAppeared") {
                    val address = ProgressEvents.getPayload("DeviceAppeared") as? String
                    if (address.isNullOrBlank()) {
                        Timber.e("DeviceAppeared triggered without a valid address")
                    } else {
                        val normalizedAddress = address.uppercase()
                        Timber.i("Device appeared: $normalizedAddress")
                        val name = LocalDataStorage.getDeviceName(context, normalizedAddress).orEmpty()
                        val isAlwaysConnected = org.avmedia.gshockapi.WatchInfo.isAlwaysConnected(name)
                        if (!org.avmedia.gshockGoogleSync.session.WatchList.admits(normalizedAddress)) {
                            // The watch list is open for a pairing or another watch: this one waits.
                            Timber.i("Watch list open: $normalizedAddress does not connect now")
                        } else if (isAlwaysConnected && !org.avmedia.gshockGoogleSync.session.AlwaysConnectedAllow.isEnabled(normalizedAddress)) {
                            // Its switch is off: it connects only for a background read of its health data, when no watch has been
                            // connected for ten minutes (the app is not in use).
                            if (backgroundHealthRead.mayStart(normalizedAddress, name)) {
                                Timber.i("Background health read of $normalizedAddress ($name)")
                                coordinatorScope.launch { connectWithRetries(normalizedAddress, background = true) }
                            } else {
                                Timber.i("Ignoring DeviceAppeared for always-connected watch $normalizedAddress ($name): switch OFF, no background read due")
                            }
                        } else {
                            coordinatorScope.launch { connectWithRetries(normalizedAddress, background = false) }
                        }
                    }
                },
                EventAction("DeviceDisappeared") {
                    val address = ProgressEvents.getPayload("DeviceDisappeared") as? String
                    if (address.isNullOrBlank()) {
                        Timber.e("DeviceDisappeared triggered without a valid address")
                    } else {
                        Timber.i("Device disappeared: $address")
                    }
                }
            )
        )
    }

    /** Connects [address] now (a watch chosen from the watch list), retrying while it advertises. */
    fun connectNow(address: String) {
        coordinatorScope.launch { connectWithRetries(address.uppercase(), background = false) }
    }

    /**
     * A short attempt to reach [address] to send notifications. False when another attempt is running or the watch does
     * not answer. The caller marks the [BackgroundConnection] and disconnects.
     */
    suspend fun connectForNotification(address: String): Boolean {
        if (connecting.isNotEmpty() || !connecting.add(address)) return false
        try {
            repository.stopScan()
            val windowEnd = System.currentTimeMillis() + NOTIFICATION_WINDOW_MS
            while (System.currentTimeMillis() < windowEnd) {
                try {
                    repository.waitForConnection(address)
                    return repository.isConnectedTo(address)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w("Notification connection refused for $address: ${error.message}")
                    repository.disconnect()
                    abandonSession()
                    delay(CONNECTION_RETRY_DELAY_MS)
                }
            }
            return false
        } finally {
            connecting.remove(address)
        }
    }

    /** Only when no other watch is being connected: the session could be that one's. */
    private fun abandonSession() {
        if (connecting.size <= 1) sessionManager.abandonAttempt("Watch not reachable")
    }

    private suspend fun connectWithRetries(normalizedAddress: String, background: Boolean) {
        // A notification delivery holds the one link for a few seconds.
        org.avmedia.gshockGoogleSync.session.NotificationConnection.active.first { !it }
        if (!connecting.add(normalizedAddress)) {
            Timber.i("Already connecting to $normalizedAddress")
            return
        }
        try {
            attemptConnection(normalizedAddress, background)
        } finally {
            connecting.remove(normalizedAddress)
            if (background) BackgroundConnection.active = false
        }
    }

    private suspend fun attemptConnection(normalizedAddress: String, background: Boolean) {
        // Our own gate is gone: an always-connected watch is always admitted. A background window only marks the read.
        Timber.i("Stopping foreground BLE discovery before connecting to $normalizedAddress")
        repository.stopScan()
        // Only this watch counts. Any other connected watch must not block this one.
        if (repository.isConnectedTo(normalizedAddress)) {
            Timber.i("Device already connected. Skipping wait.")
            return
        }

        if (background) {
            BackgroundConnection.active = true
            backgroundHealthRead.noteAttempt(normalizedAddress)
        }

        // Like the official app: while the watch is advertising, retry quickly. A refused
        // attempt fails within about 0.1 s, so a short interval is enough.
        val windowEnd = System.currentTimeMillis() + CONNECTION_WINDOW_MS
        var attempt = 0
        while (System.currentTimeMillis() < windowEnd && !repository.isConnectedTo(normalizedAddress)) {
            if (!org.avmedia.gshockGoogleSync.session.WatchList.admits(normalizedAddress)) {
                Timber.i("Watch list open: stopping the attempts for $normalizedAddress")
                break
            }
            attempt++
            try {
                Timber.i("$normalizedAddress connection attempt $attempt")
                repository.waitForConnection(normalizedAddress)
                if (background) {
                    // A background read: it reads the LifeLog and lets the watch go. It is not the watch the screen shows.
                    try {
                        backgroundHealthRead.readAndDisconnect(normalizedAddress)
                    } finally {
                        BackgroundConnection.active = false
                    }
                    return
                }
                // The watch that just connected is the one the screen shows after it disconnects.
                LocalDataStorage.put(context, "LastDeviceName", org.avmedia.gshockapi.WatchInfo.name)
                // The keep-alive holds the watch; LifeLog is read on-demand on the Health Screen.
                BackgroundConnection.active = false
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.w("Attempt $attempt refused for $normalizedAddress: ${error.message}")
                repository.disconnect()
                abandonSession()
                delay(CONNECTION_RETRY_DELAY_MS)
            }
        }
        BackgroundConnection.active = false
        Timber.i("Advertising window closed without a connection for $normalizedAddress")
    }

    suspend fun init() {
        ensureLocalStorageCleaned()
        syncAssociations()
    }

    /** Turning Bluetooth off drops the registered scan, so it has to be registered again. */
    fun onBluetoothOn() {
        activeScanAddresses = null
        coordinatorScope.launch { init() }
    }

    suspend fun ensureLocalStorageCleaned() {
        localStorageCleanupMutex.withLock {
            val repositoryAssociations = repository.getAssociations(context)
                .mapTo(mutableSetOf(), ::normalizedBluetoothAddress)
            val localAddresses = LocalDataStorage.getDeviceAddresses(context)
            localAddresses.filter { normalizedBluetoothAddress(it) !in repositoryAssociations }
                .forEach { address ->
                    Timber.i("Cleaning up orphaned local association: $address")
                    LocalDataStorage.removeDeviceAddress(context, address)
                }
        }
    }

    private fun isLocationEnabled(): Boolean {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return LocationManagerCompat.isLocationEnabled(locationManager)
    }

    @SuppressLint("NewApi")
    suspend fun syncAssociations() {
        val systemAssociations = repository.getAssociationsWithNames(context)
        systemAssociations.forEach { association ->
            LocalDataStorage.addDeviceAddress(context, association.address)
            association.name?.let { LocalDataStorage.setDeviceName(context, association.address, it) }
        }

        if (LocalDataStorage.get(context, "LastDeviceAddress", "").isNullOrEmpty()) {
            systemAssociations.firstOrNull()?.let {
                LocalDataStorage.put(context, "LastDeviceAddress", it.address)
            }
        }

        // CDM is authoritative for newly paired devices; local storage updates may
        // still be in flight when this synchronization runs.
        val activeAddresses = (
                LocalDataStorage.getDeviceAddresses(context) + systemAssociations.map { it.address }
                ).map { it.uppercase() }.toSet()

        if (!isLocationEnabled()) {
            Timber.w("Location Services disabled — notifying user.")
            ProgressEvents.onNext("LocationServicesDisabled")
            return
        }

        val cdm = context.getSystemService(android.companion.CompanionDeviceManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cdm.myAssociations.forEach { associationInfo ->
                val address = associationInfo.deviceMacAddress?.toString()?.uppercase() ?: return@forEach
                manageDevicePresence(cdm, address, address in activeAddresses)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            val systemAddresses = cdm.associations.map { it.uppercase() }.toSet()
            systemAddresses.forEach { address ->
                val shouldObserve = address in activeAddresses
                try {
                    if (shouldObserve) {
                        repository.startObservingDevicePresence(context, address)
                        Timber.d("CDM presence started (legacy) for $address")
                    } else {
                        @Suppress("DEPRECATION")
                        cdm.stopObservingDevicePresence(address)
                        Timber.d("CDM presence stopped (legacy) for $address")
                    }
                } catch (error: Exception) {
                    if (shouldObserve) Timber.e(error, "Legacy presence failed for $address")
                }
            }
        } else {
            Timber.i("CDM presence observation not available on API ${Build.VERSION.SDK_INT}, relying on the PendingIntent scan")
        }

        startFallbackScan(activeAddresses.toList())
    }

    @SuppressLint("NewApi")
    private fun manageDevicePresence(
        cdm: android.companion.CompanionDeviceManager,
        address: String,
        shouldObserve: Boolean
    ) {
        try {
            if (shouldObserve) {
                repository.startObservingDevicePresence(context, address)
                Timber.d("CDM presence started for $address")
            } else {
                @Suppress("DEPRECATION")
                cdm.stopObservingDevicePresence(address)
                Timber.d("CDM presence stopped for $address")
            }
        } catch (error: Throwable) {
            if (shouldObserve) Timber.e(error, "CDM presence management failed for $address")
        }
    }

    @SuppressLint("NewApi")
    suspend fun checkPairedDevicesOrNotify() {
        val associations = repository.getAssociationsWithNames(context)
        if (associations.isEmpty() && LocalDataStorage.getDeviceAddresses(context).isEmpty()) {
            ProgressEvents.onNext("NoPairedDevices")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startFallbackScan(addresses: List<String>) {
        val normalizedAddresses = addresses.map { it.uppercase() }.toSet()
        if (activeScanAddresses == normalizedAddresses) {
            Timber.d("Fallback scan already running for these addresses. Skipping restart.")
            return
        }

        val intent = Intent(context, BleScanReceiver::class.java)
        val pendingIntent = android.app.PendingIntent.getBroadcast(
            context,
            0,
            intent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
        )
        repository.startFallbackScan(context, addresses, pendingIntent)
        activeScanAddresses = normalizedAddresses.takeIf { addresses.isNotEmpty() }
    }

    private companion object {
        const val NOTIFICATION_WINDOW_MS = 30_000L
        const val CONNECTION_RETRY_DELAY_MS = 200L
        const val CONNECTION_WINDOW_MS = 120_000L
    }
}

private fun normalizedBluetoothAddress(address: String): String =
    address.uppercase().filter(Char::isLetterOrDigit)

object CompanionDeviceEventGate {
    private const val DEDUP_WINDOW_MS = 5_000L
    private val lastEmittedTime = mutableMapOf<Pair<String, String>, Long>()
    private val cdmLastFiredTime = mutableMapOf<Pair<String, String>, Long>()

    @Synchronized
    fun recordCdmEvent(address: String, eventType: String): Boolean {
        val key = address to eventType
        val now = System.currentTimeMillis()
        if (now - (lastEmittedTime[key] ?: 0L) < DEDUP_WINDOW_MS) {
            Timber.d("CompanionDeviceEventGate: suppressing duplicate CDM $eventType for $address")
            return false
        }
        lastEmittedTime[key] = now
        cdmLastFiredTime[key] = now
        return true
    }

    @Synchronized
    fun recordBleEvent(address: String, eventType: String): Boolean {
        val key = address to eventType
        val now = System.currentTimeMillis()
        if (now - (cdmLastFiredTime[key] ?: 0L) < DEDUP_WINDOW_MS) {
            Timber.d("CompanionDeviceEventGate: suppressing BLE $eventType for $address (CDM already active)")
            return false
        }
        if (now - (lastEmittedTime[key] ?: 0L) < DEDUP_WINDOW_MS) {
            Timber.d("CompanionDeviceEventGate: suppressing duplicate BLE $eventType for $address")
            return false
        }
        lastEmittedTime[key] = now
        return true
    }
}
