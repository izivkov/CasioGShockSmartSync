package org.avmedia.gshockapi

import org.avmedia.gshockapi.io.CachedIO
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockapi.ble.Connection
import org.avmedia.gshockapi.ble.GShockPairingManager
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.casio.MessageDispatcher
import org.avmedia.gshockapi.io.AppInfoIO
import org.avmedia.gshockapi.io.AppInfoIOFunctional
import org.avmedia.gshockapi.io.AppNotificationIO
import org.avmedia.gshockapi.io.ButtonPressedIO
import org.avmedia.gshockapi.io.DstForWorldCitiesIO
import org.avmedia.gshockapi.io.DstWatchStateIO
import org.avmedia.gshockapi.io.ErrorIO
import org.avmedia.gshockapi.io.EventsIO
import org.avmedia.gshockapi.io.H5600SettingsIO
import org.avmedia.gshockapi.io.IO
import org.avmedia.gshockapi.io.TimeAdjustmentInfo
import org.avmedia.gshockapi.io.TimeIO
import org.avmedia.gshockapi.io.WaitForConnectionIO
import org.avmedia.gshockapi.io.WatchNameIO
import org.avmedia.gshockapi.io.WorldCitiesIO
import org.avmedia.gshockapi.model.Alarm
import org.avmedia.gshockapi.model.Event
import org.avmedia.gshockapi.model.ExerciseProfile
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.model.StepCounterData
import org.avmedia.gshockapi.model.WatchFaceItem
import org.json.JSONObject
import timber.log.Timber
import java.time.ZoneId

/**
 * This class contains all the API functions. This should the the main interface to the library.
 *
 *
 * Here is how to use it:
 *
 * ```
 * private val api = GShockAPI(this)
 *
 * class MainActivity : AppCompatActivity() {
 *  override fun onCreate(savedInstanceState: Bundle?) {
 *      super.onCreate(savedInstanceState)
 *      ...
 *      GlobalScope.launch {
 *          // 1. (Optional) Observe existing associations
 *          api.getAssociations(context).forEach { address ->
 *              api.startObservingDevicePresence(context, address)
 *          }
 *
 *          // 2. Wait for connection
 *          api.waitForConnection()
 *
 *          // 3. (Optional) Associate new device if needed
 *          // api.associate(context, delegate)
 *
 *          api.getPressedButton()
 *          api.getWatchName()
 *          api.getBatteryLevel()
 *          ...
 *      }
 *  }
 * }
 * ```
 */

@RequiresApi(Build.VERSION_CODES.O)
class GShockAPI(private val context: Context) : IGShockAPI {
    /**
     * This function waits for the watch to connect to the phone.
     * When connected, it returns and emits a `ConnectionSetupComplete` event, which
     * can inform other parts of the app that the connection has taken place.
     * @param[deviceId] Optional parameter containing a the Bluetooth ID
     * of a watch which was previously connected. Providing this parameter will
     * speed up connection. Its value can be saved in local storage for future use,
     * and can be obtained after connection by calling `getDeviceId()`. Here is an example:
     * ```
     * private suspend fun waitForConnectionCached() {
     *      var cachedDeviceAddress: String? =
     *      LocalDataStorage.get("cached device", null, this@MainActivity)
     *      api().waitForConnection(cachedDeviceAddress)
     *      LocalDataStorage.put("cached device", api().getDeviceId(), this@MainActivity)
     *   }
     * ```
     */

    override suspend fun waitForConnection(deviceId: String?) {
        Connection.init(context)
        val connectedStatus = WaitForConnectionIO.request(context, deviceId)
        if (connectedStatus == "OK") {
            init()
        }
    }

    override suspend fun init(): Boolean {
        Timber.i(" >>> init called...")

        try {
            if (withTimeoutOrNull(INITIALIZATION_REQUEST_TIMEOUT_MS) { getAppInfo() } == null) {
                Timber.w("Timed out waiting for app info; continuing watch initialization")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.e(error, "Failed to read app info; continuing watch initialization")
        }

        val button =
            try {
                Timber.i("Requesting watch button info")
                withTimeoutOrNull(InitCheck.BUTTON_TIMEOUT_MS) { getPressedButton() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.e(error, "Failed to read button info")
                null
            }

        val decision =
            InitCheck.decide(
                button,
                org.avmedia.gshockapi.casio.ConnectionSetup.isAutomaticConnect(),
                kindKnown = org.avmedia.gshockapi.casio.ConnectionSetup.lastKind != null,
            )
        decision.log?.let {
            Timber.w(it)
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(it)
        }
        if (!decision.complete && decision.error == null) {
            // A silent link: release it quietly; the watch advertises again and the next attempt starts.
            runCatching { disconnect() }
            ProgressEvents.onNext("ConnectionFailed")
            return false
        }
        if (decision.error != null) {
            Timber.e(decision.error)
            ProgressEvents.onNext("Error", decision.error)
            return false
        }

        Timber.i("Watch button info received: $button")
        try {
            WatchInfo.protocol.onInitialized()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.e(error, "Watch protocol initialization failed")
        }
        ProgressEvents.onNext("ButtonPressedInfoReceived")
        ProgressEvents.onNext("WatchInitializationCompleted")
        Timber.i("Watch initialization complete event emitted")
        return true
    }

    private companion object {
        const val INITIALIZATION_REQUEST_TIMEOUT_MS = 3_000L
    }

    /**
     * Scan for G-Shock devices.
     *
     * @param context [Context]
     * @param filter A lambda to filter the discovered devices.
     * @param onDeviceFound A callback invoked when a matching device is found.
     */
    override fun scan(
        context: Context,
        filter: (DeviceInfo) -> Boolean,
        onDeviceFound: (DeviceInfo) -> Unit,
    ) {
        Connection.scan(
            context,
            { isBluetoothEnabled(context) },
            filter,
            onDeviceFound,
        )
    }

    /**
     * Stops an active foreground scan.
     */
    override fun stopScan() {
        Connection.stopScan()
    }

    /**
     * Starts a fallback scan using PendingIntent for background discovery of specific addresses.
     *
     * @param context Android context.
     * @param addresses List of MAC addresses to scan for.
     * @param pendingIntent Intent to trigger when a matching device is found.
     */
    override fun startFallbackScan(
        context: Context,
        addresses: List<String>,
        pendingIntent: android.app.PendingIntent,
    ) {
        Connection.startFallbackScan(context, addresses, pendingIntent)
    }

    /**
     * Returns a Boolean value indicating if the watch is currently commenced to the phone
     */
    override fun isConnected(): Boolean {
        Connection.init(context)
        return Connection.isConnected()
    }

    override fun isConnectedTo(address: String): Boolean {
        Connection.init(context)
        return Connection.isConnected() && WatchInfo.getAddress().equals(address, ignoreCase = true)
    }

    /**
     * Close the connection and free all associated resources.
     * @param[deviceId] The deviceId associated with current connection.
     * The `deviceId` can be obtained by calling `getDeviceId()` or from the
     * payload in the `ProgressEvents.Events.Disconnect` event
     */
    override fun teardownConnection(device: BluetoothDevice) {
        Connection.teardownConnection()
    }

    /**
     * This function tells us which button was pressed on the watch to
     * initiate the connection. Remember, the connection between the phone and the
     * watch can only be initiated from the <b>watch</b>.
     *
     *
     * The return values are interpreted as follows:
     *
     * - `LOWER_LEFT` - this connection is initiated by a long-press of the lower-left button on the watch.
     * The app receiving this type of connection can now send and receive commands to the watch.
     * - `LOWER_RIGHT` - this connection is initiated by a short-press of the lower-right button,
     * which is usually used to set time. But the app can use this signal to perform other arbitrary functions.
     * Therefore, this button is also referred as `ACTION BUTTON`.
     * The connection will automatically disconnect in about 20 seconds.
     * - `NO_BUTTON` - this connection is initiated automatically, periodically
     * from the watch, without user input. It will automatically disconnect in about 20 seconds.
     *
     *
     * *This function is relatively expensive, since it performs round trip to the watch to get the value. Therefore, it should be called only once each time the connection is established. The returned values will not change for the duration of the connection. After that, the user can call one of these lightweight functions:*
     *
     *
     *   [isActionButtonPressed]
     *
     *
     *   [isNormalButtonPressed]
     *
     *
     *   [isAutoTimeStarted]
     *
     *
     * @return [BluetoothWatch.WATCH_BUTTON]
     **
     * @seeCasioIO.WATCH_BUTTON
     */
    /* Do not get value from cache, because we do not want to
    get all values here. */
    override suspend fun getPressedButton(): IO.WatchButton {
        val value = ButtonPressedIO.request()
        ButtonPressedIO.put(value)
        return value
    }

    /**
     * This function tells us if the connection was initiated by short-pressing the lower-right button on the
     * watch, also known as ACTION BUTTON
     *
     * @return **true** if the lower-right button initiated the connection, **false** otherwise.
     */
    override fun isActionButtonPressed(): Boolean {
        val button = ButtonPressedIO.get()
        return button == IO.WatchButton.LOWER_RIGHT
    }

    /**
     * Checks if the connection was initiated by a button press that keeps the watch always connected.
     *
     * @return **true** if the connection was initiated by the "Always Connected" button, **false** otherwise.
     */
    override fun isAlwaysConnectedConnectionPressed(): Boolean {
        val button = ButtonPressedIO.get()
        return button == IO.WatchButton.ALLAYS_CONNECTED_CONNECTION
    }

    /**
     * This function tells us if the connection was initiated by long-pressing the lower-left
     * button on the watch
     *
     * @return **true** if the lower-left button initiated the connection, **false** otherwise.
     */
    override fun isNormalButtonPressed(): Boolean {
        val button = ButtonPressedIO.get()
        return button == IO.WatchButton.LOWER_LEFT
    }

    /**
     * This function tells us if the connection was initiated automatically by the watch, without the user
     * pressing any button. This happens if Auto-Time is set in the setting. In this case, the
     * watch will periodically connect at around 00:30, 06:30, 12:30 and 18:30
     *
     * @return **true** if watch automatically initiated the connection, **false** otherwise.
     */
    override fun isAutoTimeStarted(): Boolean {
        val button = ButtonPressedIO.get()
        return button == IO.WatchButton.NO_BUTTON
    }

    /**
     * This function tells us if the connection was initiated by ling-pressing the lower-right button on the
     * watch, used to activate FIND PHONE action
     *
     * @return **true** if button pressed to activate FIND PHONE function, **false** otherwise.
     */
    override fun isFindPhoneButtonPressed(): Boolean {
        val button = ButtonPressedIO.get()
        return button == IO.WatchButton.FIND_PHONE
    }

    /**
     * Get the name of the watch.
     *
     * @return returns the name of the watch as a String. i.e. "GW-B5600"
     */
    override suspend fun getWatchName(): String {
        return WatchNameIO.request()
    }

    /**
     * Retrieves the last error reported by the watch or the BLE layer.
     *
     * @return Error message string.
     */
    override suspend fun getError(): String {
        return ErrorIO.request()
    }

    /**
     * Get the DST state of the watch.
     *
     * @return returns the Daylight Saving Time state of the watch as a String.
     */
    override suspend fun getDSTWatchState(state: IO.DstState): String {
        return DstWatchStateIO.request(state)
    }

    /**
     * Get the **Daylight Saving Time** for a particular World City set on the watch.
     * There are 6 world cities that can be stored.
     *
     * @param cityNumber: index of the world city (0..5)
     *
     * @return Daylight Saving Time state of the requested World City as a String.
     */
    override suspend fun getDSTForWorldCities(cityNumber: Int): String {
        return DstForWorldCitiesIO.request(cityNumber)
    }

    /**
     * Get the name for a particular World City set on the watch.
     * There are 6 world cities that can be stored.
     *
     * @param cityNumber Index of the world city (0..5)
     *
     * @return The name of the requested World City as a String.
     */
    override suspend fun getWorldCities(cityNumber: Int): String {
        return WorldCitiesIO.request(cityNumber)
    }

    /**
     * Get Home Time, (Home City).
     *
     * @return The name of Home City as a String.
     */
    override suspend fun getHomeTime(): String {
        return WatchInfo.protocol.getHomeTime()
    }

    /**
     * Get Battery level.
     *
     * @return the battery level in percent as a String. E.g.: 83
     */
    override suspend fun getBatteryLevel(): Int {
        return WatchInfo.protocol.getBatteryLevel()
    }

    /**
     * Get Watch Temperature.
     *
     * @return the watch's temperature in degree Celsius
     */
    override suspend fun getWatchTemperature(): Int {
        return WatchInfo.protocol.getWatchTemperature()
    }

    /**
     * Get the complete step-count life log from the watch (if supported).
     *
     * @param peek If true, retrieves history without closing the transaction.
     * @return hourly and daily history plus the current-day total
     */
    override suspend fun getStepCount(peek: Boolean): StepCounterData {
        return WatchInfo.protocol.getStepCount(peek)
    }

    /**
     * Alias for a quick summary call that returns today's total steps.
     *
     * This is a lightweight call intended to return the current-day total
     * without forcing the watch to finish a full history transfer.
     */
    override suspend fun getStepSummary(): Int {
        return getStepCount(peek = false).currentDaySteps ?: 0
    }

    /**
     * Get Timer value in seconds.
     *
     * @return The timer number in seconds as an Int. E.g.: 180 means the timer is set for 3 minutes.
     */
    override suspend fun getTimer(): Int {
        return WatchInfo.protocol.getTimer()
    }

    /**
     * Set Timer value in seconds.
     *
     * @param timerValue Timer number of seconds as an Int.  E.g.: 180 means the timer will be set for 3 minutes.
     */
    override fun setTimer(timerValue: Int) {
        WatchInfo.protocol.setTimer(timerValue)
    }

    /**
     * Gets and internally sets app info to the watch.
     * This is needed to re-enable lower-right button after the watch has been reset or BLE has been cleared.
     * Call this function after each time the connection has been established.
     *
     * @return appInfo string from the watch.
     */
    override suspend fun getAppInfo(): String {
        return AppInfoIO.request()
    }

    /**
     * Writes data to the watch's scratchpad/user data area.
     *
     * @param data The byte array to write.
     * @param startIndex The starting index in the scratchpad.
     */
    override suspend fun setScratchpadData(data: ByteArray) {
        if (!WatchInfo.hasScratchpad) {
            Timber.i("setScratchpadData: ${WatchInfo.model} has no scratchpad; not written")
            return
        }
        AppInfoIO.setUserData(data)
    }

    /**
     * Reads data from the watch's scratchpad/user data area.
     *
     * @return The retrieved byte array.
     */
    override suspend fun getScratchpadData(): ByteArray {
        if (!WatchInfo.hasScratchpad) {
            return ByteArray(AppInfoIOFunctional.BUFFER_SIZE - AppInfoIOFunctional.USER_DATA_START_INDEX)
        }
        AppInfoIO.request()
        return AppInfoIO.getUserData()
    }

    /**
     * Checks if the scratchpad data was reset since the last read.
     *
     * @return true if scratchpad was reset, or if the watch has no scratchpad, so there is
     * no stored data to decode and defaults should be used.
     */
    override fun isScratchpadReset(): Boolean {
        return !WatchInfo.hasScratchpad || AppInfoIO.wasScratchpadReset
    }

    /**
     * Sets the current time on the watch from the time on the phone. In addition, it can optionally set the Home Time
     * to the current time zone. If timezone changes during travel, the watch will automatically be set to the
     * correct time and timezone after running this function.
     *
     * @param timeZone Optional String parameter of form "region/city', i.e.: "Europe/Sofia".
     * Example:
     * ```
     *      setTime()
     *      setTime(TimeZone.getDefault().id)
     *      setTime("Europe/Sofia")
     *  ```
     */
    override suspend fun setTime(
        timeZone: String,
        timeMs: Long?,
        offsetFormSystemTime: Long?,
    ) {
        if (!ZoneId.getAvailableZoneIds().contains(timeZone)) {
            Timber.e("setTime: Invalid timezone $timeZone passed")
            ProgressEvents.onNext("ApiError")
            return
        }

        TimeIO.setTimezone(timeZone)
        WatchInfo.protocol.setTime(timeMs, offset = offsetFormSystemTime)
    }

    /**
     * Gets the current alarms from the watch. Up to 5 alarms are supported on the watch.
     *
     * @return ArrayList<[org.avmedia.gshockapi.model.Alarm]>
     */

    override suspend fun getAlarms(): ArrayList<Alarm> {
        return WatchInfo.protocol.getAlarms()
    }

    /**
     * Sets alarms to the watch. Up to 5 alarms are supported on the watch.
     *
     * @param ArrayList<[Alarm]>
     */

    override fun setAlarms(alarms: ArrayList<Alarm>) {
        WatchInfo.protocol.setAlarms(alarms)
    }

    override suspend fun getExerciseProfile(): ExerciseProfile {
        return WatchInfo.protocol.getExerciseProfile()
    }

    override fun setExerciseProfile(profile: ExerciseProfile) {
        WatchInfo.protocol.setExerciseProfile(profile)
    }

    /**
     * Gets the current events (reminders) from the watch. Up to 5 events are supported.
     *
     * @return ArrayList<[org.avmedia.gshockapi.model.Event]>
     */
    override suspend fun getEventsFromWatch(): ArrayList<Event> {
        val events = ArrayList<Event>()

        events.add(getEventFromWatch(1))
        events.add(getEventFromWatch(2))
        events.add(getEventFromWatch(3))
        events.add(getEventFromWatch(4))
        events.add(getEventFromWatch(5))

        return events
    }

    /**
     * Gets a single event (reminder) from the watch.
     *
     * @param eventNumber The index of the event 1..5
     * @return [Event]
     */
    override suspend fun getEventFromWatch(eventNumber: Int): Event {
        return EventsIO.request(eventNumber)
    }

    /**
     * Sets events (reminders) to the watch. Up to 5 events are supported.
     *
     * @param ArrayList<[Event]>
     */
    override fun setEvents(events: ArrayList<Event>) {
        if (!WatchInfo.hasReminders) {
            Timber.i("setEvents: ${WatchInfo.model} has no reminders; not written")
            return
        }
        EventsIO.set(events)
    }

    /**
     * Clears all  events (reminders) from the watch. Up to 5 events are supported.
     *
     * @param none
     */
    override fun clearEvents() {
        if (!WatchInfo.hasReminders) return
        EventsIO.clearAll()
    }

    /**
     * Get settings from the watch. Example:
     *
     * ```
     *      val settings: Settings = getSettings()
     *      settings.dateFormat = "MM:DD"
     *      ...
     *      setSettings(settings)
     * ```
     * @return [org.avmedia.gshockapi.model.Settings]
     */

    override suspend fun getWatchFaceItem(): WatchFaceItem? = H5600SettingsIO.getWatchFaceItem()

    override suspend fun setWatchFaceItem(item: WatchFaceItem): WatchFaceItem? = H5600SettingsIO.setWatchFaceItem(item)

    override suspend fun getH5600WatchFaceNumber(): Int? = H5600SettingsIO.getWatchFaceNumber()

    override suspend fun setH5600WatchFaceNumber(face: Int) = H5600SettingsIO.setWatchFaceNumber(face)

    override suspend fun getSettings(): Settings {
        return WatchInfo.protocol.getSettings()
    }

    /**
     * Retrieves the basic settings (date format, language, button tones, etc.) from the watch.
     *
     * @return A [Settings] object containing basic configuration.
     */
    override suspend fun getBasicSettings(): Settings {
        return WatchInfo.protocol.getBasicSettings()
    }

    /**
     * Retrieves time adjustment (Auto-Time) configuration from the watch.
     *
     * @return A [TimeAdjustmentInfo] object.
     */
    override suspend fun getTimeAdjustment(): TimeAdjustmentInfo {
        return WatchInfo.protocol.getTimeAdjustment()
    }

    /**
     * Sends a notification to the watch display.
     *
     * The notification can be one of the following types:
     * - CALENDAR: Calendar events and reminders
     * - EMAIL: Email notifications
     * - EMAIL_SMS: Email or SMS messages that can include Unicode characters
     *
     * The function performs these steps:
     * 1. Encodes the notification into a byte buffer
     * 2. Encrypts the buffer using XOR encoding
     * 3. Sends the encrypted data to the watch
     *
     * Example usage:
     * ```kotlin
     * val notification = AppNotification(
     *     type = NotificationType.CALENDAR,
     *     timestamp = "20240320T143000",
     *     app = "Calendar",
     *     title = "Team Meeting",
     *     text = "2:30 PM - 3:30 PM"
     * )
     * sendAppNotification(notification)
     *
     * @param notification AppNotification object containing all notification details
     * @see AppNotification for notification object structure
     * @see NotificationType for supported notification types */
    override fun sendAppNotification(notification: AppNotification) {
        queueAppNotification(notification)
    }

    override suspend fun sendAppNotificationAndWait(notification: AppNotification): org.avmedia.gshockapi.casio.NotificationSender.Outcome =
        queueAppNotification(notification).await()

    private fun queueAppNotification(
        notification: AppNotification,
    ): kotlinx.coroutines.Deferred<org.avmedia.gshockapi.casio.NotificationSender.Outcome> {
        val encodedBuffer = AppNotificationIO.encodeNotificationPacket(NotificationIds.assign(notification))
        val encryptedBuffer = AppNotificationIO.xorEncodeBuffer(encodedBuffer)
        org.avmedia.gshockapi.casio.NotificationSender.spacingMs = if (WatchInfo.protocol === org.avmedia.gshockapi.protocols.H5600Protocol) 2_000L else 500L
        return org.avmedia.gshockapi.casio.NotificationSender.send(encryptedBuffer)
    }

    /**
     * Checks if the connected watch supports receiving app notifications.
     *
     * @return true if the notification service is supported.
     */
    override fun supportsAppNotifications(): Boolean = WatchInfo.showsAppNotificationsNow(Connection.serviceFound(GetSetMode.NOTIFY))

    /**
     * Set settings to the watch. Populate a [Settings] and call this function. Example:
     *
     * ```
     *      val settings: Settings = getSettings()
     *      settingsSimpleModel.dateFormat = "MM:DD"
     *      ...
     *      setSettings(settings)
     * ```
     *
     * @param settings
     */
    override fun setSettings(settings: Settings) {
        WatchInfo.protocol.setSettings(settings)
    }

    override suspend fun setHourlyChime(enabled: Boolean) {
        if (H5600SettingsIO.isSupported()) {
            H5600SettingsIO.setBasicSettings(JSONObject().put("hourlyChime", enabled))
            CachedIO.remove("GET_SETTINGS")
        } else {
            super<IGShockAPI>.setHourlyChime(enabled)
        }
    }

    /**
     * Get the Bluetooth ID of the connected watch
     *
     * @return watch's Bluetooth ID as a String. Should look something like: "ED:85:83:38:62:17"
     */

    /**
     * Disconnect from the watch
     *
     * @param context [Context]
     */
    override fun disconnect() {
        Connection.disconnect()
    }

    /**
     * Terminate the connection and release resources.
     */
    override fun close() {
        Connection.close()
    }

    /**
     * Tells us if Bluetooth is currently enabled on the phone. If not, the app can take action to enable it.
     *
     * @return *true* if enables, *false* otherwise.
     */
    override fun isBluetoothEnabled(context: Context): Boolean {
        return Connection.isBluetoothEnabled(context)
    }

    /**
     * Send a JSON message to the watch.
     *
     * @param message The JSON message string.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    override fun sendMessage(message: String) {
        MessageDispatcher.sendToWatch(message)
    }

    /**
     * Resets the hand position of the watch.
     */
    override fun resetHand() {
        sendMessage("{action: \"RESET_HAND\", value: \"\"}")
    }

    /**
     * Validates a Bluetooth MAC address.
     *
     * @param deviceAddress The Bluetooth address to validate.
     * @return **true** if the address is valid, **false** otherwise.
     */
    override fun validateBluetoothAddress(deviceAddress: String?): Boolean {
        return Connection.validateAddress(deviceAddress)
    }

    /**
     * Prevents the app from immediately reconnecting to the watch.
     *
     * @return **true** as a signal to prevent reconnection.
     */
    override fun preventReconnection(): Boolean {
        return true
    }

    /**
     * Start the Companion Device Manager association process.
     *
     * @param context [Context]
     * @param delegate Callback for when the device chooser is ready or if an error occurs.
     */
    override fun associate(
        context: Context,
        delegate: ICDPDelegate,
    ) {
        GShockPairingManager.associate(context, delegate::onChooserReady, delegate::onError)
    }

    /**
     * Remove the association for a specific device.
     *
     * @param context [Context]
     * @param address The Bluetooth address of the device to disassociate.
     */
    override fun disassociate(
        context: Context,
        address: String,
    ) {
        GShockPairingManager.disassociate(context, address)
    }

    /**
     * Get a list of associated device addresses.
     *
     * @param context [Context]
     * @return A list of Bluetooth device addresses.
     */
    override fun getAssociations(context: Context): List<String> {
        return GShockPairingManager.getAssociations(context)
    }

    /**
     * Get a list of associations with their associated names.
     *
     * @param context [Context]
     * @return A list of [IGShockAPI.Association] objects.
     */
    override fun getAssociationsWithNames(context: Context): List<IGShockAPI.Association> {
        return GShockPairingManager.getAssociationsWithNames(context)
    }

    /**
     * Start observing device presence for a specific device.
     * This allows the app to be notified when the device appears or disappears.
     *
     * @param context [Context]
     * @param address The Bluetooth address of the device to observe.
     */
    @RequiresPermission("android.permission.REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE")
    @RequiresApi(Build.VERSION_CODES.S)
    override fun startObservingDevicePresence(
        context: Context,
        address: String,
    ) {
        GShockPairingManager.startObservingDevicePresence(context, address)
    }

    /**
     * Stop observing device presence for a specific device.
     *
     * @param context [Context]
     * @param address The Bluetooth address of the device to stop observing.
     */
    @RequiresPermission("android.permission.REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE")
    @RequiresApi(Build.VERSION_CODES.S)
    override fun stopObservingDevicePresence(
        context: Context,
        address: String,
    ) {
        GShockPairingManager.stopObservingDevicePresence(context, address)
    }
}
