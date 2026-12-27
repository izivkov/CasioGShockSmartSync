@file:Suppress("DEPRECATION")

package org.avmedia.gshockapi.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothAdapter.getDefaultAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.util.UUID
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.avmedia.gshockapi.DeviceInfo
import org.avmedia.gshockapi.ProgressEvents
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.casio.MessageDispatcher
import org.avmedia.gshockapi.casio.WatchLink
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.link.LinkGatt
import org.avmedia.gshockapi.link.WatchLinks
import java.util.concurrent.ConcurrentHashMap
import org.avmedia.gshockapi.io.ButtonPressedIO
import timber.log.Timber

object Connection {
    /** The link's way to the radio: the current manager's writes and subscriptions, a failure when there is none. */
    private val ManagerGatt = object : LinkGatt {
        override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean = writeResult(channel, frame).ok

        override suspend fun writeResult(channel: WatchChannel, frame: ByteArray): org.avmedia.gshockapi.casio.WriteResult {
            val manager = bleManager
            if (manager == null) {
                ProgressEvents.onNext("ApiError", "Connection manager is not initialized")
                return org.avmedia.gshockapi.casio.WriteResult(false)
            }
            return manager.writeResult(channel.handle, frame)
        }

        override fun notifiable(): List<UUID> = bleManager?.notifiable().orEmpty()

        override suspend fun subscribe(characteristic: UUID): Boolean = bleManager?.subscribe(characteristic) == true

        override fun serviceFound(handle: GetSetMode): Boolean? {
            val m = bleManager ?: return null
            return if (m.servicesKnown()) m.isServiceSupported(handle) else null
        }

        override fun requestConnectionSpeed(fast: Boolean): Boolean = bleManager?.requestConnectionSpeed(fast) == true

        override fun connectionIntervalMs(): Double? = bleManager?.connectionIntervalMs()

        override fun connectionLatency(): Int? = bleManager?.connectionLatency()
    }

    init {
        WatchLink.setTransport(ManagerGatt)
    }

    @Volatile
    private var bleManager: IGShockManager? = null
    private lateinit var appContext: Context
    private val scope = CoroutineScope(Dispatchers.IO)

    /** Kept across manager re-creation: a fresh manager would otherwise drop every notification, `49 00` included. */
    @Volatile private var lastDataCallback: IDataReceived? = null

    fun isInitialized(): Boolean = bleManager != null

    /** The application context once [init] ran (null before, and in JVM tests). */
    internal fun contextOrNull(): Context? = if (::appContext.isInitialized) appContext else null

    @Synchronized
    fun init(context: Context) {
        if (!::appContext.isInitialized) {
            appContext = context.applicationContext
        }

        if (bleManager == null) {
            bleManager = IGShockManager(appContext).also { it.setDataCallback(lastDataCallback) }
            Timber.i("Created BLE manager for connection lifecycle")
        }
    }

    private fun requireBleManager(): IGShockManager =
        bleManager ?: synchronized(this) {
            bleManager ?: run {
                check(::appContext.isInitialized) { "Connection.init(context) must be called first" }
                IGShockManager(appContext).also { it.setDataCallback(lastDataCallback); bleManager = it }
            }
        }

    private fun releaseBleManager() {
        val manager =
            synchronized(this) {
                bleManager.also { bleManager = null }
            }
        closed(manager)
    }

    /** The single-watch manager was let go ([bleManager] no longer holds it): its jobs end, it closes. */
    private fun closed(manager: IGShockManager?) {
        if (manager != null) Timber.i("Releasing BLE manager; next connection will create a fresh manager")
        WatchLink.single.jobs.detach("The link to the watch was closed.")
        manager?.release()
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Two worlds. [concurrent] off (the single-watch API, as upstream uses it): one connection at a time on the
    // single-watch link (WatchLink.single), as before. [concurrent] on: every watch, the first one too, gets a link of
    // its own in [links] with its own manager, reached by its address only. Nothing here picks a watch by itself.
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * Whether watches connect on links of their own ([links], by address), several at once. Off: one connection at a
     * time on the single-watch link, as before. The app turns it on.
     */
    @Volatile var concurrent: Boolean = false

    /** The links of the watches connected with [concurrent] on, by address (upper case): one per watch. */
    val links: WatchLinks = WatchLinks()

    private class Other(val manager: GShock, val link: org.avmedia.gshockapi.link.WatchLink)

    /** The watches on links of their own, by address (upper case). */
    private val others = ConcurrentHashMap<String, Other>().also { o ->
        // One long transfer over all links at a time while several watches have a link.
        org.avmedia.gshockapi.io.TransferGate.active = { o.size > 1 }
    }

    private fun key(address: String) = address.uppercase()

    /** The address of the watch on the first link, null while it holds none. */
    private fun singleAddress(): String? = bleManager?.deviceAddress()

    /** The link of the watch with [address] in [links], null when it has none (the single-watch link is never one). */
    fun linkOf(address: String): org.avmedia.gshockapi.link.WatchLink? = others[key(address)]?.link

    /** The addresses of the watches with a connection (connected, or waiting for their watch to come back). */
    fun watches(): List<String> = listOfNotNull(singleAddress()?.let(::key)) + others.keys

    /** True while the watch with [address] is connected. */
    fun isConnected(address: String): Boolean {
        if (singleAddress()?.equals(address, ignoreCase = true) == true) return bleManager?.connectionState == ConnectionState.CONNECTED
        return others[key(address)]?.manager?.connectionState == ConnectionState.CONNECTED
    }

    /** True while the watch with [address] is connecting. */
    fun isConnecting(address: String): Boolean {
        if (singleAddress()?.equals(address, ignoreCase = true) == true) return bleManager?.connectionState == ConnectionState.CONNECTING
        return others[key(address)]?.manager?.connectionState == ConnectionState.CONNECTING
    }

    /** The gatt of a later watch's link: its own manager's writes and subscriptions. */
    private fun gattOf(manager: () -> IGShockManager?): LinkGatt = object : LinkGatt {
        override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean = writeResult(channel, frame).ok

        override suspend fun writeResult(channel: WatchChannel, frame: ByteArray): org.avmedia.gshockapi.casio.WriteResult =
            manager()?.writeResult(channel.handle, frame) ?: org.avmedia.gshockapi.casio.WriteResult(false)

        override fun notifiable(): List<UUID> = manager()?.notifiable().orEmpty()

        override suspend fun subscribe(characteristic: UUID): Boolean = manager()?.subscribe(characteristic) == true

        override fun serviceFound(handle: GetSetMode): Boolean? {
            val m = manager() ?: return null
            return if (m.servicesKnown()) m.isServiceSupported(handle) else null
        }

        override fun requestConnectionSpeed(fast: Boolean): Boolean = manager()?.requestConnectionSpeed(fast) == true

        override fun connectionIntervalMs(): Double? = manager()?.connectionIntervalMs()

        override fun connectionLatency(): Int? = manager()?.connectionLatency()
    }

    /** The manager and link of a watch that connects on a link of its own. */
    private fun otherFor(address: String): Other =
        others[key(address)] ?: synchronized(this) {
            others[key(address)] ?: run {
                check(::appContext.isInitialized) { "Connection.init(context) must be called first" }
                var made: IGShockManager? = null
                val link = links.open(key(address), gattOf { made })
                val manager = IGShockManager(appContext, { link }, org.avmedia.gshockapi.casio.LinkSubscriptions())
                    .also { it.setDataCallback(lastDataCallback) }
                made = manager
                Timber.i("Created BLE manager for watch ${org.avmedia.gshockapi.log.LogAddress.short(address)}")
                org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("Connection opened for ${org.avmedia.gshockapi.log.LogAddress.short(address)} beside ${org.avmedia.gshockapi.log.LogAddress.short(others.keys).ifEmpty { "none" }}")
                keep(address, manager, link)
            }
        }

    /** The watch with [address] is on [link] with [manager] from now on. */
    private fun keep(address: String, manager: GShock, link: org.avmedia.gshockapi.link.WatchLink): Other =
        Other(manager, link).also { others[key(address)] = it }

    /** A test's watch: [link] with a [manager] that needs no radio. */
    internal fun keepForTest(address: String, manager: GShock, link: org.avmedia.gshockapi.link.WatchLink) {
        keep(address, manager, link)
    }

    /** Ends the connection of a watch on its own link: its jobs end, its link is forgotten. */
    private fun releaseOther(address: String, why: String) {
        val other = others.remove(key(address)) ?: return
        Timber.i("Releasing BLE manager of ${org.avmedia.gshockapi.log.LogAddress.short(address)}")
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("Connection closed for ${org.avmedia.gshockapi.log.LogAddress.short(address)} ($why)")
        links.close(key(address))
        other.manager.release()
    }

    /**
     * Closes the connection of [link]'s watch only while it is still on its link [number]
     * ([org.avmedia.gshockapi.casio.ConnectionSetup.linkNumber]); false: that link ended or was replaced, nothing is
     * closed. The look and the taking are one step under the setup's lock, which the end of a link and the start of the
     * next one need too: a link that came up meanwhile is never the one closed. The closing itself runs outside it.
     */
    internal fun disconnectLink(link: org.avmedia.gshockapi.link.WatchLink, number: Int): Boolean {
        if (link === WatchLink.single) {
            var manager: IGShockManager? = null
            val same = link.connection.setup.ifOnLink(number) { synchronized(this) { manager = bleManager; bleManager = null } }
            if (same) closed(manager)
            return same
        }
        val address = link.key
        val other = others[key(address)]?.takeIf { it.link === link } ?: return false
        var taken = false
        // Both at once for [otherFor]: a connect from now on makes a link and a manager of its own.
        link.connection.setup.ifOnLink(number) {
            synchronized(this) { taken = others.remove(key(address), other).also { if (it) links.forget(link) } }
        }
        if (!taken) return false
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("Connection closed for ${org.avmedia.gshockapi.log.LogAddress.short(address)} (disconnect)")
        link.close()
        other.manager.release()
        return true
    }

    /** Names [link]'s watch, as the first link's connection does through [WatchInfo]. */
    private fun named(link: org.avmedia.gshockapi.link.WatchLink, name: String, address: String) {
        link.watchInfo.setNameAndModel(name)
        ProgressEvents.onNext("DeviceName", link.watchInfo.name, address)
        link.watchInfo.setAddress(address)
        ProgressEvents.onNext("DeviceAddress", address, address)
    }

    /**
     * The watches that only visit (a sync watch: time, health read, waiting writes, then let go). With [concurrent] on
     * every watch takes a link of its own, so this only says which ones they are; kept for the callers that set it.
     */
    @Volatile var visiting: (String) -> Boolean = { false }

    /** True when a connect to [address] takes a link of its own: always with [concurrent] on, never with it off. */
    private fun takesOwnLink(address: String): Boolean = concurrent || others.containsKey(key(address))

    private suspend fun connectToDevice(device: BluetoothDevice): ConnectionResult =
        try {
            if (takesOwnLink(device.address)) {
                val other = otherFor(device.address)
                other.link.button.resetConnectionKind()
                other.manager.connect(device) { name, address ->
                    named(other.link, name.trimEnd('\u0000'), address)
                    Timber.i("onConnected() end: ${org.avmedia.gshockapi.log.LogAddress.short(address)}")
                }
            } else {
                ButtonPressedIO.resetConnectionKind()
                requireBleManager().connect(device) { name, address ->
                    WatchInfo.setNameAndModel(name.trimEnd('\u0000'))
                    WatchInfo.setAddress(address)
                    Timber.i("onConnected() end")
                }
            }
            ConnectionResult.Success
        } catch (e: Exception) {
            ConnectionResult.Error(e.message ?: "Unknown error")
        }

    fun disconnect() {
        releaseBleManager()
    }

    /**
     * Closes the connection of the watch with [address] only: another watch's connection stays. A manager that has not
     * connected a watch yet counts as this one's.
     */
    fun disconnect(address: String) {
        if (others.containsKey(key(address))) {
            releaseOther(address, "disconnect")
            return
        }
        val of = bleManager?.deviceAddress()
        if (of != null && !of.equals(address, ignoreCase = true)) {
            Timber.i("Not disconnecting ${org.avmedia.gshockapi.log.LogAddress.short(address)}: the connection is ${org.avmedia.gshockapi.log.LogAddress.short(of)}")
            return
        }
        releaseBleManager()
    }

    fun close() {
        releaseBleManager()
        others.keys.toList().forEach { releaseOther(it, "close") }
    }

    private fun getConnectionState(): ConnectionState =
        runCatching {
            bleManager?.connectionState ?: ConnectionState.DISCONNECTED
        }.onFailure { error ->
            Timber.e("Connection not initialized. Call Connection.init() before calling this function. ${error.message}")
        }.getOrDefault(ConnectionState.DISCONNECTED)

    fun isConnected(): Boolean {
        return getConnectionState() == ConnectionState.CONNECTED
    }

    fun isConnecting(): Boolean {
        return getConnectionState() == ConnectionState.CONNECTING
    }

    /**
     * Checks Android's own Bluetooth stack for whether the device we believe we're
     * connected to is actually still connected at the OS level. This is
     * authoritative when it can be checked - if the OS says "not connected", our
     * internal flag is definitely wrong, regardless of how recently it changed, so
     * a genuinely healthy but long-idle connection is never affected by this check.
     * Returns null when we can't get a clean answer (no tracked address yet,
     * missing permission, adapter unavailable), so the caller can fall back to the
     * time-based heuristic instead.
     */
    @SuppressLint("MissingPermission")
    private fun isTrackedDeviceConnectedAtOsLevel(): Boolean? {
        val address = WatchInfo.getAddress()
        if (address.isEmpty() || !::appContext.isInitialized) return null

        return runCatching {
            val bluetoothManager =
                appContext.getSystemService(AppCompatActivity.BLUETOOTH_SERVICE) as BluetoothManager
            bluetoothManager.getConnectedDevices(BluetoothProfile.GATT)
                .any { it.address == address }
        }.getOrNull()
    }

    fun teardownConnection() {
        releaseBleManager()
    }

    /** Ends the connection of [address] (a later watch's own, else the first link's, as [teardownConnection]). */
    fun teardownConnection(address: String) = disconnect(address)

    fun validateAddress(address: String?): Boolean = address != null && BluetoothAdapter.checkBluetoothAddress(address)

    @SuppressLint("NewApi")
    fun sendMessage(message: String) {
        MessageDispatcher.sendToWatch(message)
    }

    /** The handler now installed, so a temporary one can be replaced and the same instance put back. */
    fun getDataCallback(): IDataReceived? = requireBleManager().currentDataCallback()

    fun setDataCallback(dataCallback: IDataReceived) {
        lastDataCallback = dataCallback
        requireBleManager().setDataCallback(dataCallback)
        others.values.forEach { it.manager.setDataCallback(dataCallback) }
    }

    /** Puts the request or write in the one queue (the command table decides what goes on the air). */
    fun write(
        handle: GetSetMode,
        data: ByteArray,
    ) {
        WatchLink.write(handle, data)
    }

    /**
     * Writes in call order. Unlike [write], which hands the frame to the queue and returns,
     * this returns only once the write has completed, so consecutive calls from one coroutine
     * reach the watch in the same order, each after the previous one.
     *
     * @return true if the write succeeded, false if it failed or could not be sent.
     */
    suspend fun writeInOrder(
        handle: GetSetMode,
        data: ByteArray,
    ): Boolean = WatchLink.writeChecked(handle, data)

    fun isServiceSupported(handle: GetSetMode): Boolean = bleManager?.isServiceSupported(handle) == true

    /**
     * Whether this link lists the characteristic for [handle]: null while it is not known (no link yet, or between a drop
     * and the next service discovery of an always-connected watch), so a caller does not take "not discovered yet" for
     * "this watch has none".
     */
    fun serviceFound(handle: GetSetMode): Boolean? {
        val m = bleManager ?: return null
        return if (m.servicesKnown()) m.isServiceSupported(handle) else null
    }

    fun startConnection(
        context: Context,
        deviceId: String?,
    ) {
        ProgressEvents.onNext("ConnectionStarted", null, deviceId?.ifEmpty { null })
        scope.launch {
            if (deviceId.isNullOrEmpty()) {
                if (!isBluetoothEnabled(context)) {
                    ProgressEvents.onNext("ApiError", "Bluetooth is disabled")
                    return@launch
                }
                Timber.w("deviceId is null or empty. Listening for any device.")
            } else {
                connectToAddress(deviceId)
            }
        }
    }

    private suspend fun connectToAddress(address: String) {
        getDefaultAdapter()
            ?.getRemoteDevice(address)
            ?.let { device ->
                when (val result = connectToDevice(device)) {
                    is ConnectionResult.Error ->
                        ProgressEvents.onNext("ApiError", "Connection error: ${result.message}", address)
                    ConnectionResult.Success -> Unit
                }
            }
            ?: ProgressEvents.onNext("ApiError", "Cannot obtain remote device", address)
    }

    fun isBluetoothEnabled(context: Context): Boolean {
        val bluetoothManager =
            context.getSystemService(AppCompatActivity.BLUETOOTH_SERVICE) as BluetoothManager
        return bluetoothManager.adapter.isEnabled
    }

    fun breakWait() {
        releaseBleManager()
    }

    /** A wait for [address] ran out: that watch's attempt ends (a later watch's own, else the first link's). */
    fun breakWait(address: String) {
        if (others.containsKey(key(address))) releaseOther(address, "no connection in time") else releaseBleManager()
    }

    fun scan(
        context: Context,
        isBluetoothOn: () -> Boolean,
        filter: (DeviceInfo) -> Boolean,
        onDeviceFound: (DeviceInfo) -> Unit,
    ) {
        GShockScanner.startScan(context, isBluetoothOn, filter, onDeviceFound)
    }

    fun stopScan() {
        GShockScanner.stopScan()
    }

    fun startFallbackScan(
        context: Context,
        addresses: List<String>,
        pendingIntent: android.app.PendingIntent,
    ) {
        GShockScanner.startFallbackScan(context, addresses, pendingIntent)
    }
}

sealed class ConnectionResult {
    object Success : ConnectionResult()

    data class Error(val message: String) : ConnectionResult()
}
