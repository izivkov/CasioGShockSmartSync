@file:Suppress("DEPRECATION")

package org.avmedia.gshockapi.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothAdapter.getDefaultAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.avmedia.gshockapi.DeviceInfo
import org.avmedia.gshockapi.ProgressEvents
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.casio.MessageDispatcher
import org.avmedia.gshockapi.casio.WatchLink
import org.avmedia.gshockapi.casio.WatchTransport
import org.avmedia.gshockapi.io.ButtonPressedIO
import timber.log.Timber

object Connection {
    /** The queue's way to the radio: the write result of the current manager, false when there is none. */
    private val ManagerTransport =
        object : WatchTransport {
            override suspend fun write(
                channel: org.avmedia.gshockapi.casio.WatchChannel,
                frame: ByteArray,
            ): Boolean = writeResult(channel, frame).ok

            override suspend fun writeResult(
                channel: org.avmedia.gshockapi.casio.WatchChannel,
                frame: ByteArray,
            ): org.avmedia.gshockapi.casio.WriteResult {
                val manager = bleManager
                if (manager == null) {
                    ProgressEvents.onNext("ApiError", "Connection manager is not initialized")
                    return org.avmedia.gshockapi.casio.WriteResult(false)
                }
                return manager.writeResult(channel.handle, frame)
            }
        }

    init {
        WatchLink.setTransport(ManagerTransport)
    }

    @Volatile
    private var bleManager: IGShockManager? = null
    private lateinit var appContext: Context
    private val scope = CoroutineScope(Dispatchers.IO)

    /** Kept across manager re-creation: a fresh manager would otherwise drop every notification, `49 00` included. */
    @Volatile private var lastDataCallback: IDataReceived? = null

    fun isInitialized(): Boolean = bleManager != null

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
                IGShockManager(appContext).also {
                    it.setDataCallback(lastDataCallback)
                    bleManager = it
                }
            }
        }

    private fun releaseBleManager() {
        val manager =
            synchronized(this) {
                bleManager.also { bleManager = null }
            }
        if (manager != null) Timber.i("Releasing BLE manager; next connection will create a fresh manager")
        WatchLink.queue.clear("The link to the watch was closed.")
        manager?.release()
    }

    private suspend fun connectToDevice(device: BluetoothDevice): ConnectionResult =
        try {
            ButtonPressedIO.resetConnectionKind()
            requireBleManager().connect(device) { name, address ->
                WatchInfo.setNameAndModel(name.trimEnd('\u0000'))
                WatchInfo.setAddress(address)
                Timber.i("onConnected() end")
            }
            ConnectionResult.Success
        } catch (e: Exception) {
            ConnectionResult.Error(e.message ?: "Unknown error")
        }

    fun disconnect() {
        releaseBleManager()
    }

    fun close() {
        releaseBleManager()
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
        ProgressEvents.onNext("ConnectionStarted")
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
                        ProgressEvents.onNext("ApiError", "Connection error: ${result.message}")
                    ConnectionResult.Success -> Unit
                }
            }
            ?: ProgressEvents.onNext("ApiError", "Cannot obtain remote device")
    }

    fun isBluetoothEnabled(context: Context): Boolean {
        val bluetoothManager =
            context.getSystemService(AppCompatActivity.BLUETOOTH_SERVICE) as BluetoothManager
        return bluetoothManager.adapter.isEnabled
    }

    fun breakWait() {
        releaseBleManager()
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
