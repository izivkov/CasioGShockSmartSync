package org.avmedia.gshockapi.ble

import org.avmedia.gshockapi.io.CachedIO
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import no.nordicsemi.android.ble.BleManager
import no.nordicsemi.android.ble.observer.ConnectionObserver
import org.avmedia.gshockapi.ProgressEvents
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.CommandTable
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WriteResult
import timber.log.Timber
import java.util.UUID

enum class ConnectionState {
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    DISCONNECTING,
}

typealias OnConnectedType = (String, String) -> Unit

internal fun resolveDeviceName(name: String?): String = name?.takeIf { it.isNotBlank() } ?: "CASIO"

internal fun resolveWriteType(
    preferredWithResponse: Boolean,
    properties: Int,
): Int? {
    val supportsWrite = properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
    val supportsWriteWithoutResponse =
        properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0

    return when {
        preferredWithResponse && supportsWrite -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        !preferredWithResponse && supportsWriteWithoutResponse -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        supportsWrite -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        supportsWriteWithoutResponse -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else -> null
    }
}

enum class GetSetMode {
    GET,
    SET,
    NOTIFY,
    DATA_REQUEST,
    SP_REQUEST,
    SP_DATA,
    CONVOY,
}

interface GShock {
    suspend fun connect(
        device: BluetoothDevice,
        onConnected: (String, String) -> Unit,
    )

    fun release()

    fun close()

    fun setDataCallback(dataCallback: IDataReceived?)

    /** The handler now installed (null when none). */
    fun currentDataCallback(): IDataReceived?

    fun enableNotifications()

    var connectionState: ConnectionState

    suspend fun write(
        handle: GetSetMode,
        data: ByteArray,
    )

    /** Like [write], and true only when Android reported the write done (the write result, for a write with response). */
    suspend fun writeChecked(
        handle: GetSetMode,
        data: ByteArray,
    ): Boolean

    /** [writeChecked] with the GATT status of a failed write, when Android gave one. */
    suspend fun writeResult(
        handle: GetSetMode,
        data: ByteArray,
    ): WriteResult = WriteResult(writeChecked(handle, data))

    /**
     * Like [write], but returns only once the write has completed: true if it succeeded,
     * false if it failed or could not be sent.
     */
    suspend fun writeAndWait(
        handle: GetSetMode,
        data: ByteArray,
    ): Boolean = writeChecked(handle, data)

    fun isServiceSupported(handle: GetSetMode): Boolean

    /** True once this link's characteristics are discovered; false while the link is away (between a drop and the next discovery). */
    fun servicesKnown(): Boolean = true
}

class IGShockManager(
    context: Context,
) : GShock by GShockManagerImpl(context)

private class GShockManagerImpl(
    context: Context,
) : BleManager(context), GShock {
    private var readCharacteristicHolder: BluetoothGattCharacteristic? = null
    private var writeCharacteristicHolder: BluetoothGattCharacteristic? = null
    private var writeCharacteristicHolderNotifications: BluetoothGattCharacteristic? = null
    private var writeCharacteristicHolderDataRequest: BluetoothGattCharacteristic? = null
    private var writeCharacteristicHolderSPRequest: BluetoothGattCharacteristic? = null
    private var writeCharacteristicHolderSPData: BluetoothGattCharacteristic? = null
    private var writeCharacteristicHolderConvoy: BluetoothGattCharacteristic? = null

    var dataReceivedCallback: IDataReceived? = null
    private lateinit var device: BluetoothDevice
    override var connectionState = ConnectionState.DISCONNECTED
    private lateinit var onConnected: OnConnectedType

    /** What the end of this manager's connection reports: a drop of a link that was up, or the end of an attempt. */
    private val ends = ConnectionEnds()

    init {
        connectionObserver = ConnectionEventHandler()
    }

    override fun initialize() {
        ProgressEvents.onNext("BleManagerInitialized")
        requestMtu(256)
            .with { _, mtu -> Timber.i("Negotiated BLE MTU: $mtu") }
            .fail { _, status -> Timber.w("Failed to negotiate BLE MTU: $status") }
            .enqueue()
        registerNotifications()
    }

    // Characteristic map — stores all discovered characteristic UUIDs and properties
    private data class CharacteristicInfo(
        val uuid: UUID,
        val properties: Int,
    )

    private val characteristicUUIDs = mutableMapOf<String, CharacteristicInfo>()
    private val notifiableCharacteristics = mutableListOf<BluetoothGattCharacteristic>()

    private fun initCharacteristicsMap(gatt: BluetoothGatt) {
        characteristicUUIDs.clear()
        notifiableCharacteristics.clear()
        gatt.services.forEach { service ->
            service.characteristics.forEach { char ->
                characteristicUUIDs[char.uuid.toString()] =
                    CharacteristicInfo(
                        uuid = char.uuid,
                        properties = char.properties,
                    )
            }
        }

        Timber.d("Found ${characteristicUUIDs.size} characteristics:")
        characteristicUUIDs.forEach { (key, info) ->
            Timber.i("UUID: $key, Properties: ${propsToString(info.properties)}")
        }

        // Keep discovered notify characteristics for initialize(), where the manager serializes
        // notification setup with MTU negotiation before it reports the device ready.
        org.avmedia.gshockapi.casio.NotificationSubscriptions.beginDiscovery()
        gatt.services.forEach { service ->
            service.characteristics.forEach { char ->
                val hasNotify = char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                val hasIndicate = char.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                if (hasNotify || hasIndicate) notifiableCharacteristics.add(char)
            }
        }
    }

    private fun registerNotifications() {
        for (char in notifiableCharacteristics) {
            if (!org.avmedia.gshockapi.casio.NotificationSubscriptions.claim(char.uuid)) continue
            setNotificationCallback(char).with { _, data ->
                val hexData =
                    data.value?.joinToString(separator = " ", prefix = "0x") {
                        String.format("%02X", it)
                    }
                Timber.d("Notification from ${char.uuid}: $hexData")
                org.avmedia.gshockapi.casio.NotificationSubscriptions.logNotification(char.uuid, hexData)
                org.avmedia.gshockapi.casio.WatchLink.onNotification(char.uuid, hexData)
                org.avmedia.gshockapi.casio.WatchLink.withSource(char.uuid) { dataReceivedCallback?.dataReceived(hexData) }
            }
            Timber.i("=======> registered notification callback for ${char.uuid}")
            enableNotifications(char)
                .fail { _, status ->
                    Timber.d("Failed to enable notifications for ${char.uuid}: $status")
                }
                .done {
                    Timber.d("Subscribed to notifications: ${char.uuid}")
                }
                .enqueue()
        }
    }

    @SuppressLint("MissingPermission")
    private val scope = CoroutineScope(Dispatchers.IO)

    override suspend fun connect(
        device: BluetoothDevice,
        onConnected: OnConnectedType,
    ) {
        this.onConnected = onConnected
        org.avmedia.gshockapi.casio.ConnectionSetup.reset()

        connect(device)
            .retry(3, 100)
            .useAutoConnect(true)
            .done {
                Timber.d("Connected with autoConnect!")
            }
            .fail { _, status -> Timber.d("Failed with status $status") }
            .enqueue()
    }

    override fun close() {
        super.close()
    }

    override fun release() {
        ends.released()
        connectionState = ConnectionState.DISCONNECTING

        scope.cancel()
        cancelQueue()

        close()

        readCharacteristicHolder = null
        writeCharacteristicHolder = null
        writeCharacteristicHolderNotifications = null
        writeCharacteristicHolderDataRequest = null
        writeCharacteristicHolderSPRequest = null
        writeCharacteristicHolderSPData = null
        writeCharacteristicHolderConvoy = null
        characteristicUUIDs.clear()
        org.avmedia.gshockapi.casio.NotificationSubscriptions.clear()

        if (isReady) {
            disconnect().enqueue()
        }
    }

    override fun setDataCallback(dataCallback: IDataReceived?) {
        dataReceivedCallback = dataCallback
    }

    override fun currentDataCallback(): IDataReceived? = dataReceivedCallback

    override fun enableNotifications() {
        // No-op: notifications are now enabled for all notifiable characteristics
        // in initialize(). Kept for interface compatibility.
    }

    // Connection events
    inner class ConnectionEventHandler : ConnectionObserver {
        override fun onDeviceConnecting(device: BluetoothDevice) {
            Timber.i("$device onDeviceConnecting")
            ends.connecting()
            connectionState = ConnectionState.CONNECTING
        }

        @SuppressLint("MissingPermission")
        override fun onDeviceConnected(device: BluetoothDevice) {
            Timber.i("$device onDeviceConnected — waiting for service discovery")
            ProgressEvents.onNext("ConnectionStarted")
            connectionState = ConnectionState.CONNECTING
            org.avmedia.gshockapi.casio.ConnectionSetup.reset()
        }

        override fun onDeviceFailedToConnect(
            device: BluetoothDevice,
            reason: Int,
        ) {
            Timber.w("$device onDeviceFailedToConnect, reason=$reason")
            connectionState = ConnectionState.DISCONNECTED
            // An attempt the app let go already: its waiter has ended, and a new attempt may be waiting now.
            if (!ends.failedEndsAttempt()) {
                Timber.i("$device: failure of an attempt this app let go, not reported")
                return
            }
            ProgressEvents.onNext("ConnectionFailed")
            ProgressEvents.onNext(ConnectionEnds.ATTEMPT_ENDED, device)
        }

        @SuppressLint("MissingPermission")
        override fun onDeviceReady(device: BluetoothDevice) {
            Timber.i("$device DeviceReady")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                device.bondState != BluetoothDevice.BOND_BONDED
            ) {
                device.createBond()
            }

            val name = resolveDeviceName(device.name)
            onConnected(name, device.address)

            ends.ready()
            connectionState = ConnectionState.CONNECTED
            ProgressEvents.onNext("DeviceName", name)
            ProgressEvents.onNext("DeviceAddress", device.address)
            // Everything read from the watch before belongs to the connection before: the cache lives as long as a connection,
            // and is cleared here, for every connection, before anyone is told it is ready.
            CachedIO.clearCache()
            ProgressEvents.onNext("ConnectionSetupComplete", device)

            Timber.i("onDeviceReady: complete")
        }

        override fun onDeviceDisconnecting(device: BluetoothDevice) {
            Timber.i("$device onDeviceDisconnecting")
            connectionState = ConnectionState.DISCONNECTING
        }

        override fun onDeviceDisconnected(
            device: BluetoothDevice,
            reason: Int,
        ) {
            val end = ends.disconnected()
            CachedIO.cancelPending()
            if (end.reportsDrop) {
                ProgressEvents.onNext("Disconnect", device)
            } else {
                org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
                    "Connection to ${device.address} ended before it was up, after this app let it go: not a link drop",
                )
            }
            if (end.endsAttempt) ProgressEvents.onNext(ConnectionEnds.ATTEMPT_ENDED, device)
            org.avmedia.gshockapi.casio.ConnectionSetup.onLinkLost()
            // A LifeLog read in progress ends with the link (it must not run its setup on the next one).
            org.avmedia.gshockapi.io.H5600HealthIO.onLinkLost()

            Timber.d("Device disconnected with reason: $reason")
            when (reason) {
                ConnectionObserver.REASON_NOT_SUPPORTED -> Timber.e("Device not supported")
                ConnectionObserver.REASON_TERMINATE_LOCAL_HOST -> Timber.d("Terminated by local host")
                ConnectionObserver.REASON_TERMINATE_PEER_USER -> Timber.d("Terminated by peer device")
                ConnectionObserver.REASON_CANCELLED,
                ConnectionObserver.REASON_SUCCESS,
                ConnectionObserver.REASON_TIMEOUT,
                ConnectionObserver.REASON_LINK_LOSS,
                ConnectionObserver.REASON_UNKNOWN,
                    -> {
                    Timber.d("Standard disconnection: $reason")
                }
            }
            connectionState = ConnectionState.DISCONNECTED

            readCharacteristicHolder = null
            writeCharacteristicHolder = null
            writeCharacteristicHolderNotifications = null
            writeCharacteristicHolderSPRequest = null
            writeCharacteristicHolderSPData = null
            writeCharacteristicHolderConvoy = null
            characteristicUUIDs.clear()

            System.gc()
        }
    }

    @SuppressLint("NewApi", "MissingPermission")
    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        Timber.i("isRequiredServiceSupported called, services found: ${gatt.services.size}")
        initCharacteristicsMap(gatt)

        gatt.getService(CasioConstants.WATCH_FEATURES_SERVICE_UUID)?.apply {
            readCharacteristicHolder =
                getCharacteristic(
                    CasioConstants.CASIO_READ_REQUEST_FOR_ALL_FEATURES_CHARACTERISTIC_UUID,
                )
            writeCharacteristicHolder =
                getCharacteristic(
                    CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID,
                )
            if (findCharacteristic(gatt, CasioConstants.CASIO_NOTIFICATION_CHARACTERISTIC_UUID)) {
                writeCharacteristicHolderNotifications =
                    getCharacteristic(
                        CasioConstants.CASIO_NOTIFICATION_CHARACTERISTIC_UUID,
                    )
            }
            writeCharacteristicHolderDataRequest =
                getCharacteristic(
                    CasioConstants.CASIO_DATA_REQUEST_CHARACTERISTIC_UUID,
                )
            if (findCharacteristic(gatt, CasioConstants.CASIO_SET_CONFIGURATION_CHARACTERISTIC_UUID)) {
                writeCharacteristicHolderSPRequest =
                    getCharacteristic(
                        CasioConstants.CASIO_SET_CONFIGURATION_CHARACTERISTIC_UUID,
                    )
            }
            if (findCharacteristic(gatt, CasioConstants.CASIO_GET_CONFIGURATION_CHARACTERISTIC_UUID)) {
                writeCharacteristicHolderSPData =
                    getCharacteristic(
                        CasioConstants.CASIO_GET_CONFIGURATION_CHARACTERISTIC_UUID,
                    )
            }
            if (findCharacteristic(gatt, CasioConstants.CASIO_CONVOY_CHARACTERISTIC_UUID)) {
                writeCharacteristicHolderConvoy =
                    getCharacteristic(
                        CasioConstants.CASIO_CONVOY_CHARACTERISTIC_UUID,
                    )
            }
            Timber.i("isRequiredServiceSupported returning true")
            return true
        }
        Timber.w("isRequiredServiceSupported returning false — WATCH_FEATURES_SERVICE_UUID not found")
        return false
    }

    private fun findCharacteristic(
        gatt: BluetoothGatt,
        uuid: UUID,
    ): Boolean {
        gatt.services.forEach { service ->
            service.characteristics.forEach { char ->
                if (char.uuid == uuid) {
                    Timber.i("Found characteristic: ${char.uuid} (${propsToString(char.properties)})")
                    return true
                }
            }
        }
        return false
    }

    private fun propsToString(properties: Int): String {
        val props = mutableListOf<String>()
        if (properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) props.add("READ")
        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) props.add("WRITE")
        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) props.add("WRITE_NO_RESPONSE")
        if (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) props.add("NOTIFY")
        if (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) props.add("INDICATE")
        if (properties and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE != 0) props.add("SIGNED_WRITE")
        if (properties and BluetoothGattCharacteristic.PROPERTY_BROADCAST != 0) props.add("BROADCAST")
        return props.joinToString(" | ")
    }

    /* GW-5600
    I/BleExtensionsKt: Service 00001801-0000-1000-8000-00805f9b34fb
    Characteristics:
    |--
    I/BleExtensionsKt: Service 00001800-0000-1000-8000-00805f9b34fb
    Characteristics:
    |--00002a00-0000-1000-8000-00805f9b34fb: READABLE
    |--00002a01-0000-1000-8000-00805f9b34fb: READABLE
    I/BleExtensionsKt: Service 00001804-0000-1000-8000-00805f9b34fb
    Characteristics:
    |--00002a07-0000-1000-8000-00805f9b34fb: READABLE
    I/BleExtensionsKt: Service 26eb000d-b012-49a8-b1f8-394fb2032b0f
    Characteristics:
    |--26eb002c-b012-49a8-b1f8-394fb2032b0f: WRITABLE WITHOUT RESPONSE
    |--26eb002d-b012-49a8-b1f8-394fb2032b0f: WRITABLE, NOTIFIABLE
    |------00002902-0000-1000-8000-00805f9b34fb: EMPTY
    |--26eb0023-b012-49a8-b1f8-394fb2032b0f: WRITABLE, NOTIFIABLE
    |------00002902-0000-1000-8000-00805f9b34fb: EMPTY
    |--26eb0024-b012-49a8-b1f8-394fb2032b0f: WRITABLE WITHOUT RESPONSE, NOTIFIABLE
    |------00002902-0000-1000-8000-00805f9b34fb: EMPTY
     */

    /* DW-H5600
  Service: 00001801-0000-1000-8000-00805f9b34fb
  Service: 00001800-0000-1000-8000-00805f9b34fb
    └─ Characteristic: 00002a00-0000-1000-8000-00805f9b34fb (READ)
    └─ Characteristic: 00002a01-0000-1000-8000-00805f9b34fb (READ)
    └─ Characteristic: 00002a04-0000-1000-8000-00805f9b34fb (READ)
    └─ Characteristic: 00002aa6-0000-1000-8000-00805f9b34fb (READ)
  Service: 00001804-0000-1000-8000-00805f9b34fb
    └─ Characteristic: 00002a07-0000-1000-8000-00805f9b34fb (READ)
  Service: 26eb000d-b012-49a8-b1f8-394fb2032b0f
    └─ Characteristic: 26eb0023-b012-49a8-b1f8-394fb2032b0f (WRITE | NOTIFY)
    └─ Characteristic: 26eb0024-b012-49a8-b1f8-394fb2032b0f (WRITE_NO_RESPONSE | NOTIFY)
    └─ Characteristic: 26eb002c-b012-49a8-b1f8-394fb2032b0f (WRITE_NO_RESPONSE)
    └─ Characteristic: 26eb002d-b012-49a8-b1f8-394fb2032b0f (WRITE | NOTIFY)
    └─ Characteristic: 26eb0030-b012-49a8-b1f8-394fb2032b0f (WRITE_NO_RESPONSE) // unique to DW-H5600
     */

    /* GW-BX5600
  Service: 26eb000d-b012-49a8-b1f8-394fb2032b0f
    └─ Characteristic: 26eb002c-b012-49a8-b1f8-394fb2032b0f (WRITE_NO_RESPONSE)         handle 0x000c
    └─ Characteristic: 26eb002d-b012-49a8-b1f8-394fb2032b0f (WRITE | NOTIFY)            handle 0x000e
    └─ Characteristic: 26eb0023-b012-49a8-b1f8-394fb2032b0f (WRITE | NOTIFY)            handle 0x0011
    └─ Characteristic: 26eb0024-b012-49a8-b1f8-394fb2032b0f (WRITE_NO_RESPONSE | NOTIFY) handle 0x0014
    └─ Characteristic: 26eb002e-b012-49a8-b1f8-394fb2032b0f (WRITE_NO_RESPONSE)         handle 0x0017  SP_REQUEST
    └─ Characteristic: 26eb002f-b012-49a8-b1f8-394fb2032b0f (WRITE | NOTIFY)            handle 0x0019  SP_DATA
     */

    override fun servicesKnown(): Boolean = characteristicUUIDs.isNotEmpty()

    override fun isServiceSupported(handle: GetSetMode): Boolean {
        val uuid =
            when (handle) {
                GetSetMode.GET -> CasioConstants.CASIO_READ_REQUEST_FOR_ALL_FEATURES_CHARACTERISTIC_UUID
                GetSetMode.SET -> CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID
                GetSetMode.NOTIFY -> CasioConstants.CASIO_NOTIFICATION_CHARACTERISTIC_UUID
                GetSetMode.DATA_REQUEST -> CasioConstants.CASIO_DATA_REQUEST_CHARACTERISTIC_UUID
                GetSetMode.SP_REQUEST -> CasioConstants.CASIO_SET_CONFIGURATION_CHARACTERISTIC_UUID
                GetSetMode.SP_DATA -> CasioConstants.CASIO_GET_CONFIGURATION_CHARACTERISTIC_UUID
                GetSetMode.CONVOY -> CasioConstants.CASIO_CONVOY_CHARACTERISTIC_UUID
            }
        return characteristicUUIDs.containsKey(uuid.toString())
    }

    override suspend fun write(
        handle: GetSetMode,
        data: ByteArray,
    ) {
        writeChecked(handle, data)
    }

    override suspend fun writeChecked(
        handle: GetSetMode,
        data: ByteArray,
    ): Boolean = writeResult(handle, data).ok

    override suspend fun writeResult(
        handle: GetSetMode,
        data: ByteArray,
    ): WriteResult {
        // The link is away (an always-connected watch drops by design): wait for it, else fail plainly.
        if (characteristicUUIDs.isEmpty() &&
            !ReconnectWait.awaitLink({ characteristicUUIDs.isNotEmpty() && writeCharacteristicHolder != null })
        ) {
            ProgressEvents.onNext("ApiError", ReconnectWait.NOT_CONNECTED_MESSAGE)
            return WriteResult(false)
        }

        if (!isServiceSupported(handle)) {
            Timber.e("${handle.name.lowercase()} feature not supported")
            return WriteResult(false)
        }

        val characteristic =
            when (handle) {
                GetSetMode.GET -> readCharacteristicHolder
                GetSetMode.SET -> writeCharacteristicHolder
                GetSetMode.NOTIFY -> writeCharacteristicHolderNotifications
                GetSetMode.DATA_REQUEST -> writeCharacteristicHolderDataRequest
                GetSetMode.SP_REQUEST -> writeCharacteristicHolderSPRequest
                GetSetMode.SP_DATA -> writeCharacteristicHolderSPData
                GetSetMode.CONVOY -> writeCharacteristicHolderConvoy
            }

        val preferredWithResponse = WatchChannel.of(handle).withResponse
        val writeType = characteristic?.let { resolveWriteType(preferredWithResponse, it.properties) }
        if (writeType == null) {
            Timber.e(
                "Cannot write handle=${handle.name} characteristic=${characteristic?.uuid}: " +
                        "properties=${characteristic?.properties?.let(::propsToString) ?: "unavailable"}",
            )
            return WriteResult(false)
        }

        val isStartupRead = handle == GetSetMode.GET && data.firstOrNull()?.toInt()?.and(0xFF) in setOf(0x10, 0x22)
        val requestHex = data.joinToString(" ") { "%02X".format(it) }
        if (isStartupRead) {
            Timber.i("Queueing startup read: request=0x$requestHex characteristic=${characteristic?.uuid} writeType=$writeType")
        }

        return try {
            val finished = CompletableDeferred<WriteResult>()
            writeCharacteristic(characteristic, data, writeType)
                .done {
                    if (isStartupRead) Timber.i("Startup read write completed: request=0x$requestHex")
                    if (handle == GetSetMode.SET) Timber.i("Write ok: request=0x$requestHex")
                    finished.complete(WriteResult(true))
                }
                .fail { _, status ->
                    Timber.e(
                        "Write failed: request=0x$requestHex handle=${handle.name} " +
                                "characteristic=${characteristic?.uuid} " +
                                "properties=${characteristic?.properties?.let(::propsToString)} " +
                                "writeType=$writeType status=$status",
                    )
                    finished.complete(WriteResult(false, status))
                }
                .invalid { finished.complete(WriteResult(false)) }
                .enqueue()
            withTimeoutOrNull(CommandTable.REQUEST_TIMEOUT_MS) { finished.await() }
                ?: WriteResult(false).also { Timber.w("No write result within ${CommandTable.REQUEST_TIMEOUT_MS} ms: request=0x$requestHex") }
        } catch (e: Exception) {
            Timber.e(e, "Error writing to characteristic ${characteristic?.uuid}")
            ProgressEvents.onNext("ApiError", "Failed to write data: ${e.message}")
            disconnect()
            WriteResult(false)
        }
    }
}