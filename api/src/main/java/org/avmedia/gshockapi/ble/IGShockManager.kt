package org.avmedia.gshockapi.ble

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
import timber.log.Timber
import java.util.UUID

enum class ConnectionState {
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    DISCONNECTING,
}

typealias OnConnectedType = (String, String) -> Unit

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

    /** The address of the watch this manager connects, null before its first connect. */
    fun deviceAddress(): String? = null

    /** Turns the standard heart rate measurement on or off on this connection; false when it could not. */
    suspend fun streamHeartRate(on: Boolean): Boolean = false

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

    /** The characteristics of this connection that notify or indicate, in discovery order. */
    fun notifiable(): List<UUID> = emptyList()

    /** Turns notifications on for one characteristic; true when the descriptor write result came. Called by the link's setup job only. */
    suspend fun subscribe(characteristic: UUID): Boolean = false

    /** Asks Android for the short connection interval ([fast]) or the power-saving one; false when it could not be asked. */
    fun requestConnectionSpeed(fast: Boolean): Boolean = false

    /** The connection interval Android last reported for this connection, in ms; null while it reported none. */
    fun connectionIntervalMs(): Double? = null

    /** The peripheral latency Android last reported for this connection (events the watch may skip); null while it reported none. */
    fun connectionLatency(): Int? = null
}

/**
 * The connection of one watch. [link]: the link its notifications, setup and drops go to (the first link,
 * [org.avmedia.gshockapi.casio.WatchLink.single], unless the connection gives it another). [subscriptions]: which
 * characteristics it subscribed on its current link.
 */
class IGShockManager(
    context: Context,
    link: () -> org.avmedia.gshockapi.link.WatchLink = { org.avmedia.gshockapi.casio.WatchLink.single },
    subscriptions: org.avmedia.gshockapi.casio.LinkSubscriptions = org.avmedia.gshockapi.casio.NotificationSubscriptions,
) : GShock by GShockManagerImpl(context, link, subscriptions)

/** Android reports the connection interval in units of 1.25 ms. */
private const val INTERVAL_UNIT_MS = 1.25

private class GShockManagerImpl(
    context: Context,
    private val link: () -> org.avmedia.gshockapi.link.WatchLink,
    private val subscriptions: org.avmedia.gshockapi.casio.LinkSubscriptions,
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

    /** The address of the watch this manager connects, null before its first connect. */
    override fun deviceAddress(): String? = if (::device.isInitialized) device.address else null
    override var connectionState = ConnectionState.DISCONNECTED
    private lateinit var onConnected: OnConnectedType

    /** The GATT of this connection, for the connection priority (not a queued GATT operation); null while there is none. */
    @Volatile private var currentGatt: BluetoothGatt? = null

    /** The interval Android last reported for this connection (ms); null before its first report. */
    @Volatile private var intervalMs: Double? = null

    /** The latency and the timeout (10 ms units) of that report. */
    @Volatile private var latencyEvents: Int? = null
    @Volatile private var timeoutUnits: Int? = null

    init {
        connectionObserver = ConnectionEventHandler()
        // This watch's heart rate stream is turned on and off by its own manager.
        link().heartRate.control = { on -> streamHeartRate(on) }
        // Every change of the connection parameters, whoever asked (the phone or the watch): one log line per change
        // (the latency alone too: it sets how long the next change takes).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setConnectionParametersListener { _, interval, latency, timeout ->
                val ms = interval * INTERVAL_UNIT_MS
                if (ms != intervalMs || latency != latencyEvents || timeout != timeoutUnits) {
                    org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(
                        "Link interval: %.0f ms (latency %d, timeout %.0f s)".format(ms, latency, timeout / 100.0),
                    )
                }
                intervalMs = ms
                latencyEvents = latency
                timeoutUnits = timeout
            }
        }
    }

    /**
     * Straight to Android, not through the request queue: the queue holds every later write until Android reports new
     * parameters, and it reports none when the watch refuses or nothing changes.
     */
    @SuppressLint("MissingPermission")
    override fun requestConnectionSpeed(fast: Boolean): Boolean {
        val gatt = currentGatt ?: return false
        val priority = if (fast) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
        return runCatching { gatt.requestConnectionPriority(priority) }.getOrDefault(false)
    }

    /** The BLE library's own log from debug up: only its connection state line is used, for the status of a disconnect. */
    override fun getMinLogPriority(): Int = android.util.Log.DEBUG

    /**
     * The library's observer gives a reduced reason ("link loss" for every drop of an auto-connect link); its log line has
     * the status Android reported (0x13 the watch hung up, 0x08 supervision timeout, 0x16 the phone did it).
     */
    override fun log(priority: Int, message: String) {
        val status = DisconnectReason.statusOfDisconnect(message) ?: return
        org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(link().disconnects.onDisconnect(status, System.currentTimeMillis(), intervalMs, latencyEvents, timeoutUnits))
    }

    override fun connectionIntervalMs(): Double? = intervalMs

    override fun connectionLatency(): Int? = latencyEvents

    override fun initialize() {
        super.initialize()
        ProgressEvents.onNext("BleManagerInitialized")
    }

    // Characteristic map — stores all discovered characteristic UUIDs and properties
    private data class CharacteristicInfo(
        val uuid: UUID,
        val properties: Int,
    )

    private val characteristicUUIDs = mutableMapOf<String, CharacteristicInfo>()

    private fun initCharacteristicsMap(gatt: BluetoothGatt) {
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

        // Once per connection: every service and characteristic with its properties (answers whether the watch has a
        // standard heart rate service or another notifying characteristic).
        runCatching {
            val table = gatt.services.map { s ->
                StandardHeartRate.Service(s.uuid, s.characteristics.map { c -> c.uuid to propsToString(c.properties).split(" | ").filter { it.isNotEmpty() } })
            }
            link().heartRate.onDiscovery(table)
            org.avmedia.gshockapi.log.LibraryLog.log(org.avmedia.gshockapi.log.LibraryLog.Source.Watch, "GATT: " + StandardHeartRate.tableLine(table))
        }

        // A new link: notifications must be enabled again (the descriptors are per connection).
        subscriptions.beginDiscovery(link().connection.keepAlive.clock())

        // Every characteristic that notifies gets its callback now (no GATT operation). The descriptor writes are made by
        // the link's setup job, one after the other: made here they overlapped each other and the first request
        // (Android refused them with "prior command is not finished").
        notifiableChars.clear()
        gatt.services.forEach { service ->
            service.characteristics.forEach { char ->
                val hasNotify = char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                val hasIndicate = char.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                if (hasNotify || hasIndicate) {
                    notifiableChars[char.uuid] = char
                    setNotificationCallback(char).with { _, data ->
                        // The standard heart rate measurement is not the watch protocol: it goes to its own sink only.
                        if (char.uuid == StandardHeartRate.MEASUREMENT) {
                            data.value?.let { link().heartRate.onMeasurement(it, System.currentTimeMillis()) }
                            return@with
                        }
                        val hexData =
                            data.value?.joinToString(separator = " ", prefix = "0x") {
                                String.format("%02X", it)
                            }
                        Timber.d("Notification from ${char.uuid}: $hexData")
                        val l = link()
                        subscriptions.logNotification(char.uuid, hexData, l.connection.keepAlive.clock())
                        l.onNotification(char.uuid, org.avmedia.gshockapi.casio.WatchLink.parseHex(hexData))
                        if (l.tracked) {
                            // A watch of the registry: straight to its own link's dispatcher, never through the single-watch one.
                            hexData?.let { l.dispatcher.onReceived(it, source = char.uuid) }
                        } else {
                            org.avmedia.gshockapi.casio.WatchLink.deliveringFor(l) {
                                org.avmedia.gshockapi.casio.WatchLink.withSource(char.uuid) { dataReceivedCallback?.dataReceived(hexData) }
                            }
                        }
                    }
                }
            }
        }
    }

    private val notifiableChars = java.util.concurrent.ConcurrentHashMap<UUID, BluetoothGattCharacteristic>()

    // The standard heart rate measurement only while a stream is wanted (it costs battery on both sides).
    override fun notifiable(): List<UUID> = link().heartRate.subscribable(notifiableChars.keys.toList())

    /** Turns the standard heart rate measurement on or off on this connection; false when the watch has none or it failed. */
    override suspend fun streamHeartRate(on: Boolean): Boolean {
        val char = notifiableChars[StandardHeartRate.MEASUREMENT] ?: return false
        val done = CompletableDeferred<Boolean>()
        val request = if (on) enableNotifications(char) else disableNotifications(char)
        request
            .fail { _, status ->
                Timber.d("Heart rate stream ${if (on) "on" else "off"} failed: $status")
                done.complete(false)
            }
            .done { done.complete(true) }
            .invalid { done.complete(false) }
            .enqueue()
        val ok = withTimeoutOrNull(CommandTable.REQUEST_TIMEOUT_MS) { done.await() } ?: false
        if (ok && on) subscriptions.claim(char.uuid)
        return ok
    }

    override suspend fun subscribe(characteristic: UUID): Boolean {
        val char = notifiableChars[characteristic] ?: return false
        if (!subscriptions.claim(characteristic)) return true
        val done = CompletableDeferred<Boolean>()
        enableNotifications(char)
            .fail { _, status ->
                Timber.d("Failed to enable notifications for $characteristic: $status")
                done.complete(false)
            }
            .done {
                Timber.d("Subscribed to notifications: $characteristic")
                done.complete(true)
            }
            .invalid { done.complete(false) }
            .enqueue()
        return withTimeoutOrNull(CommandTable.REQUEST_TIMEOUT_MS) { done.await() } ?: false
    }

    @SuppressLint("MissingPermission")
    private val scope = CoroutineScope(Dispatchers.IO)

    override suspend fun connect(
        device: BluetoothDevice,
        onConnected: OnConnectedType,
    ) {
        this.onConnected = onConnected
        this.device = device
        link().connection.setup.reset()

        connect(device)
            .retry(3, 100)
            .useAutoConnect(true)
            .done {
                requestMtu(256).enqueue()
                Timber.d("Connected with autoConnect!")
            }
            .fail { _, status -> Timber.d("Failed with status $status") }
            .enqueue()
    }

    override fun close() {
        super.close()
    }

    override fun release() {
        connectionState = ConnectionState.DISCONNECTING

        scope.cancel()
        cancelQueue()

        close()

        currentGatt = null
        intervalMs = null
        readCharacteristicHolder = null
        writeCharacteristicHolder = null
        writeCharacteristicHolderNotifications = null
        writeCharacteristicHolderDataRequest = null
        writeCharacteristicHolderSPRequest = null
        writeCharacteristicHolderSPData = null
        writeCharacteristicHolderConvoy = null
        characteristicUUIDs.clear()
        notifiableChars.clear()
        subscriptions.clear()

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
            connectionState = ConnectionState.CONNECTING
        }

        @SuppressLint("MissingPermission")
        override fun onDeviceConnected(device: BluetoothDevice) {
            Timber.i("$device onDeviceConnected — waiting for service discovery")
            ProgressEvents.onNext("ConnectionStarted", null, device.address)
            connectionState = ConnectionState.CONNECTING
            link().connection.setup.reset()
        }

        override fun onDeviceFailedToConnect(
            device: BluetoothDevice,
            reason: Int,
        ) {
            Timber.w("$device onDeviceFailedToConnect, reason=$reason")
            ProgressEvents.onNext("ConnectionFailed", null, device.address)
            connectionState = ConnectionState.DISCONNECTED
        }

        @SuppressLint("MissingPermission")
        override fun onDeviceReady(device: BluetoothDevice) {
            Timber.i("$device DeviceReady")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                device.bondState != BluetoothDevice.BOND_BONDED
            ) {
                device.createBond()
            }

            if (device.name == null) {
                ProgressEvents.onNext("ApiError", "Cannot obtain device name", device.address)
                return
            }

            val name = device.name ?: "CASIO"
            onConnected(name, device.address)
            // The setup job (subscriptions) runs before any request that was asked meanwhile.
            link().onGattReady()

            connectionState = ConnectionState.CONNECTED
            ProgressEvents.onNext("DeviceName", name, device.address)
            ProgressEvents.onNext("DeviceAddress", device.address, device.address)
            ProgressEvents.onNext("ConnectionSetupComplete", device, device.address)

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
            ProgressEvents.onNext("Disconnect", device, device.address)
            // Jobs asked from now on wait for the link and its setup (up to their deadline); the connection setup starts over.
            // A LifeLog read in progress ends with it (it must not run its setup on the next one).
            link().onGattLost()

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
            currentGatt = null
        intervalMs = null
            latencyEvents = null
            timeoutUnits = null

            readCharacteristicHolder = null
            writeCharacteristicHolder = null
            writeCharacteristicHolderNotifications = null
            writeCharacteristicHolderSPRequest = null
            writeCharacteristicHolderSPData = null
            writeCharacteristicHolderConvoy = null
            characteristicUUIDs.clear()
            notifiableChars.clear()

            System.gc()
        }
    }

    @SuppressLint("NewApi", "MissingPermission")
    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        Timber.i("isRequiredServiceSupported called, services found: ${gatt.services.size}")
        currentGatt = gatt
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
    ): Boolean {
        // The link is away (an always-connected watch drops by design): wait for it, else fail plainly.
        if (characteristicUUIDs.isEmpty() &&
            !ReconnectWait.awaitLink({ characteristicUUIDs.isNotEmpty() && writeCharacteristicHolder != null })
        ) {
            ProgressEvents.onNext("ApiError", ReconnectWait.NOT_CONNECTED_MESSAGE, deviceAddress())
            return false
        }

        if (!isServiceSupported(handle)) {
            Timber.e("${handle.name.lowercase()} feature not supported")
            return false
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

        // The write type comes from the command table: request and notification text without response, settings with response.
        val writeType =
            if (WatchChannel.of(handle).withResponse) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }

        val isStartupRead = handle == GetSetMode.GET && data.firstOrNull()?.toInt()?.and(0xFF) in setOf(0x10, 0x22)
        val requestHex = data.joinToString(" ") { "%02X".format(it) }
        if (isStartupRead) {
            Timber.i("Queueing startup read: request=0x$requestHex characteristic=${characteristic?.uuid} writeType=$writeType")
        }

        return try {
            val finished = CompletableDeferred<Boolean>()
            writeCharacteristic(characteristic, data, writeType)
                .done {
                    if (isStartupRead) Timber.i("Startup read write completed: request=0x$requestHex")
                    finished.complete(true)
                }
                .fail { _, status ->
                    Timber.e("Write failed: request=0x$requestHex status=$status")
                    finished.complete(false)
                }
                .invalid { finished.complete(false) }
                .enqueue()
            withTimeoutOrNull(CommandTable.REQUEST_TIMEOUT_MS) { finished.await() }
                ?: false.also { Timber.w("No write result within ${CommandTable.REQUEST_TIMEOUT_MS} ms: request=0x$requestHex") }
        } catch (e: Exception) {
            Timber.e(e, "Error writing to characteristic ${characteristic?.uuid}")
            ProgressEvents.onNext("ApiError", "Failed to write data: ${e.message}", deviceAddress())
            disconnect()
            false
        }
    }
}
